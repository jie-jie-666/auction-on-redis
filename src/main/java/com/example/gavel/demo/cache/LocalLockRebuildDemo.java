package com.example.gavel.demo.cache;

import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * 【文章 27-10】互斥重建防击穿演进链·第一级：本地 synchronized（单机形态）。
 *
 * <p>演进链全景（三级各自一个 Demo 类，生产形态在 HotLotService）：
 * 本地 synchronized（本类）→ SETNX 分布式锁（SetnxRebuildDemo）→
 * Redisson tryLock（RedissonRebuildDemo，生产首选）。
 * 每一级解决上一级的一个致命边界，而不是推倒重来——读路径骨架
 * "查缓存→未命中抢锁→锁内二查→重建写回→释放"三级完全一致。
 *
 * <p>四问框架：
 * <ul>
 *   <li><b>为什么用 Redis（本级的边界恰恰在"没用 Redis 锁"）</b>：
 *       缓存击穿 = 热键到期瞬间成千上万请求同时回源，DB 连接池秒满。
 *       互斥重建让"只有一个线程查库写回，其余等结果"。本级用 JVM 内置
 *       监视器锁实现互斥——缓存数据本身仍在 Redis（共享一份），
 *       但锁状态在堆内：多实例部署时每个实例各放一个线程回源，
 *       DB 压力乘以实例数。这正是演进到第二级（锁进 Redis）的理由。</li>
 *   <li><b>利用 Redis 的什么性质</b>：① 键空间共享——所有实例读同一份
 *       缓存，任何一个线程重建写回，全体立即受益；② SET EX 原子写值+TTL——
 *       重建结果带 30 分钟兜底过期，不会留下永不过期的键。
 *       本级没有利用 Redis 做互斥（边界所在），第二级补上。</li>
 *   <li><b>怎么实现</b>：按 cacheKey 从 locks 表取独立监视器
 *       （computeIfAbsent 原子取/建），synchronized 块内先 double-check
 *       再回源：等锁期间别的线程可能已重建完，不二查就回源 =
 *       每个排队线程都查一次库，互斥只保证"串行"没保证"只重建一次"。
 *       为什么按 key 取锁而非全局一把：A 键重建不该阻塞 B 键重建，
 *       全局锁会把无关热点的重建无谓串行化。</li>
 *   <li><b>同等或更优替代</b>：单机部署下本级效果与分布式锁同等且
 *       零网络开销（纳秒级监视器 vs 毫秒级 Redis 往返）——它不是错误方案，
 *       是"仅单实例"边界内的最优解。多实例必须升级：SETNX（第二级）
 *       或 Redisson（第三级，看门狗续期/可重入/持有者校验全产品化）。
 *       热点场景还有另一条更优路线：逻辑过期（HotLotService）——
 *       读线程完全不等待，代价是秒级旧数据。</li>
 * </ul>
 *
 * <p>语法机制：synchronized(monitor) 是 JVM 内置的对象监视器锁——
 * 轻量级锁/重量级锁按竞争程度升级（偏向锁自 JDK 15 起默认禁用），
 * 无竞争时近乎零开销；ConcurrentHashMap.computeIfAbsent 的原子性保证
 * 并发取锁对象时不会各建一个（各建一个 = 互斥失效）。
 * Supplier&lt;Object&gt; 重建函数由调用方注入：演示类不绑定具体业务，
 * 演进链对比的是"互斥策略"本身，查库逻辑在测试/调用方。
 */
@Component
public class LocalLockRebuildDemo {

    /** 重建写回的兜底 TTL：30 分钟。与生产详情缓存同策略，演示不另造策略 */
    private static final Duration REBUILD_TTL = Duration.ofMinutes(30);

    /**
     * 本地锁对象表：键 = cacheKey，值 = 专用监视器对象。
     * 为什么不用 String.intern() 当锁：intern 字符串进全局常量池，
     * 锁对象生命周期不可控且可能与其他代码意外共享同一监视器；
     * 自建 Map 的锁对象归属清晰，随演示实例回收。
     */
    private final ConcurrentHashMap<String, Object> localLocks = new ConcurrentHashMap<>();

    /** JSON 模板：缓存读写（与生产同一序列化方案，读回类型可还原） */
    private final RedisTemplate<String, Object> redisTemplate;

    /** 【文章 27-10】构造器注入：单依赖 final 不可变，禁字段注入 */
    public LocalLockRebuildDemo(RedisTemplate<String, Object> redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    /**
     * 【文章 27-10】本地锁互斥重建：查缓存 → 按键取监视器 → 锁内二查 → 重建写回。
     *
     * <p>业务作用：单机形态的击穿防护。并发 N 线程同时未命中时，
     * 只有第一个进 synchronized 的线程执行 rebuilder（查库），
     * 其余排队；排队者进锁后 double-check 命中新缓存直接返回——
     * 重建计数恒为 1（测试用 AtomicInteger 计数钉死）。
     *
     * <p>边界（为什么生产多实例不用它）：锁在 JVM 堆内，
     * 实例 A 的 synchronized 管不住实例 B 的线程——N 个实例仍有 N 次回源；
     * 进程重启锁状态清零。跨实例互斥必须把锁放进共享存储（第二级 SETNX）。
     *
     * <p>语法点：synchronized 块正常/异常退出都自动释放监视器
     * （monitorexit 字节码由编译器保证），无需手写 finally 解锁——
     * 这是它比手工 SETNX 省心的地方，代价是锁不出 JVM。
     */
    public Object rebuildWithLocalLockDemo(String cacheKey, Supplier<Object> rebuilder) {
        // 第一查：命中直接返回，绝大多数读走这条零锁路径
        Object cached = redisTemplate.opsForValue().get(cacheKey);
        if (cached != null) {
            return cached;
        }
        // 按键取独立监视器：computeIfAbsent 原子保证并发下只建一个锁对象
        Object monitor = localLocks.computeIfAbsent(cacheKey, k -> new Object());
        synchronized (monitor) {
            // double-check：等锁期间别的线程可能已重建完，不二查会重复回源
            cached = redisTemplate.opsForValue().get(cacheKey);
            if (cached != null) {
                return cached;
            }
            Object value = rebuilder.get();
            // SET EX 原子写值+TTL：不存在"写了值忘了设过期"的中间态
            redisTemplate.opsForValue().set(cacheKey, value, REBUILD_TTL);
            return value;
        }
    }
}