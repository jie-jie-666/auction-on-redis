package com.example.gavel.ratelimit;

import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.TestKeyCleanup;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【文章 27-16】【复杂】SlidingWindowRateLimiter 镜像测试：ZSet 时刻序列，任意窗口严格限额。
 *
 * <p>验证什么（与主代码三个细节一一对应）：
 * <ol>
 *   <li>限额内放行、超限拒绝且<b>拒绝不留痕</b>（ZCARD 只记放行请求）；</li>
 *   <li>member 每次唯一：N 次放行 ZCARD==N（固定 member 会永远是 1）；</li>
 *   <li>窗口滑动：陈旧请求被 ZREMRANGEBYSCORE 裁剪后名额释放；</li>
 *   <li>EXPIRE 每次续期（与固定窗口"只首设"相反，键必须活得比窗口长）；</li>
 *   <li>并发 8 线程抢 5 个名额：Lua 原子性保证恰好 5 个成功，绝不超限。</li>
 * </ol>
 *
 * <p>隔离纪律：键全部 TestKeyCleanup 前缀；亚秒窗口测试的睡眠留足
 * 裁剪余量（窗口 500ms 睡 650ms），防边界抖动误红。
 *
 * <p>【复杂】复杂点：①并发原子性——8 线程 CyclicBarrier 对齐同时
 * 抢 5 个名额恰 5 成功且 ZCARD==5：裁剪+计数+判断+写入+续期五步
 * 一个 Lua 脚本，无「同时看到剩 1 双双放行」的读-改-写竞态；
 * ②唯一 member+拒绝不留痕——固定 member 则 ZADD 覆盖、ZCARD
 * 永远 1 限流彻底失效；先 ZADD 再判断则拒绝占名额——N 次放行
 * ZCARD==N 且拒绝后不变才同时实证两个细节；③亚秒窗口滑动
 * 测量——500ms 窗口用尽睡 650ms 陈旧成员被 ZREMRANGEBYSCORE
 * 裁剪名额释放（毫秒精度是固定窗口秒粒度做不到的）；④EXPIRE
 * 每次续期（与固定窗口「只首设」相反）——TTL=ceil(窗口)+1
 * 缓冲，睡 300ms 再请求 TTL 重置回≈3s，键必须活得比窗口长。
 * 读者需注意：TTL 断言 [2800,3000]ms 吸收耗时；并发线程
 * join(10s) 防挂死预算；睡眠留裁剪余量防边界抖动误红。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：ZSet 滑动窗口限流全契约——限额内放行超限
 *       拒绝且拒绝不留痕/member 每次唯一 N 放行 ZCARD==N/窗口
 *       滑动裁剪陈旧请求释放名额/EXPIRE 每次续期键活得比窗口长/
 *       并发 8 线程抢 5 名额恰好 5 成功绝不超限。</li>
 *   <li><b>②怎么测</b>：真实 Redis+StringRedisTemplate 直接读
 *       ZCARD/TTL（断言 Redis 端事实）+runId 前缀键+500ms 亚秒
 *       窗口睡 650ms+「睡 300ms 再请求 TTL 重置≈3s」续期编排
 *       +CyclicBarrier(8)+AtomicInteger 成功计数+join(10s)
 *       +@AfterAll SCAN+UNLINK。</li>
 *   <li><b>③为什么可以这样测</b>：恰 5 成功是调度无关的原子性
 *       不变量（性质断言）——无论线程怎么交错 Lua 串行执行保证
 *       不超限；唯一 member/拒绝不留痕/续期重置是脚本确定性契约
 *       精确断言；睡眠留裁剪余量、TTL 区间吸收耗时——容忍窗口
 *       防边界抖动假红，非掩盖语义漂移。</li>
 * </ul>
 */
class SlidingWindowRateLimiterTest extends AbstractEmbeddedRedisTest {

    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    private final SlidingWindowRateLimiter limiter;

    /** 字符串模板：直接读 ZSet 的 ZCARD/TTL（断言 Redis 端事实） */
    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 27-16】构造器注入：显式 @Autowired（测试构造器默认不自动装配） */
    @Autowired
    SlidingWindowRateLimiterTest(SlidingWindowRateLimiter limiter, StringRedisTemplate stringRedisTemplate) {
        this.limiter = limiter;
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 27-16】限额+唯一 member+拒绝不留痕三合一：
     * 3 次放行后 ZCARD==3（每次 UUID member 新增而非覆盖）；
     * 第 4 次拒绝后 ZCARD 仍是 3（被拒请求不写入 ZSet）。
     * 若用固定 member，ZCARD 永远 1、限流彻底失效；
     * 若先 ZADD 再判断，拒绝会占名额、ZCARD 变 4。
     */
    @Test
    void allowsUpToLimitAndRejectedRequestsLeaveNoTrace() {
        String key = CLEANUP.keyPrefix() + "sw:limit";

        assertThat(limiter.tryAcquire(key, 3, Duration.ofSeconds(10))).isTrue();
        assertThat(limiter.tryAcquire(key, 3, Duration.ofSeconds(10))).isTrue();
        assertThat(limiter.tryAcquire(key, 3, Duration.ofSeconds(10))).isTrue();
        assertThat(stringRedisTemplate.opsForZSet().zCard(key))
                .as("member 每次唯一：3 次放行必须有 3 个成员").isEqualTo(3L);

        assertThat(limiter.tryAcquire(key, 3, Duration.ofSeconds(10))).isFalse();
        assertThat(stringRedisTemplate.opsForZSet().zCard(key))
                .as("拒绝不留痕：被拒请求不占窗口名额").isEqualTo(3L);
    }

    /**
     * 【文章 27-16】窗口滑动释放名额：500ms 窗口用尽后睡 650ms，
     * 陈旧成员被 ZREMRANGEBYSCORE 裁剪，新请求放行且 ZCARD 归 1。
     * 亚秒窗口（毫秒精度）是固定窗口秒粒度做不到的。
     */
    @Test
    void windowSlidesAndReleasesQuota() throws InterruptedException {
        String key = CLEANUP.keyPrefix() + "sw:slide";

        assertThat(limiter.tryAcquire(key, 2, Duration.ofMillis(500))).isTrue();
        assertThat(limiter.tryAcquire(key, 2, Duration.ofMillis(500))).isTrue();
        assertThat(limiter.tryAcquire(key, 2, Duration.ofMillis(500))).isFalse();

        Thread.sleep(650);
        assertThat(limiter.tryAcquire(key, 2, Duration.ofMillis(500)))
                .as("陈旧请求滑出窗口后名额必须释放").isTrue();
        assertThat(stringRedisTemplate.opsForZSet().zCard(key))
                .as("裁剪后只剩本次请求一个成员").isEqualTo(1L);
    }

    /**
     * 【文章 27-16】EXPIRE 每次续期：2s 窗口的键 TTL=ceil(2)+1=3s；
     * 睡 300ms 后再请求，TTL 必须被重置回≈3s（而不是递减到 2.7s）。
     * 键活得比窗口长，窗口还在计数键先没了的事故不会发生。
     */
    @Test
    void ttlRenewedOnEveryAcquire() throws InterruptedException {
        String key = CLEANUP.keyPrefix() + "sw:ttl-renew";

        assertThat(limiter.tryAcquire(key, 5, Duration.ofSeconds(2))).isTrue();
        Thread.sleep(300);
        assertThat(limiter.tryAcquire(key, 5, Duration.ofSeconds(2))).isTrue();

        Long ttlMillis = stringRedisTemplate.getExpire(key, TimeUnit.MILLISECONDS);
        assertThat(ttlMillis).isNotNull();
        assertThat(ttlMillis).as("续期后 TTL 必须重置回窗口秒数+1 缓冲（≈3s）")
                .isBetween(2800L, 3000L);
    }

    /**
     * 【文章 27-16】并发原子性：8 线程 barrier 对齐同时抢 5 个名额，
     * 恰好 5 个成功且 ZCARD==5。裁剪+计数+判断+写入+续期五步一个脚本，
     * 并发请求不会同时看到"额度还剩 1"而双双放行。
     */
    @Test
    void concurrentAcquireNeverExceedsLimit() throws Exception {
        String key = CLEANUP.keyPrefix() + "sw:concurrent";
        CyclicBarrier barrier = new CyclicBarrier(8);
        AtomicInteger successes = new AtomicInteger();

        Runnable requester = () -> {
            try {
                barrier.await(5, TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
            if (limiter.tryAcquire(key, 5, Duration.ofSeconds(10))) {
                successes.incrementAndGet();
            }
        };
        Thread[] threads = new Thread[8];
        for (int i = 0; i < 8; i++) {
            threads[i] = new Thread(requester, "sw-requester-" + i);
            threads[i].start();
        }
        for (Thread thread : threads) {
            thread.join(10_000);
        }

        assertThat(successes.get()).as("并发抢名额恰好放行 limit 个").isEqualTo(5);
        assertThat(stringRedisTemplate.opsForZSet().zCard(key)).isEqualTo(5L);
    }

    /** 【文章 27-16】类级清场：SCAN 本 runId 前缀 + UNLINK 批删 */
    @AfterAll
    static void cleanupKeys() {
        CLEANUP.cleanup();
    }
}