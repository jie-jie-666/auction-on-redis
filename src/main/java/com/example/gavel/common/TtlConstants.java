package com.example.gavel.common;

import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 【文章 27-16】TTL 单一来源：全平台缓存过期时长在此集中定义。
 *
 * <p>业务作用：过期时长是缓存一致性策略的一部分——拍品详情 30 分钟兜底
 * （配合主动失效）、空值缓存 5 分钟防穿透、令牌 2 小时对齐会话安全窗口。
 * 集中定义让"改一处、全局生效"，避免各模块随手写 3600 造成策略漂移。
 *
 * <p>语法机制：Duration 类型安全表达时长（ofMinutes/ofHours），
 * 传给 RedisTemplate.expire(key, Duration) 或 SET EX 时不会犯
 * "秒/毫秒单位混淆"的经典错误；static final 常量编译期确定，零开销。
 *
 * <p>防雪崩：大批键同一时刻写入、同一 TTL 同时到期，会让缓存瞬间全空、
 * 数据库被打穿。randomTtl(base, jitter) 给每个键的 TTL 叠加随机抖动，
 * 把到期时间摊开在一个窗口内，是成本最低的雪崩预防手段。
 */
public final class TtlConstants {

    /** 【文章 27-16】工具类禁实例化：私有构造堵死 new */
    private TtlConstants() {
    }

    /** 拍品详情缓存兜底 TTL：30 分钟。当前实现以 TTL 到期收敛为主（主动失效能力未接线主链路），TTL 是最后防线 */
    public static final Duration LOT_DETAIL = Duration.ofMinutes(30);

    /** 分类树缓存 TTL：1 小时。分类极少变动，长 TTL 换高命中率 */
    public static final Duration CATEGORY = Duration.ofHours(1);

    /** 登录令牌 TTL：2 小时。对齐会话安全窗口，过期强制重新登录 */
    public static final Duration TOKEN = Duration.ofHours(2);

    /** 下单防重令牌 TTL：30 分钟。覆盖"浏览→下单"的正常决策时长，过期作废 */
    public static final Duration ORDER_TOKEN = Duration.ofMinutes(30);

    /** 空值缓存 TTL：5 分钟。拦截不存在 id 的反复穿透；短 TTL 保证新数据上架后尽快可见 */
    public static final Duration NULL_CACHE = Duration.ofMinutes(5);

    /** 出价去重窗口：24 小时。同额重复出价一天内只认第一次 */
    public static final Duration BID_DEDUP = Duration.ofHours(24);

    /**
     * 热点拍品逻辑过期基准：30 分钟，按需调整。
     * 逻辑过期方案里键本身不设物理 TTL（永不过期防击穿），
     * 过期时间写在值内部，由业务线程发现过期后异步重建——
     * 各热点场景可在此基准上按热度自行增减，故称"按需"。
     */
    public static final Duration HOT_LOGICAL_BASE = Duration.ofMinutes(30);

    /**
     * 【文章 27-16】随机 TTL 工具：base 之上叠加 [0, jitter] 的随机增量。
     *
     * <p>作用：把"同一批键同时到期"摊开成"一个窗口内陆续到期"，防缓存雪崩。
     * 用法：expire(key, TtlConstants.randomTtl(LOT_DETAIL, Duration.ofMinutes(5)))。
     *
     * <p>语法机制：ThreadLocalRandom 每线程独立种子，高并发下无共享竞争
     * （对比 Random 的 CAS 自旋）；nextLong(bound) 要求 bound>0，
     * jitter 传零/负数时直接返回 base，调用方无需特判。
     */
    public static Duration randomTtl(Duration base, Duration jitter) {
        long jitterMillis = jitter.toMillis();
        if (jitterMillis <= 0) {
            return base;
        }
        return base.plusMillis(ThreadLocalRandom.current().nextLong(jitterMillis + 1));
    }
}