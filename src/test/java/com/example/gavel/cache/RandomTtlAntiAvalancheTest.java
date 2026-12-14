package com.example.gavel.cache;

import com.example.gavel.common.TtlConstants;
import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.TestKeyCleanup;
import com.example.gavel.util.RedisCacheUtil;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.RedisTemplate;

import java.time.Duration;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【文章 27-16】【复杂】随机 TTL 防雪崩实证：批量键到期时间离散 + 抖动窗口边界。
 *
 * <p>验证什么（对应实现清单第 6 项）：
 * <ol>
 *   <li>批量键 TTL 离散：100 个键同批写入（同一基准 30min + 5min 抖动），
 *       读回 TTL 必须摊开在一个窗口内——distinct 值足够多、极差足够大，
 *       证明"同一批键不会同一秒集体到期"（雪崩预防的核心断言）；</li>
 *   <li>窗口边界：每个 TTL ∈ [base, base+jitter]（减去测试执行耗时的容差），
 *       抖动不会把 TTL 推出策略窗口；</li>
 *   <li>纯算术边界：1000 次采样全部落在窗口内且高度离散；
 *       jitter 为零/负数时退化返回 base（调用方无需特判）。</li>
 * </ol>
 *
 * <p>为什么雪崩可怕：大批键同一时刻写入、同一 TTL 同时到期，缓存瞬间全空，
 * 读洪峰全部穿透到 DB——数据库被打穿即全站故障。randomTtl 把到期时间
 * 摊开在抖动窗口内，是成本最低的雪崩预防手段（对比：互斥重建防击穿、
 * 布隆+哨兵防穿透，三者各治一种"缓存集体失效"病症）。
 *
 * <p>测试纪律：键全 TestKeyCleanup 前缀，@AfterAll 定向 SCAN+UNLINK 清场。
 *
 * <p>【复杂】复杂点：统计学断言设计（测量学）——①100 键 TTL 三重
 * 断言各治一种「假随机」：窗口边界 [1700,2100]s（下界留 100s
 * 容差吸收执行耗时）、distinct≥30（抖动退化为固定值 distinct=1
 * 立即红）、极差≥60s（100 样本落 300s 窗口期望极差约 294s，
 * 60s 是极保守下界防抖动窗口被算窄）；②1000 次纯算术采样
 * distinct≥900——毫秒精度下 5min 抖动有 300001 个可能取值，
 * 1000 次采样碰撞期望约 1.7 次，下界极保守，退化实现（恒 base/
 * 恒上界/只取两三个值）都立即红。为什么这样测：防雪崩的本质是
 * 「到期时间摊开」，单键 TTL 是随机值精确断言必然假红——统计
 * 性质断言是唯一合法测量形态；保守下界让假红概率趋零而对退化
 * 实现保持全部杀伤力。读者需注意：本类断言是统计下界不是精确
 * 期望——把 distinct≥30 读成「应等于 100」是误读；jitter 零/负
 * 退化返回 base 是 ThreadLocalRandom.nextLong(bound&gt;0) 的前置
 * 特判。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：randomTtl 防雪崩策略契约——批量键到期时间
 *       离散（同批键不集体同一秒到期）、每个 TTL∈[base,
 *       base+jitter] 策略窗口、纯算术采样高度离散、零/负抖动
 *       退化返回 base（调用方无需特判）。</li>
 *   <li><b>②怎么测</b>：真实 Redis+Spring 上下文注入 RedisCacheUtil；
 *       100 键同批写入后 getExpire 逐个读回，三重断言（窗口边界/
 *       distinct≥30/极差≥60s）；1000 次纯算术采样断言窗口+
 *       distinct≥900；键全 TestKeyCleanup runId 前缀，@AfterAll
 *       定向 SCAN+UNLINK 清场。</li>
 *   <li><b>③为什么可以这样测</b>：TTL 是随机值，单键精确断言必然
 *       假红——统计性质断言（离散度/窗口/保守下界）是随机变量
 *       唯一合法的测量形态；下界由概率期望推导（极差期望约
 *       294s、碰撞期望约 1.7 次），极保守余量让假红概率趋零，
 *       而退化实现（抖动失效恒定）仍立即红——容忍非掩盖，
 *       是测量学纪律。</li>
 * </ul>
 */
class RandomTtlAntiAvalancheTest extends AbstractEmbeddedRedisTest {

    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    /** 抖动窗口：与 LotCacheService.DETAIL_JITTER 同值（30min 基准 + 5min 抖动） */
    private static final Duration JITTER = Duration.ofMinutes(5);

    private final RedisCacheUtil cacheUtil;
    private final RedisTemplate<String, Object> redisTemplate;

    /** 【文章 27-16】构造器注入：显式 @Autowired */
    @Autowired
    RandomTtlAntiAvalancheTest(RedisCacheUtil cacheUtil, RedisTemplate<String, Object> redisTemplate) {
        this.cacheUtil = cacheUtil;
        this.redisTemplate = redisTemplate;
    }

    /**
     * 【文章 27-16】批量键 TTL 离散断言：100 键同批写入，到期时间摊开。
     *
     * <p>三重断言各治一种"假随机"：
     * <ul>
     *   <li>窗口边界 [1700, 2100]s：TTL 不越策略窗口（30min=1800s 基准，
     *       +5min=2100s 上界；下界留 100s 容差吸收测试执行耗时）；</li>
     *   <li>distinct ≥ 30：若 randomTtl 退化为固定值（如抖动算错恒 0），
     *       100 键 TTL 全相同，distinct=1 立即红；</li>
     *   <li>极差 ≥ 60s：到期时间必须真正"摊开"——100 个样本落在 300s
     *       窗口内，期望极差约 294s，60s 是极保守下界（防抖动窗口被算窄）。</li>
     * </ul>
     */
    @Test
    void batchKeysHaveDiscreteTtlsSpreadOverWindow() {
        long min = Long.MAX_VALUE;
        long max = Long.MIN_VALUE;
        Set<Long> distinctTtls = new HashSet<>();

        for (int i = 0; i < 100; i++) {
            String key = CLEANUP.keyPrefix() + "ttl:" + i;
            cacheUtil.set(key, "v" + i, TtlConstants.randomTtl(TtlConstants.LOT_DETAIL, JITTER));
            Long ttl = redisTemplate.getExpire(key, TimeUnit.SECONDS);
            assertThat(ttl).isNotNull();
            assertThat(ttl).isBetween(1700L, 2100L);
            distinctTtls.add(ttl);
            min = Math.min(min, ttl);
            max = Math.max(max, ttl);
        }

        assertThat(distinctTtls.size())
                .as("100 键 TTL 必须高度离散——全相同说明抖动失效，集体到期即雪崩")
                .isGreaterThanOrEqualTo(30);
        assertThat(max - min)
                .as("到期时间极差必须摊开在窗口内（防抖动窗口被算窄）")
                .isGreaterThanOrEqualTo(60L);
    }

    /**
     * 【文章 27-16】纯算术窗口边界：1000 次采样全部 ∈ [base, base+jitter] 且高度离散。
     *
     * <p>毫秒精度下 5min 抖动有 300001 个可能取值，1000 次采样碰撞期望
     * 约 1.7 次——distinct ≥ 900 是极保守下界，退化实现（恒 base、
     * 恒 base+jitter、只取两三个值）都会立即红。
     */
    @Test
    void randomTtlSamplesStayInWindowAndAreDiscrete() {
        Duration base = TtlConstants.LOT_DETAIL;
        Set<Long> distinctMillis = new HashSet<>();

        for (int i = 0; i < 1000; i++) {
            Duration ttl = TtlConstants.randomTtl(base, JITTER);
            assertThat(ttl).isBetween(base, base.plus(JITTER));
            distinctMillis.add(ttl.toMillis());
        }

        assertThat(distinctMillis.size()).isGreaterThanOrEqualTo(900);
    }

    /**
     * 【文章 27-16】零/负抖动退化：直接返回 base，调用方无需特判。
     *
     * <p>ThreadLocalRandom.nextLong(bound) 要求 bound&gt;0——
     * jitter 传零/负数时若不特判会抛 IllegalArgumentException。
     * randomTtl 内部归零处理，让"不需要抖动"的调用方直接传 ZERO 即可。
     */
    @Test
    void zeroOrNegativeJitterDegradesToBase() {
        Duration base = TtlConstants.LOT_DETAIL;
        assertThat(TtlConstants.randomTtl(base, Duration.ZERO)).isEqualTo(base);
        assertThat(TtlConstants.randomTtl(base, Duration.ofMillis(-1))).isEqualTo(base);
    }

    /** 【文章 27-16】类级清场：runId 键定向 SCAN+UNLINK */
    @AfterAll
    static void cleanupKeys() {
        CLEANUP.cleanup();
    }
}