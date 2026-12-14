package com.example.gavel.util;

import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.TestKeyCleanup;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.RedisTemplate;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【文章 27-16】【复杂】RedisCacheUtil 集成测试（开关开启态）：set/get/delete + 滑动 TTL。
 *
 * <p>验证什么：
 * <ol>
 *   <li>set 带 TTL 原子写值+过期（SET EX），get 读回原值，delete 幂等删；</li>
 *   <li>滑动 TTL：slidingGet 读后顺带 EXPIRE 刷新——活跃键续命，
 *       TTL 从剩余 ~1s 回升到 ~10s；</li>
 *   <li>冷键过期：键不存在时 slidingGet 返回 null，expire 无副作用；</li>
 *   <li>get 键不存在返回 null（"未命中"语义，调用方据此回源）。</li>
 * </ol>
 *
 * <p>开关关闭态的对照测试在 RedisCacheSwitchOffTest（另一上下文，
 * properties 覆盖 gavel.cache.enabled=false）——两态合起来钉死
 * AOP 总开关的完整语义。本类走默认上下文（enabled 缺省 true）。
 *
 * <p>测试纪律：键一律 TestKeyCleanup 前缀，@AfterAll 定向清场。
 *
 * <p>【复杂】复杂点：①滑动 TTL 时序测量——set 2s TTL→睡 1100ms
 * （剩 ~0.9s）→slidingGet(10s) 读回值且 EXPIRE 刷新→TTL∈[9,10]s；
 * 若滑动失效 TTL 会继续 countdown 到 0 键很快消失——TTL 回升断言
 * 钉死续命行为；②冷键自然过期——set 1s→睡 1100ms→slidingGet null
 * （expire 对不存在键返回 false 不产生新键）；③TTL 窗口 [295,300]s
 * 吸收写入到读取耗时，非精确计时。读者需注意：睡眠留余量防边界
 * 抖动，TTL 区间断言是测量学容忍非掩盖缺陷；本类开启态 +
 * RedisCacheSwitchOffTest 关闭态两态合起来钉死 AOP 总开关完整语义。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：RedisCacheUtil 开关开启态（enabled 缺省 true）
 *       的全契约——set 带 TTL 原子写值+过期（SET EX）、get 读回原值、
 *       delete 幂等删（第二次 false）、slidingGet 滑动 TTL（活跃键续命，
 *       TTL 从剩余 ~1s 回升到 ~10s）、冷键过期返回 null 无副作用、
 *       get 未命中返回 null（调用方据此回源查库）。对应 Redis
 *       SET EX/EXPIRE/GET/DEL 确定性语义与 Cache-Aside 读路径。</li>
 *   <li><b>②怎么测</b>：真实 Redis 默认上下文（继承
 *       AbstractEmbeddedRedisTest，内嵌单例/external 云 db15）；SET EX
 *       原子写 + getExpire 读 TTL + Thread.sleep 时序编排（1100ms 让
 *       1s/2s 键分别过期/近过期）；TTL 区间断言（[295,300]s 吸收写入
 *       到读取耗时、[9,10]s 钉死滑动回升）；键一律 TestKeyCleanup runId
 *       前缀，@AfterAll 定向 SCAN+UNLINK。超时预算继承基类 30s。</li>
 *   <li><b>③为什么可以这样测</b>：TTL 区间是测量学容忍（吸收命令
 *       往返与断言耗时）非精确计时——本地亚毫秒 RTT 与云 ~40ms RTT
 *       都落在区间内，容忍窗口不掩盖缺陷（滑动失效会让 TTL 继续
 *       countdown 到 0 远低于区间下限必被抓住）；sleep 1100ms 对 1s
 *       过期留 100ms 余量防边界抖动；滑动续命是 EXPIRE 确定性语义，
 *       TTL 从 ~0.9s 回升到 ~10s 是行为级证明；delete 第二次 false 是
 *       DEL 对不存在键的幂等语义，让写路径"先更库再删缓存"可安全
 *       重试；两态对照（本类 + RedisCacheSwitchOffTest）完整覆盖开关。</li>
 * </ul>
 */
class RedisCacheUtilTest extends AbstractEmbeddedRedisTest {

    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    private final RedisCacheUtil cacheUtil;
    private final RedisTemplate<String, Object> redisTemplate;

    /** 【文章 27-16】构造器注入：显式 @Autowired */
    @Autowired
    RedisCacheUtilTest(RedisCacheUtil cacheUtil, RedisTemplate<String, Object> redisTemplate) {
        this.cacheUtil = cacheUtil;
        this.redisTemplate = redisTemplate;
    }

    /**
     * 【文章 27-16】基本读写删：set→get 原值、TTL 落地、delete 幂等。
     *
     * <p>delete 第二次返回 false 是正常分支（键已不存在）——
     * 幂等删除让写路径"先更库再删缓存"可安全重试。
     */
    @Test
    void setGetDeleteRoundTrip() {
        String key = CLEANUP.keyPrefix() + "util:basic";
        cacheUtil.set(key, "gavel-value", Duration.ofMinutes(5));

        assertThat(cacheUtil.get(key)).isEqualTo("gavel-value");
        Long ttl = redisTemplate.getExpire(key, TimeUnit.SECONDS);
        assertThat(ttl).isBetween(295L, 300L);

        assertThat(cacheUtil.delete(key)).isTrue();
        assertThat(cacheUtil.get(key)).isNull();
        assertThat(cacheUtil.delete(key))
                .as("幂等删：键已不存在返回 false 也正常")
                .isFalse();
    }

    /**
     * 【文章 27-16】滑动 TTL：活跃键续命，TTL 从剩余 ~1s 回升到 ~10s。
     *
     * <p>时序：set 2s TTL → sleep 1.1s（剩 ~0.9s）→ slidingGet(10s)
     * 读回值且 EXPIRE 刷新 → TTL ∈ [9,10]s。若滑动失效，TTL 会继续
     *  countdown 到 0，键很快消失——断言 TTL 回升钉死续命行为。
     */
    @Test
    void slidingGetRefreshesTtlForActiveKey() throws Exception {
        String key = CLEANUP.keyPrefix() + "util:sliding";
        cacheUtil.set(key, "active", Duration.ofSeconds(2));
        Thread.sleep(1_100L);

        Object value = cacheUtil.slidingGet(key, Duration.ofSeconds(10));
        assertThat(value).isEqualTo("active");
        Long ttl = redisTemplate.getExpire(key, TimeUnit.SECONDS);
        assertThat(ttl)
                .as("滑动读必须把 TTL 刷新回 ~10s（活跃键续命）")
                .isBetween(9L, 10L);

        cacheUtil.delete(key);
    }

    /**
     * 【文章 27-16】冷键过期：键不存在时 slidingGet 返回 null，无副作用。
     *
     * <p>set 1s TTL → sleep 1.1s 让键自然过期 → slidingGet 返回 null
     * （expire 对不存在键返回 false，不产生新键）。
     */
    @Test
    void slidingGetOnExpiredKeyReturnsNull() throws Exception {
        String key = CLEANUP.keyPrefix() + "util:cold";
        cacheUtil.set(key, "cold", Duration.ofSeconds(1));
        Thread.sleep(1_100L);

        assertThat(cacheUtil.slidingGet(key, Duration.ofSeconds(10))).isNull();
        assertThat(redisTemplate.hasKey(key)).isFalse();
    }

    /** 【文章 27-16】get 未命中语义：键不存在返回 null，调用方据此回源查库 */
    @Test
    void getMissingKeyReturnsNull() {
        assertThat(cacheUtil.get(CLEANUP.keyPrefix() + "util:absent")).isNull();
    }

    /** 【文章 27-16】类级清场：只删本类 runId 前缀键 */
    @AfterAll
    static void cleanupKeys() {
        CLEANUP.cleanup();
    }
}