package com.example.gavel.messaging;

import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.RedisCoordinates;
import com.example.gavel.support.RespClient;
import com.example.gavel.support.TestKeyCleanup;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Autowired;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 【文章 27-8】【复杂】RedissonDelayQueueService 镜像测试：RDelayedQueue 到点投递对照路线。
 *
 * <p>验证什么：
 * <ol>
 *   <li>offer(短延迟) → 客户端搬运任务到点移入目标 List → 监听线程
 *       take() 即醒 → dispatch 收到消息（Mockito timeout 异步验证）；</li>
 *   <li>offer(长延迟) → 任务滞留内部 timeout ZSet，readySize=0、
 *       短时间内绝不触发——"到点才搬运"的延时语义钉死；</li>
 *   <li>★毒消息不杀监听线程：第一条 dispatch 抛 RuntimeException，
 *       第二条照常消费——线程死 = 整条路线静默停摆，必须隔离续跑。</li>
 * </ol>
 *
 * <p>装配手法：手动 new + 显式 start()/stop()（@PostConstruct/
 * @PreDestroy 只对容器 Bean 生效，手动实例必须自己管生命周期）；
 * 分派器 Mockito mock（业务正确性归 DelayTaskDispatcherTest）。
 * 容器里的生产 Bean 监听的是生产队列名，与本测试队列互不相干。
 *
 * <p>★清场特殊性：RDelayedQueue 的内部键名是
 * redisson_delay_queue_timeout:{队列名}——前缀是 Redisson 自己的，
 * 不以测试前缀开头，TestKeyCleanup 的标准 SCAN 扫不到！但队列名
 * 内嵌本类 runId，故补充一轮 SCAN MATCH *runId* 定向兜底
 * （仍然只删自己的键，严禁 FLUSHDB/KEYS）。
 *
 * <p>【复杂】复杂点：①异步编排三方协作——offer 写内部
 * timeout ZSet（score=now+delay），Redisson 客户端
 * QueueTransferTask 到点搬入目标 List，监听线程 take()
 * （BLPOP 语义）即醒；verify(timeout(5000)) Mockito 异步验证
 * 最多等 5s；after(500, never()) 给搬运任务充分「错误触发
 * 窗口」钉死延时语义；②毒消息不杀监听线程——第一条
 * dispatch 抛 RuntimeException 第二条照常消费；线程死=整条
 * 路线静默停摆（后续关单/落槌全失效）比丢一条消息严重得多；
 * listenLoop 捕获 RuntimeException 告警续跑，InterruptedException
 * 才是退出信号（stop 正常路径）；③手动生命周期自管——
 * 手动 new+显式 start()/stop()（@PostConstruct/@PreDestroy 只对
 * 容器 Bean 生效），finally 保证 stop；容器生产 Bean 监听生产
 * 队列名与测试队列互不相干；④清场特殊性（内部键前缀逃逸）
 * ——redisson_delay_queue_timeout:{队列名} 前缀是 Redisson 自己的
 * 不以测试前缀开头，标准 SCAN 扫不到；队列名内嵌 runId，补
 * SCAN MATCH *runId* 定向兜底（RespClient 直发，两轮都渐进
 * COUNT 500）。读者需注意：readySize 只数已搬进目标 List 的
 * 任务，不含 timeout ZSet 里未到点的；短延迟 300ms/长延迟
 * 1 小时对照。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：RDelayedQueue 到点投递对照路线——短延迟
 *       offer→客户端搬运→监听 take 即醒→dispatch 收到（异步
 *       全链路）；长延迟滞留 timeout ZSet readySize=0 短时绝不
 *       触发；毒消息不杀监听线程（第二条照常消费）。</li>
 *   <li><b>②怎么测</b>：真实 Redis+RedissonClient 容器 Bean；手动
 *       new 服务+start()/stop() finally 自管生命周期；Mockito mock
 *       分派器+timeout(5000) 异步验证+after(500).never() 错误触发
 *       窗口；毒消息 stub thenThrow；@AfterAll 标准前缀 SCAN+
 *       RespClient SCAN MATCH *runId* 内部键兜底 UNLINK。</li>
 *   <li><b>③为什么可以这样测</b>：搬运任务与监听线程是 Redisson
 *       客户端确定性机制，timeout 异步验证是异步链路合法编排
 *       （5s 预算充分，到点语义由服务端时钟保证）；
 *       after(500).never() 给足错误触发窗口——「未触发」是性质
 *       断言非计时竞态；毒消息隔离用「第二条仍被消费」证明
 *       线程活着（行为级证明强于线程状态检查）；内部键逃逸是
 *       Redisson 命名机制事实，*runId* 兜底仍只删自己的键。</li>
 * </ul>
 */
class RedissonDelayQueueServiceTest extends AbstractEmbeddedRedisTest {

    /** 本类专属清场器 */
    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    /** Redisson 客户端：容器真实 Bean（分布式对象走真实服务端） */
    private final RedissonClient redisson;

    /** 【文章 27-8】构造器注入（测试构造器必须显式 @Autowired） */
    @Autowired
    RedissonDelayQueueServiceTest(RedissonClient redisson) {
        this.redisson = redisson;
    }

    /** 每测试独立队列名：内嵌 runId，补充清场按 runId 兜底 */
    private String queueNameFor(String testName) {
        return CLEANUP.keyPrefix() + testName + ":redisson";
    }

    /**
     * 【文章 27-8】短延迟到点投递全链路。
     * 业务：与 ZSet 路线 schedule 语义等价——延迟时长显式给定，
     * 对象 API 不用自写轮询/抢占。
     * 语法点：offer 写入内部 timeout ZSet（score=now+delay），
     * Redisson 客户端 QueueTransferTask 到点搬入目标 List，
     * take()（BLPOP 语义）阻塞即醒。verify(timeout(5000)) 是
     * Mockito 异步验证：最多等 5s 直到 dispatch 被调用。
     */
    @Test
    void shortDelayOfferIsDispatchedOnDue() {
        DelayTaskDispatcher dispatcher = mock(DelayTaskDispatcher.class);
        when(dispatcher.dispatch(anyString())).thenReturn(true);
        RedissonDelayQueueService service =
                new RedissonDelayQueueService(redisson, dispatcher, queueNameFor("due"));
        service.start();
        try {
            String payload = "{\"type\":\"ORDER_CLOSE\",\"orderId\":1}";
            service.offer(payload, 300, TimeUnit.MILLISECONDS);
            verify(dispatcher, timeout(5000)).dispatch(payload);
        } finally {
            service.stop();
        }
    }

    /**
     * 【文章 27-8】长延迟任务滞留 timeout ZSet：未到点绝不触发。
     * 业务：订单关单延迟 30 分钟——投递后立刻消费是事故。
     * 语法点：readySize 只数"已搬运进目标 List"的任务，
     * 不含还在 timeout ZSet 里未到点的（封装不直接暴露内部键）。
     * after(500, never())：等 500ms 再验证从未 dispatch——
     * 给搬运任务充分的"错误触发窗口"，钉死延时语义。
     */
    @Test
    void longDelayTaskStaysPendingAndNeverFiresEarly() {
        DelayTaskDispatcher dispatcher = mock(DelayTaskDispatcher.class);
        RedissonDelayQueueService service =
                new RedissonDelayQueueService(redisson, dispatcher, queueNameFor("long"));
        service.start();
        try {
            service.offer("{\"type\":\"ORDER_CLOSE\",\"orderId\":2}", 1, TimeUnit.HOURS);
            assertThat(service.readySize()).isZero();
            verify(dispatcher, after(500).never()).dispatch(anyString());
        } finally {
            service.stop();
        }
    }

    /**
     * 【文章 27-8】★毒消息隔离：dispatch 抛异常不杀监听线程。
     * 业务：一条脏任务让监听线程死掉 = 整条延时路线静默停摆，
     * 后续所有关单/落槌全部失效——比丢一条消息严重得多。
     * 手法：第一条消息 stub 抛 RuntimeException，第二条正常；
     * 两条都 offer，断言第二条在超时窗口内被消费（线程还活着）。
     * 语法点：listenLoop 捕获 RuntimeException 告警续跑，
     * InterruptedException 才是退出信号（stop 的正常路径）。
     */
    @Test
    void poisonMessageDoesNotKillListenerThread() {
        DelayTaskDispatcher dispatcher = mock(DelayTaskDispatcher.class);
        when(dispatcher.dispatch("poison")).thenThrow(new RuntimeException("业务故障模拟"));
        when(dispatcher.dispatch("good")).thenReturn(true);
        RedissonDelayQueueService service =
                new RedissonDelayQueueService(redisson, dispatcher, queueNameFor("poison"));
        service.start();
        try {
            service.offer("poison", 100, TimeUnit.MILLISECONDS);
            service.offer("good", 200, TimeUnit.MILLISECONDS);
            verify(dispatcher, timeout(5000)).dispatch("poison");
            verify(dispatcher, timeout(5000)).dispatch("good");
        } finally {
            service.stop();
        }
    }

    /**
     * 【文章 27-16】类级清场：标准前缀 SCAN + Redisson 内部键兜底。
     * 内部键 redisson_delay_queue_timeout:{队列名} 不以测试前缀开头，
     * 但内嵌本类 runId——SCAN MATCH *runId* 定向扫出后 UNLINK。
     * 两轮都是渐进 SCAN（COUNT 500），绝不 KEYS/FLUSH。
     */
    @AfterAll
    static void cleanupKeys() {
        CLEANUP.cleanup();
        // 坐标经 RedisCoordinates 解析：默认内嵌，external 自动跟随云密码 + db15
        try (RespClient client = new RespClient(RedisCoordinates.host(), RedisCoordinates.port(),
                RedisCoordinates.password(), RedisCoordinates.database())) {
            String cursor = "0";
            do {
                List<?> reply = (List<?>) client.command("SCAN", cursor,
                        "MATCH", "*" + CLEANUP.getRunId() + "*", "COUNT", "500");
                cursor = (String) reply.get(0);
                List<?> keys = (List<?>) reply.get(1);
                if (!keys.isEmpty()) {
                    List<String> args = new ArrayList<>();
                    args.add("UNLINK");
                    for (Object key : keys) {
                        args.add((String) key);
                    }
                    client.command(args.toArray(new String[0]));
                }
            } while (!"0".equals(cursor));
        } catch (IOException e) {
            throw new UncheckedIOException("Redisson 内部键清理失败", e);
        }
    }
}