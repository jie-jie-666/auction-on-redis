package com.example.gavel.demo.cache;

import com.example.gavel.common.RedisScripts;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * 【文章 27-10】互斥重建防击穿演进链·第二级：SETNX（SET NX PX）分布式锁。
 *
 * <p>演进链位置：第一级 LocalLockRebuildDemo 的锁出不了 JVM，
 * 多实例各放一个线程回源；本级把锁搬进 Redis——键空间共享，
 * 所有实例抢同一把锁，DB 只被一个线程回源。第三级 RedissonRebuildDemo
 * 再把本级的手工活（释放校验/续期/等待策略）全部产品化。
 *
 * <p>四问框架：
 * <ul>
 *   <li><b>为什么用 Redis</b>：互斥的前提是"所有竞争者看同一份锁状态"。
 *       Redis 单线程执行命令 + 键空间全局共享，天然适合做分布式锁的
 *       仲裁者——SET NX 的"不存在才设置"语义就是一次原子仲裁。</li>
 *   <li><b>利用 Redis 的什么性质</b>：① SET NX PX 原子性——
 *       "不存在才写 + 带过期"一条命令完成，抢锁无竞态
 *       （老式 SETNX + EXPIRE 两步走：中间进程崩溃会留下永不过期的死锁）；
 *       ② TTL 兜底——持锁进程崩溃后锁 10 秒自动释放，不会永久死锁；
 *       ③ Lua 脚本原子比较删除——释放时"值仍是我的 UUID 才删"，
 *       绝不误删他人锁（共享 RedisScripts.COMPARE_AND_DEL_SCRIPT，
 *       严禁自写副本）。</li>
 *   <li><b>怎么实现</b>：抢锁 setIfAbsent(lockKey, uuid, 10s)；
 *       成功者锁内 double-check 后重建写回，finally 里以 UUID 为期望值
 *       执行共享比较删除脚本；未成功者短 sleep(50ms) 重试读缓存
 *       （重建者大概率毫秒级写回），5 秒期限兜底直接重建——
 *       持锁进程崩溃且 TTL 未到时不让请求无限挂起。</li>
 *   <li><b>同等或更优替代</b>：Redisson tryLock（第三级）是本级的更优替代——
 *       看门狗自动续期（业务未完成锁不过期，本级 10s 一到锁先丢）、
 *       unlock 原子校验持有者、可重入、等待基于订阅通知而非盲目自旋。
 *       本级的价值是演进对照与极简场景：只依赖 SET/GET/DEL/EVAL 四个原语，
 *       任何 Redis 客户端都能实现，无第三方库约束时效果同等。</li>
 * </ul>
 *
 * <p>为什么释放必须用原子脚本（本级最大的坑）：GET 比对 UUID 再 DEL
 * 两步走有竞态窗口——比对通过后、DEL 执行前，锁恰好过期被他人抢走
 * （value 换成新持有者的 UUID），此时 DEL 删掉的是<b>别人的锁</b>，
 * 互斥彻底失效。COMPARE_AND_DEL_SCRIPT 把"比较+删除"封进一条 Lua，
 * Redis 单线程保证脚本执行期间不被插队，从根上堵死误删。
 *
 * <p>语法机制：setIfAbsent(key, value, Duration) 底层 SET key value NX PX 毫秒；
 * value 用随机 UUID 标记持有者身份（谁加的锁谁才能解）；
 * stringRedisTemplate.execute(script, List.of(key), args...) 执行共享脚本，
 * 返回 Long：1=释放成功，0=值不匹配/键已不存在（被拒也是正常分支）。
 */
@Component
public class SetnxRebuildDemo {

    /** SETNX 锁 TTL：10 秒。演示重建是毫秒级，10s 足够覆盖且崩溃后快速释放 */
    private static final Duration SETNX_LOCK_TTL = Duration.ofSeconds(10);

    /** 重建写回兜底 TTL：30 分钟，与第一级/生产详情缓存同策略 */
    private static final Duration REBUILD_TTL = Duration.ofMinutes(30);

    /** 未拿锁重试读缓存的间隔：50ms。太短空转耗 CPU，太长重建完还要干等 */
    private static final long RETRY_SLEEP_MILLIS = 50L;

    /** 未拿锁重试期限：5 秒。超过则兜底直接重建——持锁者崩溃时不让请求无限挂 */
    private static final long RETRY_DEADLINE_MILLIS = 5_000L;

    /** JSON 模板：缓存读写（与生产同一序列化方案，读回类型可还原） */
    private final RedisTemplate<String, Object> redisTemplate;

    /** 字符串模板：SETNX 锁原语 + COMPARE_AND_DEL 脚本释放（锁值是纯字符串 UUID） */
    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 27-10】构造器注入：双模板 final 不可变，按类型区分各司其职 */
    public SetnxRebuildDemo(RedisTemplate<String, Object> redisTemplate,
                            StringRedisTemplate stringRedisTemplate) {
        this.redisTemplate = redisTemplate;
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 27-10】SETNX 互斥重建：抢锁 → 锁内二查 → 重建写回 → 原子释放。
     *
     * <p>业务作用：跨实例的击穿防护。并发 N 线程（可来自不同实例）
     * 同时未命中时，setIfAbsent 只有一个返回 true，其余走重试读缓存分支；
     * 重建计数恒为 1（测试实测）。拿锁后 double-check 必不可少：
     * 抢锁瞬间上一持有者可能刚写回，不二查会重复回源。
     *
     * <p>释放为什么放 finally：重建抛异常也必须释放锁，
     * 否则锁要等 10s TTL 才消失，期间所有读请求干等——
     * 异常路径的锁泄漏是手工锁最常见的生产事故。
     *
     * <p>手工版的代价（第三级替我们做了什么）：无看门狗续期——
     * 重建超过 10s 锁先丢，互斥失效；释放脚本要自己保证用对；
     * 等待策略要自己写 sleep 轮询。这些正是 Redisson 存在的理由。
     */
    public Object rebuildWithSetnxDemo(String cacheKey, String lockKey, Supplier<Object> rebuilder) {
        // 第一查：命中直接返回，零锁开销
        Object cached = redisTemplate.opsForValue().get(cacheKey);
        if (cached != null) {
            return cached;
        }
        // 持有者标识：随机 UUID，释放时作为比较删除的期望值
        String owner = UUID.randomUUID().toString();
        // SET lockKey owner NX PX 10000：不存在才写+过期，一条命令原子抢锁
        Boolean acquired = stringRedisTemplate.opsForValue()
                .setIfAbsent(lockKey, owner, SETNX_LOCK_TTL);
        if (Boolean.TRUE.equals(acquired)) {
            try {
                // double-check：抢锁瞬间别人可能刚写回（上一持有者完成）
                cached = redisTemplate.opsForValue().get(cacheKey);
                if (cached != null) {
                    return cached;
                }
                Object value = rebuilder.get();
                redisTemplate.opsForValue().set(cacheKey, value, REBUILD_TTL);
                return value;
            } finally {
                // 原子比较删除：只删值仍是自己 UUID 的锁（共享脚本，禁自写副本）。
                // 返回 0 也正常——锁可能已过期被他人持有，此时绝不能再删
                stringRedisTemplate.execute(RedisScripts.COMPARE_AND_DEL_SCRIPT, List.of(lockKey), owner);
            }
        }
        // 未拿锁：短 sleep 重试读缓存，期限兜底直接重建（保命路径）
        long deadline = System.currentTimeMillis() + RETRY_DEADLINE_MILLIS;
        while (System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(RETRY_SLEEP_MILLIS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return rebuilder.get();
            }
            cached = redisTemplate.opsForValue().get(cacheKey);
            if (cached != null) {
                return cached;
            }
        }
        return rebuilder.get();
    }
}