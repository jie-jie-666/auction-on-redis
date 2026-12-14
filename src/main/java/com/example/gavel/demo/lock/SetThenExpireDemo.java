package com.example.gavel.demo.lock;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

/**
 * 【文章 27-16】反例 Demo：SETNX 与 EXPIRE 分两步——中间崩溃留下永不过期的死锁。
 * （演进对照：SimpleRedisLock.tryLock 的 SET NX PX 一条命令原子完成"占位+过期"）
 *
 * <p>═══ 类头四问 ═══
 *
 * <p><b>① 为什么用它（不用会怎样）</b>：本类是<b>刻意保留的反例</b>。
 * 老教程里加锁的经典写法是两条命令：先 SETNX 占位，再 EXPIRE 设过期。
 * 两条命令之间进程崩溃/被 kill -9/网络断开，EXPIRE 永远没执行——锁键
 * <b>永不过期</b>，持锁进程已死，锁却永远占着：该拍品从此无人能出价，
 * 只能人工进 Redis 删键。这不是理论风险：崩溃恰好落在两条命令之间的
 * 概率虽小，但乘以海量请求与常年运行，必然发生。反例把"永久死锁"
 * 用 TTL=-1 量化实证，与原子 SET NX PX 对照，一眼看懂为什么必须一条命令。
 *
 * <p><b>② 利用 Redis 的什么性质</b>：
 * <ul>
 *   <li><b>SET NX PX 单命令原子</b>（正例性质）：占位与设过期在服务端
 *       一条命令内完成，不存在"占位成功但没过期"的中间态；</li>
 *   <li><b>TTL 元数据独立于值</b>（反例暴露的性质）：SETNX 只写值不写 TTL，
 *       键默认持久（TTL=-1）；EXPIRE 是另一条独立命令，两条命令之间
 *       服务端不会替你补过期——崩溃窗口真实存在。</li>
 * </ul>
 *
 * <p><b>③ 怎么实现</b>：demonstrate 先在 brokenKey 上执行不带 TTL 的
 * setIfAbsent（SETNX），然后<b>刻意跳过</b> EXPIRE 模拟"两条命令之间崩溃"
 * （真实事故里是进程死亡，演示里用跳过等效复现终态）；读 getExpire
 * 得 -1（永久键）实证死锁。对照组在 atomicKey 上用带 TTL 的 setIfAbsent
 * （SET NX PX），getExpire 毫秒读回正数实证"占位即带过期"。
 *
 * <p><b>④ 同等或更优替代（只列同等或更好，附边界）</b>：
 * <ul>
 *   <li><b>SET key value NX PX ttl（更优，正例）</b>：Redis 2.6.12 起
 *       SET 扩展参数一条命令原子完成，SimpleRedisLock.tryLock 即此写法；</li>
 *   <li><b>Redisson RLock（更优，工程完备）</b>：内部 Lua 加锁自带 TTL，
 *       还有看门狗续期与崩溃自动释放——RedissonLockService.withWatchdog。</li>
 * </ul>
 * 除上述两条外无其他同等或更优替代：两步写法（SETNX 后补 EXPIRE）在任何
 * 现代 Redis 版本上都严格更差，不列入替代清单，仅作为本反例的病灶展示。
 *
 * <p>语法机制：getExpire(key) 返回秒，<b>-1=键存在但永不过期，-2=键不存在</b>
 * （TTL 命令的两种特殊返回，必须区分：-1 才是死锁实证）；
 * getExpire(key, TimeUnit.MILLISECONDS) 毫秒粒度读回，断言"正数且≤设定值"。
 * 反例键是永久键，测试必须显式 UNLINK 清理（TestKeyCleanup 前缀键 SCAN 可扫到）。
 */
@Component
public class SetThenExpireDemo {

    /** 对照组锁 TTL：10 秒——与 SimpleRedisLock 生产用法同量级 */
    private static final Duration ATOMIC_TTL = Duration.ofSeconds(10);

    /** 唯一依赖：字符串模板（反例直接裸调 setIfAbsent，不走正例封装） */
    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 27-16】构造器注入：final 不可变 */
    public SetThenExpireDemo(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 27-16】反例实测结果：两条路线的 TTL 终态对照。
     * brokenTtl=-1（永久键，死锁实证）；atomicTtlMillis&gt;0（占位即带过期）。
     */
    public static class Outcome {

        /** 反例键的 TTL（秒）：-1=永不过期（死锁），-2=键不存在 */
        private final long brokenTtl;

        /** 对照键的 TTL（毫秒）：正数=SET NX PX 原子带过期 */
        private final long atomicTtlMillis;

        /** 【文章 27-16】全参构造：事实一次给齐，只读 */
        public Outcome(long brokenTtl, long atomicTtlMillis) {
            this.brokenTtl = brokenTtl;
            this.atomicTtlMillis = atomicTtlMillis;
        }

        /** 【文章 27-16】反例 TTL 访问器（断言==-1） */
        public long getBrokenTtl() {
            return brokenTtl;
        }

        /** 【文章 27-16】对照 TTL 访问器（断言&gt;0 且≤10000） */
        public long getAtomicTtlMillis() {
            return atomicTtlMillis;
        }
    }

    /**
     * 【文章 27-16】反例主方法：复现"SETNX 后崩溃、EXPIRE 没执行"的终态并对照原子写法。
     *
     * <p>业务作用（反例演示）：brokenKey 模拟事故键——值已占位但永不过期，
     * 持锁者"崩溃"后无人能再抢锁（SETNX 永远 false），拍品被永久锁死；
     * atomicKey 演示正例终态——占位与过期同命令落盘，崩溃后最多 TTL 到期自动让位。
     *
     * <p>语法机制：setIfAbsent(key, value) 两参重载底层是 SETNX（不带任何过期参数）；
     * setIfAbsent(key, value, ttl) 三参重载底层是 SET NX PX。两者返回 Boolean
     * 语义相同（true=占位成功），差别全在 TTL 是否随命令原子写入。
     * 真实事故时间线：SETNX 成功→进程崩溃→EXPIRE 永远没发出去；
     * 演示用"跳过 EXPIRE 调用"等效复现该终态（终态与真实崩溃完全一致）。
     *
     * @param brokenKey 反例键（测试用 TestKeyCleanup 前缀键；永久键，清理必须覆盖）
     * @param atomicKey 对照键（同前缀）
     * @return 两条路线的 TTL 终态（测试断言 brokenTtl==-1、atomicTtlMillis&gt;0）
     */
    public Outcome demonstrate(String brokenKey, String atomicKey) {
        // 反例第①步：SETNX 占位，不带 TTL——此刻键已是永久键
        stringRedisTemplate.opsForValue().setIfAbsent(brokenKey, "crash-demo-owner");
        // 反例第②步（刻意跳过）：stringRedisTemplate.expire(brokenKey, ATOMIC_TTL);
        // 真实事故里这一步之前进程崩溃，EXPIRE 永远没执行。
        // 演示直接跳过，终态与崩溃完全一致：值在、TTL 永远没有
        long brokenTtl = stringRedisTemplate.getExpire(brokenKey);

        // 对照正例：SET NX PX 一条命令，占位与过期原子落盘，无中间态
        stringRedisTemplate.opsForValue().setIfAbsent(atomicKey, "atomic-demo-owner", ATOMIC_TTL);
        long atomicTtlMillis = stringRedisTemplate.getExpire(atomicKey, TimeUnit.MILLISECONDS);

        return new Outcome(brokenTtl, atomicTtlMillis);
    }
}