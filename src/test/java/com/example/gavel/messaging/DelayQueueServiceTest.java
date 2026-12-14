package com.example.gavel.messaging;

import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.TestKeyCleanup;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 【文章 27-6】【复杂】DelayQueueService 镜像测试：ZSet 延时队列到点抢占消费。
 *
 * <p>验证什么：
 * <ol>
 *   <li>schedule 同任务体重复投递是覆盖 score（改期语义），cancel 幂等；</li>
 *   <li>★固定时钟确定性断言：pollDue(now) 只消费 score ≤ now 的任务，
 *       未到期任务原样留在队列——now 显式传入正是为测试不依赖真实时间；</li>
 *   <li>★ZREM==1 抢占去重：两个服务实例（模拟两台应用服务器）并发
 *       pollDue 同一到期任务，只有一个抢到（dispatch 恰好一次）——
 *       单线程原子 ZREM 天然去重，无需额外分布式锁；</li>
 *   <li>重复轮询幂等：已消费任务不在队列，第二轮 0 条；</li>
 *   <li>pollScheduled 走真实 Redisson 锁 + 系统时钟消费到期任务。</li>
 * </ol>
 *
 * <p>装配手法：分派器用 Mockito mock——本测试聚焦"队列到点把消息
 * 交给谁"，业务动作（关单/落槌）的正确性归 DelayTaskDispatcherTest
 * 与 HammerFallServiceTest 各自验证，职责分层不重复造数据。
 * 每测试独立子前缀（方法顺序不保证，共享队列键互相污染）。
 *
 * <p>隔离纪律：队列键/锁键都在 CLEANUP.keyPrefix() 之下，
 * @AfterAll SCAN+UNLINK 定向清场；严禁 FLUSHDB/KEYS。
 *
 * <p>【复杂】复杂点：①固定时钟确定性——pollDue(now) 显式传
 * 「现在」（1000/2000/3000 三任务 now=2500 消费前两条），测试
 * 不依赖真实时间，到期边界精确断言；now 参数正是为可测性
 * 留的接缝；②双实例并发 ZREM==1 抢占去重——两个服务共享
 * 同一队列键（模拟两台应用服务器）CountDownLatch 齐射并发
 * pollDue，服务端单线程串行执行两条 ZREM 只有先到的回 1；
 * 处理数之和恰 1+XOR 断言恰好一个分派器收到消息（另一个
 * 从未被调用）；单线程原子 ZREM 天然去重无需额外分布式锁；
 * ③锁是性能优化非正确性必需——pollScheduled 走真实 Redisson
 * tryLock(0,10s) 非阻塞抢，正确性由 ZREM 抢占保证；锁释放后
 * 键不存在（finally isHeldByCurrentThread 校验后 unlock）；
 * ④mock 职责分层——分派器 mock 聚焦「队列到点把消息交给谁」，
 * 业务动作正确性归 DelayTaskDispatcherTest/HammerFallServiceTest。
 * 读者需注意：每测试独立子前缀（方法顺序不保证，共享队列键
 * 互相污染）；schedule 同任务体是覆盖 score（改期语义）ZADD
 * 返回 false 非新增。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：ZSet 延时队列全契约——schedule 改期覆盖
 *       score/cancel 幂等；pollDue 固定时钟只消费到期未到期原样
 *       保留；双实例并发抢占恰一方消费（dispatch 恰好一次）；
 *       重复轮询幂等；pollScheduled 真实锁+系统时钟全链路；
 *       空队列正常分支。</li>
 *   <li><b>②怎么测</b>：真实 Redis+Mockito mock 分派器（verify/
 *       never 断言交付事实）+StringRedisTemplate 直读 scoreOf
 *       验证改期；固定 now 显式传参；双实例共享队列键+
 *       CountDownLatch 齐射+AtomicInteger 总数+XOR；真实
 *       RedissonClient 锁；每测试独立子前缀；@AfterAll
 *       SCAN+UNLINK。</li>
 *   <li><b>③为什么可以这样测</b>：ZREM 返回值是服务端单线程原子
 *       事实——「恰一方抢到」是调度无关不变量（性质断言），
 *       无论线程怎么交错总数必为 1；固定时钟让到期判定确定，
 *       无睡眠无容忍窗口；mock 分层让每个测试只验自己的职责，
 *       业务正确性由下游测试各自验证不重复造数据。</li>
 * </ul>
 */
class DelayQueueServiceTest extends AbstractEmbeddedRedisTest {

    /** 本类专属清场器 */
    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    /** 字符串模板：直接读 ZSet 验证 score 覆盖与终态 */
    private final StringRedisTemplate redis;

    /** Redisson 客户端：pollScheduled 的轮询锁走真实分布式锁 */
    private final RedissonClient redisson;

    /** 【文章 27-6】构造器注入（测试构造器必须显式 @Autowired） */
    @Autowired
    DelayQueueServiceTest(StringRedisTemplate redis, RedissonClient redisson) {
        this.redis = redis;
        this.redisson = redisson;
    }

    /** 每测试独立队列：子前缀隔离，方法顺序无关 */
    private DelayQueueService queueFor(String testName, DelayTaskDispatcher dispatcher) {
        return new DelayQueueService(redis, dispatcher, redisson,
                CLEANUP.keyPrefix() + testName + ":");
    }

    /** 分派器 mock：默认所有消息都"业务成功"，个别测试按需改桩 */
    private DelayTaskDispatcher mockDispatcher() {
        DelayTaskDispatcher dispatcher = mock(DelayTaskDispatcher.class);
        when(dispatcher.dispatch(anyString())).thenReturn(true);
        return dispatcher;
    }

    /**
     * 【文章 27-6】投递/改期/撤销的 ZSet 语义。
     * 业务：订单支付窗口改期（客服延时）= 同任务体重新 schedule；
     * 提前支付后撤销关单任务 = cancel。
     * 语法点：ZADD 同 member 是覆盖 score 返回 false（非新增）；
     * ZREM 返回实际删除数（0=本来就没有，幂等不报错）。
     * 直接读 scoreOf 验证改期真的生效（不只信返回值）。
     */
    @Test
    void scheduleOverwritesScoreAndCancelIsIdempotent() {
        DelayTaskDispatcher dispatcher = mockDispatcher();
        DelayQueueService queue = queueFor("schedule", dispatcher);
        String payload = "{\"type\":\"ORDER_CLOSE\",\"orderId\":1,\"orderNo\":\"GV1\"}";

        assertThat(queue.schedule(payload, 1000L)).isTrue();
        assertThat(queue.schedule(payload, 2000L)).isFalse();
        assertThat(queue.pendingCount()).isEqualTo(1L);
        assertThat(redis.opsForZSet().score(CLEANUP.keyPrefix() + "schedule:order", payload))
                .isEqualTo(2000.0);

        assertThat(queue.cancel(payload)).isTrue();
        assertThat(queue.cancel(payload)).isFalse();
        assertThat(queue.pendingCount()).isZero();
    }

    /**
     * 【文章 27-6】固定时钟到点消费：只处理已到期，未到期原样保留。
     * 业务：三条关单任务到期时刻 1000/2000/3000，"现在"是 2500——
     * 前两条到点消费，第三条继续等。
     * 语法点：ZRANGEBYSCORE key 0 now LIMIT 0 50 取已到期批次，
     * 逐条 ZREM==1 才算抢到再 dispatch。now 显式传入让测试
     * 不依赖真实时钟（确定性断言的根基）。
     * 第二轮同 now 再 poll 返回 0——已消费任务不在队列（幂等）。
     */
    @Test
    void pollDueWithFixedClockProcessesOnlyExpiredTasks() {
        DelayTaskDispatcher dispatcher = mockDispatcher();
        DelayQueueService queue = queueFor("fixed-clock", dispatcher);
        String p1 = "{\"type\":\"ORDER_CLOSE\",\"orderId\":1}";
        String p2 = "{\"type\":\"ORDER_CLOSE\",\"orderId\":2}";
        String p3 = "{\"type\":\"ORDER_CLOSE\",\"orderId\":3}";
        queue.schedule(p1, 1000L);
        queue.schedule(p2, 2000L);
        queue.schedule(p3, 3000L);

        assertThat(queue.pollDue(2500L)).isEqualTo(2);
        verify(dispatcher).dispatch(p1);
        verify(dispatcher).dispatch(p2);
        verify(dispatcher, never()).dispatch(p3);
        assertThat(queue.pendingCount()).isEqualTo(1L);

        // 重复轮询幂等：已消费的不会再被处理
        assertThat(queue.pollDue(2500L)).isZero();
        // 时钟推进到 3000：最后一条到点
        assertThat(queue.pollDue(3000L)).isEqualTo(1);
        verify(dispatcher).dispatch(p3);
        assertThat(queue.pendingCount()).isZero();
    }

    /**
     * 【文章 27-6】★ZREM==1 抢占：双实例并发只有一方消费成功。
     * 业务：多实例部署同时轮询，一条关单任务绝不能被关两次
     * （虽然业务幂等兜底，队列层去重是第一道闸）。
     * 手法：两个 DelayQueueService 共享同一队列键（各自独立 mock
     * 分派器），CountDownLatch 齐射并发 pollDue——服务端单线程
     * 串行执行两条 ZREM，只有先到的回 1，后到的回 0 跳过。
     * 断言：两实例处理数之和恰为 1，且恰好一个分派器收到消息。
     */
    @Test
    void concurrentInstancesPreemptViaAtomicZrem() throws InterruptedException {
        DelayTaskDispatcher dispatcherA = mockDispatcher();
        DelayTaskDispatcher dispatcherB = mockDispatcher();
        String prefix = CLEANUP.keyPrefix() + "preempt:";
        DelayQueueService instanceA = new DelayQueueService(redis, dispatcherA, redisson, prefix);
        DelayQueueService instanceB = new DelayQueueService(redis, dispatcherB, redisson, prefix);
        String payload = "{\"type\":\"ORDER_CLOSE\",\"orderId\":9}";
        instanceA.schedule(payload, 1000L);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger totalProcessed = new AtomicInteger();
        try {
            for (DelayQueueService instance : new DelayQueueService[]{instanceA, instanceB}) {
                pool.submit(() -> {
                    try {
                        start.await();
                        totalProcessed.addAndGet(instance.pollDue(2000L));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                });
            }
            start.countDown();
            pool.shutdown();
            assertThat(pool.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
        } finally {
            pool.shutdownNow();
        }

        assertThat(totalProcessed.get()).isEqualTo(1);
        assertThat(instanceA.pendingCount()).isZero();
        // 恰好一个分派器收到消息（另一个从未被调用）
        boolean aDispatched = org.mockito.Mockito.mockingDetails(dispatcherA)
                .getInvocations().stream().anyMatch(i -> i.getMethod().getName().equals("dispatch"));
        boolean bDispatched = org.mockito.Mockito.mockingDetails(dispatcherB)
                .getInvocations().stream().anyMatch(i -> i.getMethod().getName().equals("dispatch"));
        assertThat(aDispatched ^ bDispatched).isTrue();
    }

    /**
     * 【文章 27-6】pollScheduled：真实 Redisson 锁 + 系统时钟全链路。
     * 业务：@Scheduled 每秒触发的生产入口——tryLock(0,10s) 非阻塞抢，
     * 抢到才 pollDue(System.currentTimeMillis())。
     * 手法：投一条"已到期"任务（score=now-1000），手动调 pollScheduled
     * （不等定时器），验证分派器收到消息；锁键在测试前缀下被清场扫到。
     * 语法点：锁是性能优化不是正确性必需——正确性由 ZREM 抢占保证。
     */
    @Test
    void pollScheduledConsumesDueTaskUnderRealLock() {
        DelayTaskDispatcher dispatcher = mockDispatcher();
        DelayQueueService queue = queueFor("scheduled", dispatcher);
        String payload = "{\"type\":\"SESSION_END\",\"sessionId\":1}";
        queue.schedule(payload, System.currentTimeMillis() - 1000L);

        queue.pollScheduled();

        verify(dispatcher).dispatch(payload);
        assertThat(queue.pendingCount()).isZero();
        // 锁已释放：锁键不存在（finally 里 isHeldByCurrentThread 校验后 unlock）
        assertThat(redis.hasKey(CLEANUP.keyPrefix() + "scheduled:poll:lock")).isFalse();
    }

    /**
     * 【文章 27-6】空队列轮询是正常分支。
     * 业务：绝大多数轮询轮次队列是空的——返回 0 不报错不告警。
     * 语法点：ZRANGEBYSCORE 空结果回空集合，服务直接返回 0。
     */
    @Test
    void emptyQueuePollIsNormalBranch() {
        DelayTaskDispatcher dispatcher = mockDispatcher();
        DelayQueueService queue = queueFor("empty", dispatcher);
        assertThat(queue.pollDue(System.currentTimeMillis())).isZero();
        assertThat(queue.pendingCount()).isZero();
        verify(dispatcher, never()).dispatch(anyString());
    }

    /** 【文章 27-16】类级清场：SCAN MATCH 本类 runId 前缀 → UNLINK，只删自己 */
    @AfterAll
    static void cleanupKeys() {
        CLEANUP.cleanup();
    }
}