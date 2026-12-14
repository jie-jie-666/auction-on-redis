package com.example.gavel.demo.lock;

import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.stereotype.Component;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 【文章 27-16】反例 Demo：租期短于任务耗时——锁提前过期，他人中途闯入，无防护 unlock 抛异常。
 * （演进对照：RedissonLockService.withLease 的 isHeldByCurrentThread 防护 / withWatchdog 自动续期）
 *
 * <p>═══ 类头四问 ═══
 *
 * <p><b>① 为什么用它（不用会怎样）</b>：本类是<b>刻意保留的反例</b>。
 * 显式租期 lock(leaseTime) 的语义是"到期必释放，看门狗不续期"——若租期
 * 估短了（300ms 租期干 800ms 的活），锁在任务中途自动过期，另一个线程
 * 合法地抢到锁进入临界区：互斥失效，两个线程同时操作共享资源。更隐蔽的
 * 二次伤害：原线程干完活调 unlock，锁已经不是它的（甚至已不存在），
 * Redisson 抛 IllegalMonitorStateException——若这个 unlock 写在 finally 里
 * 且无防护，异常会<b>掩盖业务原始异常</b>，排查时看到的错误与根因南辕北辙。
 *
 * <p><b>② 利用 Redis 的什么性质</b>：TTL 自动过期（锁 Hash 键到期删除）
 * ——这是防死锁的兜底性质，反例展示的正是它的另一面：租期估短=互斥提前
 * 失效。看门狗（正例）用定时 PEXPIRE 续期把"到期"推迟到业务真正结束。
 *
 * <p><b>③ 怎么实现</b>：线程 A lock(300ms) 后睡 800ms 模拟超时任务；
 * 主线程等租期过期后 tryLock 必然成功（中途闯入实证）；A 醒来无防护
 * unlock→IllegalMonitorStateException 实证。两个断言点都由 Outcome 带回。
 *
 * <p><b>④ 同等或更优替代（只列同等或更好，附边界）</b>：
 * <ul>
 *   <li><b>看门狗 lock() 不传租期（更优，耗时不可预估时）</b>：持锁期间
 *       每 10s 续期回 30s，业务做多久锁活多久——RedissonLockService.withWatchdog；</li>
 *   <li><b>isHeldByCurrentThread 防护（更优，显式租期必配）</b>：unlock 前
 *       判断锁是否仍属当前线程，不是就不动——异常不再掩盖业务错误，
 *       RedissonLockService.withLease 的 finally 即此写法；</li>
 *   <li><b>租期按最坏耗时×安全系数估算（同等纪律）</b>：耗时确定的场景
 *       显式租期仍可用，但必须压测最坏耗时（GC 停顿/DB 抖动）后留足余量。</li>
 * </ul>
 *
 * <p>语法机制：CountDownLatch 做线程编排（A 拿到锁才放行主线程计时）；
 * AtomicBoolean 跨线程回传断言事实（主线程读 A 线程写，可见性由
 * happens-before 保证）；RLock 的持有者标识=UUID:threadId，跨线程
 * unlock 必然失败——这是 Redisson 可重入锁的身份语义。
 */
@Component
public class LeaseTooShortDemo {

    /** 反例租期：300ms——刻意短于任务耗时 */
    private static final long LEASE_MILLIS = 300;

    /** 反例任务耗时：800ms——刻意长于租期，制造"锁先过期"窗口 */
    private static final long TASK_MILLIS = 800;

    /** 唯一依赖：Redisson 客户端（反例直接裸用 RLock，不走正例防护封装） */
    private final RedissonClient redisson;

    /** 【文章 27-16】构造器注入：final 不可变 */
    public LeaseTooShortDemo(RedissonClient redisson) {
        this.redisson = redisson;
    }

    /**
     * 【文章 27-16】反例实测结果：两个断言事实跨线程带回。
     * midAcquired=任务中途他人抢锁成功（互斥失效实证）；
     * unlockThrew=无防护 unlock 抛 IllegalMonitorStateException（二次伤害实证）。
     */
    public static class Outcome {

        /** 任务中途锁被其他线程抢走：true=互斥已失效 */
        private final boolean midAcquired;

        /** 原线程无防护 unlock 抛异常：true=二次伤害成立 */
        private final boolean unlockThrew;

        /** 【文章 27-16】全参构造：事实一次给齐，只读 */
        public Outcome(boolean midAcquired, boolean unlockThrew) {
            this.midAcquired = midAcquired;
            this.unlockThrew = unlockThrew;
        }

        /** 【文章 27-16】中途闯入事实访问器 */
        public boolean isMidAcquired() {
            return midAcquired;
        }

        /** 【文章 27-16】解锁异常事实访问器 */
        public boolean isUnlockThrew() {
            return unlockThrew;
        }
    }

    /**
     * 【文章 27-16】反例主方法：编排"租期&lt;任务耗时"的完整事故时间线。
     *
     * <p>时间线：t0 A 拿锁（租期 300ms）→ t0+400ms 锁已过期，主线程
     * tryLock 成功（闯入实证）并立即释放 → t0+800ms A 干完活无防护
     * unlock→IllegalMonitorStateException（锁早已不是 A 的）。
     *
     * <p>语法机制：主线程与 A 线程各自 getLock(key)——RLock 对象可多个，
     * 锁状态在 Redis 端同一 Hash，持有者按线程标识区分；主线程 tryLock()
     * 无等待非阻塞，此刻锁键已过期删除，必然成功。join 限时防编排卡死。
     *
     * @param key 锁键（测试用 TestKeyCleanup 前缀键）
     * @return 两个断言事实（测试断言均为 true）
     * @throws InterruptedException 编排等待被中断（恢复标志后上抛）
     */
    public Outcome demonstrate(String key) throws InterruptedException {
        RLock lock = redisson.getLock(key);
        CountDownLatch lockedByA = new CountDownLatch(1);
        AtomicBoolean unlockThrew = new AtomicBoolean(false);

        Thread worker = new Thread(() -> {
            // 反例核心①：显式租期 300ms，看门狗不启动，到期必释放
            lock.lock(LEASE_MILLIS, TimeUnit.MILLISECONDS);
            lockedByA.countDown();
            try {
                // 任务 800ms > 租期 300ms：锁将在任务中途过期
                Thread.sleep(TASK_MILLIS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            try {
                // 反例核心②：无 isHeldByCurrentThread 防护直接 unlock。
                // 此刻锁已过期（甚至已被他人持有/释放），Redisson 抛
                // IllegalMonitorStateException——若业务本身也抛了异常，
                // 这个解锁异常会把原始异常掩盖（finally 异常吞噬）
                lock.unlock();
            } catch (IllegalMonitorStateException e) {
                unlockThrew.set(true);
            }
        }, "lease-too-short-worker");
        worker.start();

        // 等 A 确实拿到锁再开始计时（编排确定性）
        if (!lockedByA.await(5, TimeUnit.SECONDS)) {
            worker.join(5000);
            throw new IllegalStateException("反例编排失败：工作线程未在 5s 内拿到锁");
        }
        // 睡到租期之外：300ms 租期已过，锁键自动删除
        Thread.sleep(LEASE_MILLIS + 100);

        // 中途闯入实证：锁已过期，主线程非阻塞抢锁必然成功
        RLock intruder = redisson.getLock(key);
        boolean midAcquired = intruder.tryLock();
        if (midAcquired) {
            // 立即释放，让 A 醒来时面对"锁不存在"（unlock 同样抛异常）
            intruder.unlock();
        }
        worker.join(5000);
        return new Outcome(midAcquired, unlockThrew.get());
    }
}