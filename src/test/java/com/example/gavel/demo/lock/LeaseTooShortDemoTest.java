package com.example.gavel.demo.lock;

import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.TestKeyCleanup;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【文章 27-16】【复杂】LeaseTooShortDemo 镜像测试：租期短于任务耗时的双重事故实证。
 *
 * <p>验证什么（与反例主代码注释一一对应）：
 * <ol>
 *   <li>中途闯入：300ms 租期干 800ms 的活，锁在任务中途 TTL 过期，
 *       另一线程 tryLock 必然成功——互斥失效实证（midAcquired==true）；</li>
 *   <li>二次伤害：原线程干完活无防护 unlock，锁早已不是它的，
 *       IllegalMonitorStateException 实证（unlockThrew==true）；</li>
 *   <li>演进对照：同样时间线加 isHeldByCurrentThread 防护后，unlock 被跳过、
 *       零异常——RedissonLockService.withLease 的 finally 即此写法。</li>
 * </ol>
 *
 * <p>隔离纪律：键全部 TestKeyCleanup 前缀；RLock 是 Hash 键，SCAN 前缀可扫到，
 * @AfterAll 统一 UNLINK；编排 join 限时防卡死。
 *
 * <p>【复杂】复杂点：①双线程事故时间线编排——300ms 租期干 800ms 的活，
 * 主线程睡到 t0+400ms（租期外、任务中）tryLock 必然成功（中途闯入），
 * worker t0+800ms 醒来无防护 unlock 必抛 IllegalMonitorStateException
 * （二次伤害）；②显式租期 lock(300ms) 看门狗不启动，到期必释放——
 * 持有者标识（UUID:threadId）已不匹配甚至锁不存在；③演进对照单一变量——
 * 同样时间线加 isHeldByCurrentThread 防护后 unlock 被跳过零异常，但防护
 * 只救二次伤害不改变互斥失效事实（锁过期后他人仍能闯入，更优解是
 * 看门狗 withWatchdog：业务做多久锁活多久）；④CountDownLatch 等拿锁 +
 * join(5000) 限时防卡死。读者需注意：若这个 unlock 在业务 finally 里且
 * 无防护，异常会掩盖业务原始异常——排查方向被彻底带偏；这正是
 * RedissonLockService.withLease 的 finally 防护写法的由来。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：租期短于任务耗时的双重事故（中途闯入互斥失效 +
 *       无防护 unlock 抛异常）与防护演进对照，对应 Redisson 显式租期/
 *       看门狗机制与持有权判断（isHeldByCurrentThread）的生产纪律。</li>
 *   <li><b>②怎么测</b>：真实 Redis + 容器 demo/RedissonClient；反例断言
 *       Outcome 两个独立事实（midAcquired==true、unlockThrew==true）；
 *       对照测试手工编排 worker 线程（同时间线 + 防护），主线程睡过租期
 *       抢锁证闯入依旧发生、unlockThrew==false 证防护生效；键全
 *       TestKeyCleanup 前缀（RLock 是 Hash 键同前缀可扫），@AfterAll
 *       统一 UNLINK；await/join 限时防卡死。</li>
 *   <li><b>③为什么可以这样测</b>：时间线留足余量（400ms 在 300ms 租期外、
 *       800ms 任务内）——睡过头/睡不足的调度抖动被百毫秒级窗口吸收，
 *       事故是确定性必然而非碰运气；两个事实分开断言（闯入与异常是
 *       独立后果）；对照单一变量（只加防护）钉死防护的价值边界；
 *       限时等待失败即断言红而非永久挂起，不掩盖编排缺陷。</li>
 * </ul>
 */
class LeaseTooShortDemoTest extends AbstractEmbeddedRedisTest {

    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    /** 反例主角：租期 300ms < 任务 800ms 的完整事故时间线 */
    private final LeaseTooShortDemo demo;

    /** Redisson 客户端：演进对照测试直接编排 RLock（正例防护写法） */
    private final RedissonClient redisson;

    /** 【文章 27-16】构造器注入：显式 @Autowired（测试构造器默认不自动装配） */
    @Autowired
    LeaseTooShortDemoTest(LeaseTooShortDemo demo, RedissonClient redisson) {
        this.demo = demo;
        this.redisson = redisson;
    }

    /**
     * 【文章 27-16】反例双重事故：中途闯入+无防护 unlock 抛异常，两个事实都必须成立。
     *
     * <p>语法点：显式租期 lock(300ms) 看门狗不启动，到期必释放——主线程在
     * t0+400ms tryLock 时锁键已被 TTL 删除，非阻塞抢锁必然成功；worker 在
     * t0+800ms 醒来 unlock，持有者标识（UUID:threadId）已不匹配（锁甚至不存在），
     * Redisson 抛 IllegalMonitorStateException。若这个 unlock 在业务 finally 里
     * 且无防护，异常会掩盖业务原始异常——排查方向被彻底带偏。
     */
    @Test
    void shortLeaseLetsIntruderInAndUnlockThrows() throws InterruptedException {
        String key = CLEANUP.keyPrefix() + "lease:short";

        LeaseTooShortDemo.Outcome outcome = demo.demonstrate(key);

        assertThat(outcome.isMidAcquired())
                .as("租期 300ms < 任务 800ms：锁中途过期，他人必须能闯入（互斥失效实证）")
                .isTrue();
        assertThat(outcome.isUnlockThrew())
                .as("原线程无防护 unlock 必须抛 IllegalMonitorStateException（二次伤害实证）")
                .isTrue();
    }

    /**
     * 【文章 27-16】演进对照：同样"租期&lt;任务"时间线，unlock 前加
     * isHeldByCurrentThread 防护——锁已不是自己的就跳过释放，零异常。
     *
     * <p>语法点：isHeldByCurrentThread 按 UUID:threadId 判断持有权，锁过期
     * 删除后返回 false；防护把"解锁异常掩盖业务异常"的二次伤害从根上掐掉。
     * 这正是 RedissonLockService.withLease 的 finally 写法（更优解是看门狗
     * withWatchdog：业务做多久锁活多久，连中途闯入都不会发生）。
     */
    @Test
    void guardedUnlockNeverThrowsOnSameTimeline() throws InterruptedException {
        String key = CLEANUP.keyPrefix() + "lease:guarded";
        RLock lock = redisson.getLock(key);
        CountDownLatch locked = new CountDownLatch(1);
        AtomicBoolean unlockThrew = new AtomicBoolean(false);

        Thread worker = new Thread(() -> {
            // 与反例完全相同的时间线：300ms 租期干 800ms 的活
            lock.lock(300, TimeUnit.MILLISECONDS);
            locked.countDown();
            try {
                Thread.sleep(800);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            try {
                // 演进核心：先判持有权再释放——锁已过期不是自己的，跳过 unlock
                if (lock.isHeldByCurrentThread()) {
                    lock.unlock();
                }
            } catch (IllegalMonitorStateException e) {
                unlockThrew.set(true);
            }
        }, "lease-guarded-worker");
        worker.start();

        assertThat(locked.await(5, TimeUnit.SECONDS)).as("工作线程必须及时拿到锁").isTrue();
        // 睡到租期之外：锁已过期，主线程抢锁成功（中途闯入依旧发生——防护只救二次伤害）
        Thread.sleep(400);
        RLock intruder = redisson.getLock(key);
        boolean midAcquired = intruder.tryLock();
        assertThat(midAcquired).as("防护不改变互斥失效事实：锁过期后他人仍能闯入").isTrue();
        if (midAcquired) {
            intruder.unlock();
        }
        worker.join(5000);

        assertThat(unlockThrew.get())
                .as("isHeldByCurrentThread 防护后 unlock 被跳过，绝不再抛异常")
                .isFalse();
    }

    /** 【文章 27-16】类级清场：SCAN 本 runId 前缀 + UNLINK 批删（RLock Hash 键同前缀） */
    @AfterAll
    static void cleanupKeys() {
        CLEANUP.cleanup();
    }
}