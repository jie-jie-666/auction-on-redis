package com.example.gavel.lock;

import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.TestKeyCleanup;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 【文章 27-16】【复杂】RedissonLockService 镜像测试：看门狗 / 显式租期 / 快速失败三姿势。
 *
 * <p>验证什么：
 * <ol>
 *   <li>withWatchdog：任务内持锁且 TTL≈30s（看门狗接管）、可重入嵌套不自死锁、
 *       任务抛异常锁仍释放（finally 防护）；</li>
 *   <li>withLease：任务耗时超过租期时锁已过期，isHeldByCurrentThread 防护
 *       让 unlock 不抛 IllegalMonitorStateException（LeaseTooShortDemo 反例的正例面）；</li>
 *   <li>tryWithLock：抢到返回 Optional.of、他人持锁等待超时返回 empty、
 *       wait=0 纯非阻塞立即失败。</li>
 * </ol>
 *
 * <p>隔离纪律：锁键全部 TestKeyCleanup 前缀；跨线程编排用 CountDownLatch
 * 保证"先持锁再竞争"的确定性时序，join 限时防卡死。
 *
 * <p>【复杂】复杂点：①看门狗 TTL 测量窗口 (25000,30000]ms——
 * lock() 不传租期时 Redisson 设 lockWatchdogTimeout=30000ms，
 * remainTimeToLive 读回证明看门狗接管（误传租期或未启动 TTL
 * 会显著不同）；②显式租期短于任务耗时——租期 300ms 任务 700ms，
 * 任务结束锁已过期，isHeldByCurrentThread 防护跳过 unlock 不抛
 * IllegalMonitorStateException（LeaseTooShortDemo 反例的正例面）；
 * ③跨线程快速失败编排——后台线程先持锁（显式租期 10s 防看门狗
 * 干扰）+latch 通知，主线程 tryWithLock 等待超时必 empty 且回调
 * 绝不执行（AtomicBoolean 哨兵）；④可重入陷阱——持锁者必须是
 * 其他线程，RLock 可重入，同线程先 tryLock 再 tryWithLock 会直接
 * 成功，「他人持锁必拒」前提不成立。读者需注意：wait=0 纯非阻塞
 * elapsed&lt;500ms 是留网络往返余量的性质断言；join(5s)/
 * latch.await(5s) 都是防挂死预算。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：RedissonLockService 三姿势模板契约——
 *       withWatchdog 任务内持锁 TTL≈30s/可重入嵌套不自死锁/
 *       任务抛异常锁仍释放（finally），withLease 任务超租期不抛
 *       解锁异常，tryWithLock 抢到 Optional.of/他人持锁等待超时
 *       empty/wait=0 纯非阻塞立即失败。</li>
 *   <li><b>②怎么测</b>：真实 Redis+Spring 上下文注入服务与
 *       RedissonClient（isLocked/remainTimeToLive/isHeldByCurrentThread
 *       直接观察锁状态）；锁键全 TestKeyCleanup 前缀；跨线程编排
 *       用 CountDownLatch 双闩保证「先持锁再竞争」，持锁者显式
 *       租期 10s 防看门狗干扰；AtomicBoolean 哨兵断言回调绝不
 *       执行；耗时上界断言证明 wait=0 立即返回；@AfterAll 兜底
 *       清理残留锁键。</li>
 *   <li><b>③为什么可以这样测</b>：看门狗 TTL 区间/租期过期防护/
 *       重入计数是 Redisson 确定性机制语义，精确断言合法；跨线程
 *       latch 把竞争时序变成确定性事实（同线程重入会破坏「他人
 *       持锁」前提——踩坑已记录）；耗时上界是性质断言非精确
 *       计时，留调度与网络余量不假红；finally 释放/回调不执行是
 *       行为级冻结契约。</li>
 * </ul>
 */
class RedissonLockServiceTest extends AbstractEmbeddedRedisTest {

    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    private final RedissonLockService redissonLockService;

    /** Redisson 客户端：直接观察锁状态（isLocked/remainTimeToLive）与编排持锁线程 */
    private final RedissonClient redisson;

    /** 【文章 27-16】构造器注入：显式 @Autowired（测试构造器默认不自动装配） */
    @Autowired
    RedissonLockServiceTest(RedissonLockService redissonLockService, RedissonClient redisson) {
        this.redissonLockService = redissonLockService;
        this.redisson = redisson;
    }

    /**
     * 【文章 27-16】看门狗模式：任务内当前线程持锁、TTL≈30s；任务结束锁释放。
     * 语法点：remainTimeToLive 毫秒读回——lock() 不传租期时 Redisson 设
     * lockWatchdogTimeout=30000ms，断言 (25000, 30000] 证明看门狗参数生效
     * （若误传租期或看门狗未启动，TTL 会显著不同）。
     */
    @Test
    void withWatchdogHoldsLockWithThirtySecondTtlAndReleases() {
        String key = CLEANUP.keyPrefix() + "rlock:watchdog";

        String result = redissonLockService.withWatchdog(key, () -> {
            RLock lock = redisson.getLock(key);
            assertThat(lock.isHeldByCurrentThread()).isTrue();
            assertThat(lock.remainTimeToLive())
                    .as("看门狗模式 TTL 必须≈30s（lockWatchdogTimeout）")
                    .isBetween(25_000L, 30_000L);
            return "done";
        });

        assertThat(result).isEqualTo("done");
        assertThat(redisson.getLock(key).isLocked())
                .as("任务结束锁必须释放（finally + isHeldByCurrentThread）").isFalse();
    }

    /**
     * 【文章 27-16】可重入：同线程嵌套 withWatchdog 同一把锁只加重入计数。
     * RLock 的 Hash 结构 field=UUID:threadId、value=重入次数——
     * 两层 finally 各 unlock 一次，计数归零锁才真正释放。
     */
    @Test
    void withWatchdogIsReentrantOnSameThread() {
        String key = CLEANUP.keyPrefix() + "rlock:reentrant";

        String result = redissonLockService.withWatchdog(key,
                () -> redissonLockService.withWatchdog(key, () -> "inner"));

        assertThat(result).isEqualTo("inner");
        assertThat(redisson.getLock(key).isLocked())
                .as("两层重入全部解锁后锁必须释放").isFalse();
    }

    /**
     * 【文章 27-16】异常路径：任务抛异常锁仍释放——模板方法 finally 的兜底价值。
     * 手写 try/finally 散落各处必有一处漏，封装后调用方不可能忘记释放。
     */
    @Test
    void withWatchdogReleasesLockWhenTaskThrows() {
        String key = CLEANUP.keyPrefix() + "rlock:exception";

        assertThatThrownBy(() -> redissonLockService.withWatchdog(key, () -> {
            throw new IllegalStateException("业务异常（预期教材）");
        })).isInstanceOf(IllegalStateException.class);

        assertThat(redisson.getLock(key).isLocked()).isFalse();
    }

    /**
     * 【文章 27-16】显式租期短于任务耗时：锁中途过期，防护让收尾不抛异常。
     * 租期 300ms、任务 700ms——任务结束时锁早已过期删除，
     * isHeldByCurrentThread=false 跳过 unlock，业务返回值正常带回。
     * 反例（无防护直接 unlock 抛 IllegalMonitorStateException）见 LeaseTooShortDemoTest。
     */
    @Test
    void withLeaseSurvivesTaskOutlivingLease() {
        String key = CLEANUP.keyPrefix() + "rlock:lease-short";

        String result = redissonLockService.withLease(key, Duration.ofMillis(300), () -> {
            try {
                Thread.sleep(700);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return "ok";
        });

        assertThat(result).as("防护生效：任务超租期也不抛解锁异常").isEqualTo("ok");
        assertThat(redisson.getLock(key).isLocked())
                .as("显式租期到期必释放（看门狗不续期）").isFalse();
    }

    /**
     * 【文章 27-16】快速失败成功路径：无人持锁时 tryWithLock 立即执行并释放。
     * Optional.of 表达"抢到并执行"，与 empty 的失败分支形成完整语义。
     */
    @Test
    void tryWithLockExecutesWhenFree() {
        String key = CLEANUP.keyPrefix() + "rlock:try-free";

        Optional<String> result = redissonLockService.tryWithLock(
                key, Duration.ofMillis(200), Duration.ofSeconds(5), () -> "value");

        assertThat(result).contains("value");
        assertThat(redisson.getLock(key).isLocked()).isFalse();
    }

    /**
     * 【文章 27-16】快速失败竞争路径：他人持锁，等待 150ms 超时返回 empty。
     * 编排：后台线程先拿锁（显式租期 10s 防看门狗干扰）→latch 通知主线程→
     * 主线程 tryWithLock 必然超时→主线程断言后放行后台线程解锁。
     * 任务回调绝不应执行（AtomicBoolean 哨兵断言）。
     */
    @Test
    void tryWithLockReturnsEmptyWhenHeldByOther() throws InterruptedException {
        String key = CLEANUP.keyPrefix() + "rlock:try-held";
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean taskRan = new AtomicBoolean(false);

        Thread holder = new Thread(() -> {
            RLock lock = redisson.getLock(key);
            lock.lock(10, TimeUnit.SECONDS);
            held.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            lock.unlock();
        }, "rlock-holder");
        holder.start();
        assertThat(held.await(5, TimeUnit.SECONDS)).isTrue();

        Optional<String> result = redissonLockService.tryWithLock(
                key, Duration.ofMillis(150), Duration.ofSeconds(5), () -> {
                    taskRan.set(true);
                    return "should-not-run";
                });

        assertThat(result).as("他人持锁且等待超时必须返回 empty").isEmpty();
        assertThat(taskRan).as("没抢到锁任务回调绝不执行").isFalse();

        release.countDown();
        holder.join(5000);
        assertThat(redisson.getLock(key).isLocked()).isFalse();
    }

    /**
     * 【文章 27-16】wait=0 纯非阻塞：他人持锁时立即失败，不订阅等待。
     * 请求路径延迟预算纪律的极端形态——一毫秒都不等。
     * 踩坑记录：持锁者必须是<b>其他线程</b>——RLock 可重入，若主线程自己
     * 先 tryLock 再调 tryWithLock，同线程重入直接成功（返回 Optional.of），
     * "他人持锁必拒"的断言前提根本不成立。
     */
    @Test
    void tryWithLockZeroWaitFailsImmediately() throws InterruptedException {
        String key = CLEANUP.keyPrefix() + "rlock:try-zero";
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean taskRan = new AtomicBoolean(false);

        Thread holder = new Thread(() -> {
            RLock lock = redisson.getLock(key);
            lock.lock(10, TimeUnit.SECONDS);
            held.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            lock.unlock();
        }, "rlock-zero-holder");
        holder.start();
        assertThat(held.await(5, TimeUnit.SECONDS)).isTrue();

        long start = System.currentTimeMillis();
        Optional<String> result = redissonLockService.tryWithLock(
                key, Duration.ZERO, Duration.ofSeconds(5), () -> {
                    taskRan.set(true);
                    return "no";
                });
        long elapsed = System.currentTimeMillis() - start;

        assertThat(result).as("他人持锁且 wait=0：必须立即返回 empty").isEmpty();
        assertThat(taskRan).as("没抢到锁任务回调绝不执行").isFalse();
        assertThat(elapsed).as("wait=0 必须立即返回（含网络往返也应远小于 500ms）")
                .isLessThan(500L);

        release.countDown();
        holder.join(5000);
    }

    /** 【文章 27-16】类级清场：兜底清理残留锁键（正常路径已各自释放） */
    @AfterAll
    static void cleanupKeys() {
        CLEANUP.cleanup();
    }
}