package com.example.gavel.lock;

import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * 【文章 27-16】Redisson 分布式锁服务：看门狗自动续期 / 显式租期 / 快速失败三种姿势。
 *
 * <p>═══ 类头四问 ═══
 *
 * <p><b>① 为什么用它（不用会怎样）</b>：手写 SET NX PX 锁（SimpleRedisLock）有两个
 * 先天短板：一是 TTL 定死——业务偶尔变慢（GC 停顿/DB 抖动）超过 TTL，锁提前过期，
 * 别人闯入临界区；二是抢锁失败只能自旋重试，空耗 Redis QPS。Redisson RLock 把这两点
 * 工程化解决：看门狗续期 + 订阅等待通知。不用它，就要自己实现续期线程与等待队列，
 * 复杂度与出错面都大得多。
 *
 * <p><b>② 利用 Redis 的什么性质</b>：
 * <ul>
 *   <li><b>Hash 结构存锁状态</b>：RLock 在 Redis 里是一个 Hash，field=持有者标识
 *       （UUID:threadId），value=重入次数——可重入性靠"同一持有者再次加锁只把
 *       计数 +1"实现，这是 String 型手写锁做不到的；</li>
 *   <li><b>内部 Lua 原子性</b>：加锁/解锁/续期全是 Redisson 内置 Lua 脚本，
 *       "判断持有者+改计数+设 TTL"多步原子完成；</li>
 *   <li><b>TTL + 定时续期</b>：看门狗在锁存活期间周期性 PEXPIRE 重置 TTL，
 *       进程崩溃则续期停止、锁到期自动释放——既防提前过期又防死锁；</li>
 *   <li><b>Pub/Sub 通知</b>：解锁时向频道发消息，等待者被唤醒再抢锁，
 *       替代自旋轮询（省 QPS、降延迟）。</li>
 * </ul>
 *
 * <p><b>③ 怎么实现</b>：三个方法对应三种租期策略——
 * withWatchdog（lock() 不传租期→看门狗接管）、withLease（lock(lease) 显式租期
 * →<b>不续期</b>）、tryWithLock（tryLock(wait, lease) 限时等待→快速失败）。
 * 所有方法都在 finally 里以 isHeldByCurrentThread() 防护后 unlock。
 *
 * <p><b>④ 同等或更优替代（只列同等或更好，附边界）</b>：
 * <ul>
 *   <li><b>手写 SET NX PX + Lua（同等，原理等价）</b>：SimpleRedisLock 即此路线，
 *       无续期/不可重入，适合临界区耗时确定且远小于 TTL 的场景，依赖更轻；</li>
 *   <li><b>etcd lease / ZooKeeper 临时顺序节点（正确性更优）</b>：CP 共识落盘，
 *       主从切换/网络分区不丢锁；Redis 主从异步复制存在"锁写入未同步即宕机→
 *       双持锁"窗口。资金级强一致场景选 etcd/ZK，吞吐与运维成本更高。</li>
 * </ul>
 *
 * <p>═══ 看门狗机制细节（原理级深度，讲透） ═══
 * <ul>
 *   <li>lock() <b>不传 leaseTime</b> 时启用看门狗：默认锁 TTL=30s
 *       （RedissonConfig 的 lockWatchdogTimeout=30000ms），后台定时任务每
 *       <b>internalLockLeaseTime/3 = 10s</b> 检查一次，持锁线程还活着就
 *       PEXPIRE 重置回 30s——业务做多久锁就活多久；</li>
 *   <li>lock(leaseTime, unit) <b>显式传租期</b>时<b>看门狗不启动</b>：到期锁必释放，
 *       业务没做完也释放（反例见 demo.lock.LeaseTooShortDemo）。适合"耗时确定、
 *       宁可锁过期也不能让崩溃进程长期占锁"的场景；</li>
 *   <li>进程崩溃 → 续期任务随进程消失 → 最多 30s 后锁自动释放，不会死锁；</li>
 *   <li>unlock 前必须 isHeldByCurrentThread() 防护：显式租期下锁可能已过期
 *       （甚至已被他人持有），此时直接 unlock 会抛 IllegalMonitorStateException，
 *       把业务异常掩盖成锁异常；防护后"不是我的锁就不动"，语义与手写锁的
 *       比较并删除一致。</li>
 * </ul>
 *
 * <p>语法机制：Supplier&lt;T&gt; 把临界区业务作为回调传入，模板方法统一包
 * 加锁/finally 释放——调用方不可能忘记 unlock（手写 try/finally 散落各处必有一处漏）。
 * Optional&lt;T&gt; 表达"可能没抢到锁"，比返回 null 更强制调用方处理失败分支。
 * tryLock 的 InterruptedException 恢复中断标志后按失败处理。
 */
@Component
public class RedissonLockService {

    /** 唯一依赖：Redisson 客户端（starter 自动装配，读 spring.data.redis.* 坐标） */
    private final RedissonClient redisson;

    /** 【文章 27-16】构造器注入：final 不可变，依赖显式可测试 */
    public RedissonLockService(RedissonClient redisson) {
        this.redisson = redisson;
    }

    /**
     * 【文章 27-16】看门狗模式执行临界区：lock() 不传租期，持锁期间自动续期。
     *
     * <p>业务作用：耗时不可预估的临界区（如缓存重建要回源 DB+RPC）首选本模式——
     * 业务做多久锁活多久，绝不会"做到一半锁过期被人闯入"。默认 TTL 30s、
     * 每 10s 续期一次（看门狗周期=watchdogTimeout/3）；进程崩溃续期停止，
     * 最多 30s 锁自动释放，不死锁。
     *
     * <p>语法机制：lock() 阻塞直到拿到锁（内部订阅解锁通知，非自旋）；
     * 可重入——同线程再次调用 withWatchdog 同一把锁只加重入计数，不会自死锁。
     * finally + isHeldByCurrentThread 双保险：任务抛任何异常锁都释放，
     * 且只释放自己持有的锁。
     *
     * @param lockKey 锁键（如 RedisKeyConstants.LOCK + "rebuild:" + lotId）
     * @param task    临界区业务回调
     * @param <T>     业务返回类型
     * @return 业务回调的返回值
     */
    public <T> T withWatchdog(String lockKey, Supplier<T> task) {
        RLock lock = redisson.getLock(lockKey);
        // 不传 leaseTime → 看门狗接管续期（30s TTL / 10s 续期）
        lock.lock();
        try {
            return task.get();
        } finally {
            // 防护：锁可能因极端情况（如手动 delete）已不属于当前线程，
            // 直接 unlock 会抛 IllegalMonitorStateException 掩盖业务异常
            if (lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }

    /**
     * 【文章 27-16】显式租期模式执行临界区：lock(lease) 到期必释放，<b>看门狗不续期</b>。
     *
     * <p>业务作用：耗时确定且必须"崩溃后快速让位"的场景——租期就是愿意容忍的
     * 最大占锁时长。租期必须大于临界区最坏耗时，否则锁提前过期互斥失效
     * （demo.lock.LeaseTooShortDemo 实测：租期 300ms 任务 800ms，他人中途抢锁成功，
     * 无防护 unlock 抛 IllegalMonitorStateException）。
     *
     * <p>语法机制：lock(leaseTime, unit) 显式租期重载——Redisson 据此跳过看门狗
     * 注册；TTL 到期 Hash 键自动删除。finally 的 isHeldByCurrentThread 防护在
     * 本模式是<b>必需品</b>而非锦上添花：任务超时后锁已过期，防护避免解锁异常。
     *
     * @param lockKey 锁键
     * @param lease   显式租期（到期自动释放，不续期）
     * @param task    临界区业务回调（耗时应显著小于 lease）
     * @param <T>     业务返回类型
     * @return 业务回调的返回值
     */
    public <T> T withLease(String lockKey, Duration lease, Supplier<T> task) {
        RLock lock = redisson.getLock(lockKey);
        // 显式租期：看门狗不启动，到期必释放
        lock.lock(lease.toMillis(), TimeUnit.MILLISECONDS);
        try {
            return task.get();
        } finally {
            // 显式租期下锁可能已过期（任务超时），防护后"不是我的锁就不动"
            if (lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }

    /**
     * 【文章 27-16】快速失败模式：tryLock(wait, lease) 限时等待，抢不到立即放弃。
     *
     * <p>业务作用：用户请求路径上的锁（如出价）不能让请求线程无限等待——
     * 等 200ms 抢不到就回"系统繁忙请重试"，把延迟预算还给用户，也防止锁竞争
     * 拖垮整个请求线程池。wait=0 即纯非阻塞尝试。
     *
     * <p>语法机制：tryLock(waitTime, leaseTime, unit) 在 waitTime 内订阅解锁
     * 通知等待，超时返回 false；显式 leaseTime 同样关闭看门狗。
     * InterruptedException 恢复中断标志并按失败返回。Optional.empty 表达
     * "没抢到锁"，调用方必须显式处理（比 null 更强制）。
     *
     * @param lockKey 锁键
     * @param wait    最长等待时长（0=立即失败）
     * @param lease   拿到锁后的租期（不续期）
     * @param task    临界区业务回调
     * @param <T>     业务返回类型
     * @return Optional.of(结果)=抢到并执行；Optional.empty=等待超时未抢到
     */
    public <T> Optional<T> tryWithLock(String lockKey, Duration wait, Duration lease, Supplier<T> task) {
        RLock lock = redisson.getLock(lockKey);
        boolean acquired;
        try {
            acquired = lock.tryLock(wait.toMillis(), lease.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            // 恢复中断标志：线程池 shutdownNow 依赖它感知中断，吞掉会阻碍关停
            Thread.currentThread().interrupt();
            return Optional.empty();
        }
        if (!acquired) {
            return Optional.empty();
        }
        try {
            // ofNullable：业务返回 null 也合法，Optional 只表达"抢没抢到锁"
            return Optional.ofNullable(task.get());
        } finally {
            if (lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }
}