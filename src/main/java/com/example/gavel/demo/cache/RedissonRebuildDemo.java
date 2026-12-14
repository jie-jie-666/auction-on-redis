package com.example.gavel.demo.cache;

import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * 【文章 27-10】互斥重建防击穿演进链·第三级：Redisson tryLock（生产首选形态）。
 *
 * <p>演进链位置：第一级 LocalLockRebuildDemo 锁不出 JVM；
 * 第二级 SetnxRebuildDemo 锁进 Redis 但释放校验/续期/等待全靠手工；
 * 本级把那些手工活全部产品化——生产 HotLotService 的重建锁就是本形态。
 *
 * <p>四问框架：
 * <ul>
 *   <li><b>为什么用 Redis</b>：跨实例互斥需要共享锁状态（同第二级论证）；
 *       Redisson 在 Redis 之上用 Hash 结构 + Lua 脚本把锁做成了
 *       可重入、可续期、可公平排队的工业级分布式对象。</li>
 *   <li><b>利用 Redis 的什么性质</b>：① Lua 原子性——tryLock/unlock
 *       的加锁解锁都是服务端原子脚本，持有者校验无竞态窗口；
 *       ② Hash 结构——锁值记录持有者线程 id 与重入计数，
 *       同线程嵌套加锁只增计数不自我阻塞；③ Pub/Sub——
 *       等锁线程订阅解锁通知，锁释放即被唤醒，比盲目 sleep 轮询
 *       省 CPU 也省往返；④ TTL——显式租期到期自动释放防死锁，
 *       租期传 -1 时看门狗每 10s 自动续期（业务未完成锁不过期）。</li>
 *   <li><b>怎么实现</b>：tryLock(waitTime=3s, leaseTime=10s)——
 *       最多等 3 秒，等到锁说明前任重建完成，锁内 double-check
 *       直接命中新缓存零回源；等不到则兜底直接重建（保命路径）。
 *       unlock 放 finally 且仅持锁时调用：Redisson 校验持有者，
 *       非持有者 unlock 抛 IllegalMonitorStateException。</li>
 *   <li><b>同等或更优替代</b>：本级已是互斥重建路线的最优形态；
 *       热点场景的另一条更优路线是逻辑过期（HotLotService）——
 *       读线程完全不等待，代价是秒级旧数据，两者按一致性/可用性
 *       偏好分工而非互相替代。手工 SETNX 在"无第三方库"约束下
 *       效果同等，但每个特性都要自己实现且易错。</li>
 * </ul>
 *
 * <p>本类还承载演进链的关键反例 {@link #rebuildWithoutDoubleCheckDemo}：
 * 拿锁后不 double-check——互斥只保证"串行重建"，没保证"只重建一次"，
 * N 个排队线程各回源一次，DB 负载差 N 倍。测试用并发计数实测钉死。
 *
 * <p>语法机制：leaseTime 显式给定则不启用看门狗；传 -1 才启用自动续期
 * （生产 HotLotService 用显式租期——重建耗时可预估，崩溃后快速释放）。
 * Supplier&lt;Object&gt; 重建函数由调用方注入，演示类不绑定具体业务。
 */
@Component
public class RedissonRebuildDemo {

    /** 重建写回兜底 TTL：30 分钟，与演进链前两级/生产详情缓存同策略 */
    private static final Duration REBUILD_TTL = Duration.ofMinutes(30);

    /** JSON 模板：缓存读写（与生产同一序列化方案，读回类型可还原） */
    private final RedisTemplate<String, Object> redisTemplate;

    /** Redisson 客户端：tryLock/unlock 的分布式锁对象来源 */
    private final RedissonClient redisson;

    /** 【文章 27-10】构造器注入：两个 final 依赖显式不可变，禁字段注入 */
    public RedissonRebuildDemo(RedisTemplate<String, Object> redisTemplate,
                               RedissonClient redisson) {
        this.redisTemplate = redisTemplate;
        this.redisson = redisson;
    }

    /**
     * 【文章 27-10】Redisson 互斥重建（正例）：tryLock → 锁内二查 → 重建写回 → unlock。
     *
     * <p>业务作用：生产形态的击穿防护。并发 N 线程同时未命中：
     * 一人拿锁重建，其余在 3 秒等待窗口内被解锁通知唤醒，
     * 进锁后 double-check 命中新缓存直接返回——重建计数恒为 1。
     *
     * <p>对比手工 SETNX 省掉的心智负担：unlock 内部原子校验持有者
     * （不会误删他人锁）、可重入（同线程嵌套加锁计数）、
     * 等待基于 Redis 订阅通知而非盲目自旋。
     *
     * <p>等锁超时兜底：3 秒还没拿到锁（前任重建异常缓慢/崩溃且租期未到），
     * 直接重建保命——宁可偶发重复回源，不可让请求无限挂起。
     */
    public Object rebuildWithRedissonDemo(String cacheKey, String lockKey, Supplier<Object> rebuilder) {
        // 第一查：命中直接返回，零锁开销
        Object cached = redisTemplate.opsForValue().get(cacheKey);
        if (cached != null) {
            return cached;
        }
        RLock lock = redisson.getLock(lockKey);
        boolean locked = false;
        try {
            // waitTime=3s：等前任重建完；leaseTime=10s：显式租期，不启用看门狗
            locked = lock.tryLock(3, 10, TimeUnit.SECONDS);
            if (locked) {
                // double-check：等锁的 3 秒里前任大概率已重建完，不二查会重复回源
                cached = redisTemplate.opsForValue().get(cacheKey);
                if (cached != null) {
                    return cached;
                }
                Object value = rebuilder.get();
                redisTemplate.opsForValue().set(cacheKey, value, REBUILD_TTL);
                return value;
            }
        } catch (InterruptedException e) {
            // 恢复中断标志再走兜底：吞掉中断信号会让上层取消机制失效
            Thread.currentThread().interrupt();
        } finally {
            // 仅持锁时释放：非持有者 unlock 会抛 IllegalMonitorStateException
            if (locked) {
                lock.unlock();
            }
        }
        // 等锁超时兜底：直接重建，不让请求无限挂
        return rebuilder.get();
    }

    /**
     * 【文章 27-10】反例：拿锁后不 double-check——串行但重复重建。
     *
     * <p>危害推演：N 个线程同时未命中 → 依次拿锁（tryLock 等待 10s 足够排队）
     * → 每个拿锁者都无条件回源重建（明明前任已写回新缓存）→ DB 被查 N 次。
     * 互斥锁只保证了"串行"，没保证"只重建一次"——击穿防护打了 N 折。
     * 测试用并发 N 线程实测重建计数 &gt;1 钉死此反例（正例恒 =1）。
     *
     * <p>与正例的唯一差异就是删掉了锁内那次 GET——一行代码的差距，
     * 生产 DB 负载差 N 倍。这就是"拿锁后必须二次查缓存"的实证，
     * 生产 HotLotService.rebuildIfStale 的二查分支正是对本反例的封堵。
     */
    public Object rebuildWithoutDoubleCheckDemo(String cacheKey, String lockKey, Supplier<Object> rebuilder) {
        Object cached = redisTemplate.opsForValue().get(cacheKey);
        if (cached != null) {
            return cached;
        }
        RLock lock = redisson.getLock(lockKey);
        boolean locked = false;
        try {
            // 等待 10s：让所有排队线程都能依次拿锁，反例的重复重建才充分暴露
            locked = lock.tryLock(10, 10, TimeUnit.SECONDS);
            if (locked) {
                // ★反例核心：此处缺少 double-check，直接回源——重复重建
                Object value = rebuilder.get();
                redisTemplate.opsForValue().set(cacheKey, value, REBUILD_TTL);
                return value;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            if (locked) {
                lock.unlock();
            }
        }
        return rebuilder.get();
    }
}