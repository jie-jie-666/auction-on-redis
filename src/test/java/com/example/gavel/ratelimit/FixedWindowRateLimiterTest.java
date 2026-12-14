package com.example.gavel.ratelimit;

import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.TestKeyCleanup;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【文章 27-16】【复杂】FixedWindowRateLimiter 镜像测试：INCR+EXPIRE 原子 Lua 固定窗口。
 *
 * <p>验证什么（与主代码 Lua 逐行注释一一对应）：
 * <ol>
 *   <li>限额内放行、超限拒绝（INCR 原子计数，无读-改-写竞态）；</li>
 *   <li>拒绝也计数：被拒请求已计入 count（防重试风暴挤占窗口的严格语义）；</li>
 *   <li>只首设 TTL：后续请求不续期（否则窗口永不关，用户被永久限流）；</li>
 *   <li>TTL 到期键自动删除、额度重置（无需定时任务清理计数器）。</li>
 * </ol>
 *
 * <p>隔离纪律：键全部 TestKeyCleanup 前缀，每测试独立键名；
 * 时间断言留足调度余量（睡眠下界收紧、TTL 上界放宽）。
 *
 * <p>【复杂】复杂点：①Lua 原子计数与严格语义——先 INCR 后判断无
 * 读-改-写竞态；拒绝也计数（2 放行+2 拒绝后 GET 读回 "4" 而非
 * "2"）——若「先 GET 判断再 INCR」拒绝不计数，重试风暴可无限
 * 挤占窗口（主代码注释「不这么写」的测试侧实证）；②只首设
 * TTL 测量——首请求后读 TTL→睡 300ms→再请求→再读 TTL 必须
 * 更小（若每次都 EXPIRE，TTL 被重置回窗口全长，窗口永不关
 * 用户被永久限流）；③关窗时序——1s 窗口额度用尽睡 1200ms 键
 * 自动删除，下次请求重新开窗（TTL 就是关窗器，无需定时清理）。
 * 读者需注意：限额测试窗口给 10s 保证测试期间绝不跨窗（排除
 * 时间因素干扰计数断言）；睡眠下界收紧 TTL 上界放宽防调度抖动。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：固定窗口限流 Lua 契约——限额内放行超限
 *       拒绝（INCR 原子计数）、拒绝也计数（防重试风暴严格语义）、
 *       只首设 TTL 不续期（窗口必须能关）、TTL 到期键自动删除
 *       额度重置（无需定时任务）。</li>
 *   <li><b>②怎么测</b>：真实 Redis+Spring 上下文注入 limiter 与
 *       StringRedisTemplate（直接 GET 计数键值/getExpire 读 TTL，
 *       断言 Redis 端事实）；键全 TestKeyCleanup 前缀每测试独立；
 *       只首设 TTL 用「读 TTL→睡 300ms→再请求→再读 TTL 必须
 *       更小」单调递减编排；窗口重置用 1s 短窗口+睡 1200ms 睡过
 *       TTL；@AfterAll SCAN+UNLINK。</li>
 *   <li><b>③为什么可以这样测</b>：计数值/拒绝计数/TTL 单调递减是
 *       Lua 脚本的确定性语义，精确断言合法；窗口给 10s 排除时间
 *       因素、短窗口测试睡眠留余量——时间断言是性质断言（下界
 *       证明睡眠发生、上界防抖动）非精确计时；TTL 自动关窗是
 *       Redis 过期机制的确定性行为，无需 mock 时钟。</li>
 * </ul>
 */
class FixedWindowRateLimiterTest extends AbstractEmbeddedRedisTest {

    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    private final FixedWindowRateLimiter limiter;

    /** 字符串模板：直接读计数键的值/TTL（断言 Redis 端事实而非仅返回值） */
    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 27-16】构造器注入：显式 @Autowired（测试构造器默认不自动装配） */
    @Autowired
    FixedWindowRateLimiterTest(FixedWindowRateLimiter limiter, StringRedisTemplate stringRedisTemplate) {
        this.limiter = limiter;
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 27-16】限额语义：limit=3 时前 3 次放行、第 4 次拒绝。
     * 窗口给 10s 保证测试期间绝不跨窗（排除时间因素干扰计数断言）。
     */
    @Test
    void allowsUpToLimitThenRejects() {
        String key = CLEANUP.keyPrefix() + "fw:limit";

        assertThat(limiter.tryAcquire(key, 3, Duration.ofSeconds(10))).isTrue();
        assertThat(limiter.tryAcquire(key, 3, Duration.ofSeconds(10))).isTrue();
        assertThat(limiter.tryAcquire(key, 3, Duration.ofSeconds(10))).isTrue();
        assertThat(limiter.tryAcquire(key, 3, Duration.ofSeconds(10)))
                .as("第 4 次超出限额必须拒绝").isFalse();
    }

    /**
     * 【文章 27-16】拒绝也计数：2 放行+2 拒绝后计数值必须是 4（不是 2）。
     * 语法点：直接 GET 计数键读回字符串数字——Lua 先 INCR 后判断，
     * 被拒请求同样占计数。若"先 GET 判断再 INCR"，拒绝不计数，
     * 重试风暴会无限挤占窗口（主代码注释里"不这么写"的测试侧实证）。
     */
    @Test
    void rejectedRequestsStillIncrementCounter() {
        String key = CLEANUP.keyPrefix() + "fw:count-rejected";

        assertThat(limiter.tryAcquire(key, 2, Duration.ofSeconds(10))).isTrue();
        assertThat(limiter.tryAcquire(key, 2, Duration.ofSeconds(10))).isTrue();
        assertThat(limiter.tryAcquire(key, 2, Duration.ofSeconds(10))).isFalse();
        assertThat(limiter.tryAcquire(key, 2, Duration.ofSeconds(10))).isFalse();

        assertThat(stringRedisTemplate.opsForValue().get(key))
                .as("拒绝也计数：4 次请求后计数必须是 4").isEqualTo("4");
    }

    /**
     * 【文章 27-16】只首设 TTL：第二次请求不续期，TTL 随时间单调递减。
     * 编排：首请求后读 TTL→睡 300ms→再请求→再读 TTL，第二次必须更小。
     * 若每次都 EXPIRE（滑动过期），TTL 会被重置回窗口全长，窗口永不关。
     */
    @Test
    void ttlSetOnlyOnFirstRequestNotRenewed() throws InterruptedException {
        String key = CLEANUP.keyPrefix() + "fw:ttl-once";

        assertThat(limiter.tryAcquire(key, 5, Duration.ofSeconds(2))).isTrue();
        Long firstTtl = stringRedisTemplate.getExpire(key, TimeUnit.MILLISECONDS);
        assertThat(firstTtl).isNotNull().isBetween(1L, 2000L);

        Thread.sleep(300);
        assertThat(limiter.tryAcquire(key, 5, Duration.ofSeconds(2))).isTrue();
        Long secondTtl = stringRedisTemplate.getExpire(key, TimeUnit.MILLISECONDS);

        assertThat(secondTtl).isNotNull();
        assertThat(secondTtl).as("第二次请求不得续期：TTL 必须比首读时小")
                .isLessThan(firstTtl);
    }

    /**
     * 【文章 27-16】窗口到期自动重置：1s 窗口额度用尽后，睡过 TTL 键消失、
     * 下次请求重新开窗放行——TTL 就是"关窗器"，无需任何定时清理任务。
     */
    @Test
    void windowExpiryResetsQuotaAutomatically() throws InterruptedException {
        String key = CLEANUP.keyPrefix() + "fw:reset";

        assertThat(limiter.tryAcquire(key, 1, Duration.ofSeconds(1))).isTrue();
        assertThat(limiter.tryAcquire(key, 1, Duration.ofSeconds(1))).isFalse();

        Thread.sleep(1200);
        assertThat(stringRedisTemplate.hasKey(key))
                .as("窗口到期键必须自动删除（EXPIRE 关窗）").isFalse();
        assertThat(limiter.tryAcquire(key, 1, Duration.ofSeconds(1)))
                .as("新窗口首个请求必须重新放行").isTrue();
    }

    /** 【文章 27-16】类级清场：SCAN 本 runId 前缀 + UNLINK 批删 */
    @AfterAll
    static void cleanupKeys() {
        CLEANUP.cleanup();
    }
}