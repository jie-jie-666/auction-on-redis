package com.example.gavel.ratelimit;

import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.TestKeyCleanup;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【文章 27-16】【复杂】TokenBucketRateLimiter 镜像测试：Hash 余量+惰性补牌令牌桶。
 *
 * <p>验证什么（与主代码四个细节一一对应）：
 * <ol>
 *   <li>突发语义：满桶可一次用尽 capacity 张，之后按速率匀速恢复；</li>
 *   <li>小数余量保留：0.5 张/秒的低速率跨请求累积，取整丢弃会永远攒不满；</li>
 *   <li>批量扣牌：requested 张一次扣，余量不足整批拒绝（不部分扣）；</li>
 *   <li>前置校验：非法参数（capacity&lt;1/rate≤0/requested&lt;1/超容量）
 *       直接 false 且不建键（rate≤0 会让脚本除法产生 inf/nan 污染桶）；</li>
 *   <li>拒绝不扣牌：牌不够时余量原样写回，不会扣成负数。</li>
 * </ol>
 *
 * <p>隔离纪律：键全部 TestKeyCleanup 前缀；补牌断言用"慢速率+长睡眠"
 * 拉开判定余量（0.6 张 vs 1.2 张，远离 1 张边界），防调度抖动误红；
 * 突发测试两阶段（慢速率突发+快速率补牌）消除云 RTT 间隙补牌误放行。
 *
 * <p>【复杂】复杂点：①云 RTT 间隙补牌误放行（云延迟校正 flaky
 * 根因修复）——原测试四次调用全 rate=10，云 RTT≈40ms 下调用间隙
 * 累计 ~160ms 惰性补牌 1.6 张第 4 次误放行（纯延迟 flaky 非生产
 * 缺陷）；修法两阶段：阶段 1 慢速率 0.01（间隙补牌 0.0016 张可
 * 忽略，突发语义纯粹）、阶段 2 睡 250ms 后换 rate=10（脚本按本次
 * 传入 rate 惰性补牌 2.5 张）——修测试编排不碰生产代码；②小数
 * 余量累积测量——容量 1 速率 0.5 睡 1200ms 补 0.6 张拒、再睡累计
 * 1.2 张放行（取整丢弃则 0.6→0 永远攒不满），慢速率+长睡眠拉开
 * 判定余量远离 1 张边界；③前置校验防 inf/nan——rate≤0 若进脚本
 * capacity/rate 除法产生 inf/nan 污染桶状态，hasKey false 实证脚本
 * 根本没执行。读者需注意：拒绝后 tokens 区间 [0,0.05] 吸收慢速率
 * 微量补牌；批量扣牌测试用慢速率 0.01 排除测试期间补牌干扰。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：Hash 余量+惰性补牌令牌桶全契约——突发可
 *       一次用尽 capacity 后匀速恢复/小数余量跨请求累积（取整
 *       丢弃则永远攒不满）/批量扣牌不足整批拒/非法参数前置拒
 *       不建键（防 inf/nan 污染桶）/拒绝不扣牌余量原样写回绝不负。</li>
 *   <li><b>②怎么测</b>：真实 Redis+StringRedisTemplate 直接读 Hash
 *       tokens 字段（断言 Redis 端事实）+runId 前缀键+突发两阶段法
 *       （慢速率突发+睡后换快速率补牌）+「0.5 速率两次 1200ms
 *       睡眠」小数累积编排+tokens 区间 [0,0.05]+@AfterAll
 *       SCAN+UNLINK。</li>
 *   <li><b>③为什么可以这样测</b>：突发上限/批量/前置校验/拒绝不扣
 *       是 Lua 确定性语义精确断言；惰性补牌依赖 elapsed×rate，
 *       云 RTT 间隙是真实 elapsed——两阶段法是延迟 flaky 的合法
 *       校正（修编排不碰生产代码不碰绿）；小数余量与拒绝余量
 *       区间吸收微量补牌与耗时，容忍非掩盖（0.6 vs 1.2 判定余量
 *       远离边界，语义漂移仍会红）。</li>
 * </ul>
 */
class TokenBucketRateLimiterTest extends AbstractEmbeddedRedisTest {

    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    private final TokenBucketRateLimiter limiter;

    /** 字符串模板：直接读桶 Hash 的 tokens 字段（断言 Redis 端事实） */
    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 27-16】构造器注入：显式 @Autowired（测试构造器默认不自动装配） */
    @Autowired
    TokenBucketRateLimiterTest(TokenBucketRateLimiter limiter, StringRedisTemplate stringRedisTemplate) {
        this.limiter = limiter;
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 27-16】突发+匀速恢复：容量 3 可连续用尽，第 4 次拒绝；
     * 睡 250ms 后按速率 10 张/秒补回 2.5 张，再次放行。
     * 桶容量=最大突发量、补充速率=长期平均速率，两参数语义各自实证。
     * ★云延迟校正（云 8.2.13 首跑第 4 次 false→true 的根因）：原测试
     * 四次调用全用速率 10——云 RTT≈40ms 下调用间隙累计 ~160ms，惰性
     * 补牌 1.6 张，第 4 次误放行（纯延迟 flaky，非生产缺陷）。修法
     * 两阶段：阶段 1 用慢速率 0.01（间隙补牌 0.0016 张可忽略，突发
     * 语义纯粹）；阶段 2 睡后换速率 10（脚本按本次调用传入的 rate
     * 惰性补牌，250ms×10=2.5 张）——两参数语义各自实证且不受 RTT 影响。
     */
    @Test
    void burstUpToCapacityThenRefillsOverTime() throws InterruptedException {
        String key = CLEANUP.keyPrefix() + "tb:burst";

        // 阶段 1：慢速率 0.01 张/秒——云 RTT 间隙补牌可忽略（160ms 才
        // 0.0016 张），容量 3 连续用尽后第 4 次必拒（突发上限=容量）
        assertThat(limiter.tryAcquire(key, 3, 0.01)).isTrue();
        assertThat(limiter.tryAcquire(key, 3, 0.01)).isTrue();
        assertThat(limiter.tryAcquire(key, 3, 0.01)).isTrue();
        assertThat(limiter.tryAcquire(key, 3, 0.01))
                .as("满桶用尽后必须拒绝（突发上限=容量，慢速率消 RTT 间隙补牌）").isFalse();

        // 阶段 2：换速率 10 张/秒——脚本按本次传入 rate 惰性补牌，
        // 250ms×10=2.5 张（云 elapsed 更长补更多，封顶容量 3），必放行
        Thread.sleep(250);
        assertThat(limiter.tryAcquire(key, 3, 10))
                .as("10 张/秒×250ms=2.5 张已补回，必须放行").isTrue();
    }

    /**
     * 【文章 27-16】小数余量跨请求累积：容量 1、速率 0.5 张/秒。
     * 用尽后睡 1200ms 只补 0.6 张（<1 拒绝），再睡 1200ms 累计 1.2 张放行。
     * 若每次补牌取整丢弃小数，0.6→0 永远攒不满 1 张，第二次睡眠后仍被拒——
     * 本测试就是"余量保留小数"细节的行为级实证。
     */
    @Test
    void fractionalRefillAccumulatesAcrossRequests() throws InterruptedException {
        String key = CLEANUP.keyPrefix() + "tb:fraction";

        assertThat(limiter.tryAcquire(key, 1, 0.5)).isTrue();
        assertThat(limiter.tryAcquire(key, 1, 0.5)).isFalse();

        Thread.sleep(1200);
        assertThat(limiter.tryAcquire(key, 1, 0.5))
                .as("0.6 张不足 1 张必须拒绝，但小数余量必须保留").isFalse();

        Thread.sleep(1200);
        assertThat(limiter.tryAcquire(key, 1, 0.5))
                .as("累计 1.2 张（0.6+0.6）必须放行——取整丢弃则永远攒不满").isTrue();
    }

    /**
     * 【文章 27-16】批量扣牌：容量 5 慢速率（0.01 张/秒，测试期间补牌可忽略）。
     * 一次索 3 张成功（余 2）→再索 3 张整批拒绝（不部分扣）→索 2 张成功（余 0）
     * →索 1 张拒绝。requested 语义与余量扣减精确对应。
     */
    @Test
    void batchRequestedDeductsMultipleTokens() {
        String key = CLEANUP.keyPrefix() + "tb:batch";

        assertThat(limiter.tryAcquire(key, 5, 0.01, 3)).isTrue();
        assertThat(limiter.tryAcquire(key, 5, 0.01, 3))
                .as("余 2 张不足 3 张必须整批拒绝").isFalse();
        assertThat(limiter.tryAcquire(key, 5, 0.01, 2)).isTrue();
        assertThat(limiter.tryAcquire(key, 5, 0.01, 1))
                .as("余量归零后单张也拒绝").isFalse();
    }

    /**
     * 【文章 27-16】前置校验拦截非法参数：五种非法组合全部 false 且不建键。
     * rate≤0 若进脚本，capacity/rate 除法产生 inf/nan 污染桶状态——
     * 必须拦在 Java 侧门外（hasKey false 证明脚本根本没执行）。
     */
    @Test
    void invalidParamsRejectedWithoutCreatingKey() {
        String key = CLEANUP.keyPrefix() + "tb:invalid";

        assertThat(limiter.tryAcquire(key, 0, 1)).as("capacity<1").isFalse();
        assertThat(limiter.tryAcquire(key, 5, 0)).as("rate=0").isFalse();
        assertThat(limiter.tryAcquire(key, 5, -1)).as("rate<0").isFalse();
        assertThat(limiter.tryAcquire(key, 5, 1, 0)).as("requested<1").isFalse();
        assertThat(limiter.tryAcquire(key, 5, 1, 6)).as("requested>capacity 永远不可能满足").isFalse();

        assertThat(stringRedisTemplate.hasKey(key))
                .as("非法参数不进脚本：桶键绝不创建").isFalse();
    }

    /**
     * 【文章 27-16】拒绝不扣牌：容量 2 用尽后再请求被拒，
     * 直接读 Hash tokens 字段必须≈0（不是负数）——被拒请求不消耗额度，
     * 与滑动窗口"拒绝不留痕"语义一致。
     */
    @Test
    void rejectionDoesNotDeductTokens() {
        String key = CLEANUP.keyPrefix() + "tb:no-deduct";

        assertThat(limiter.tryAcquire(key, 2, 0.01)).isTrue();
        assertThat(limiter.tryAcquire(key, 2, 0.01)).isTrue();
        assertThat(limiter.tryAcquire(key, 2, 0.01)).isFalse();

        Object tokens = stringRedisTemplate.opsForHash().get(key, "tokens");
        assertThat(tokens).isNotNull();
        assertThat(Double.parseDouble(tokens.toString()))
                .as("拒绝后余量原样写回：≈0 且绝不为负").isBetween(0.0, 0.05);
    }

    /** 【文章 27-16】类级清场：SCAN 本 runId 前缀 + UNLINK 批删 */
    @AfterAll
    static void cleanupKeys() {
        CLEANUP.cleanup();
    }
}