package com.example.gavel.ratelimit;

import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.ExternalResidualCleanup;
import com.example.gavel.support.TestKeyCleanup;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.redisson.api.RRateLimiter;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【文章 27-16】【复杂】RedissonRateLimiter 镜像测试：RRateLimiter 内置令牌桶第四路线。
 *
 * <p>验证什么：
 * <ol>
 *   <li>限额语义：每 interval 发放 rate 张，用尽即拒（OVERALL 全实例共享）；</li>
 *   <li>批量取牌：permits 张一次扣，余量不足整批拒绝不部分扣；</li>
 *   <li>trySetRate 幂等：已存在配置时不覆盖（换大 rate 再调也改不了配置）；</li>
 *   <li>删键自愈：键被删后下次取牌按原参数自动重建（每次调用幂等初始化的价值）；</li>
 *   <li>前置校验：rate&lt;1/间隔非正/permits&lt;1 直接 false 不建键；</li>
 *   <li>间隔过后许可恢复（服务端时钟补牌，令牌桶语义）。</li>
 * </ol>
 *
 * <p>隔离纪律（任务33 修正，云 db15 实测×10 持久残留的根因）：
 * 配置 Hash 键落 TestKeyCleanup 前缀下，SCAN+UNLINK 可清；但许可
 * 计数键被 Redisson 加 {} hash-tag 包裹成 {前缀rr:*}:permits/:value，
 * 键首字符是 '{'，逃逸 runId 前缀 SCAN；且无 TTL（Lua 源码实证：
 * 仅 keepAliveTime&gt;0 或配置 Hash 有 TTL 才 pexpire，trySetRate 不设
 * keepAliveTime）永不过期。故许可键由 ExternalResidualCleanup 退出
 * 钩子按模式定向清（本地内嵌随进程销毁零操作），db15 无需手工
 * UNLINK 即归零。
 *
 * <p>【复杂】复杂点：①hash-tag 逃逸+无 TTL 双根因（任务33 修复，
 * 云 db15 实测×10 持久残留）——配置 Hash 键落 runId 前缀下 SCAN
 * 可清；许可计数键被 Redisson 加 {} 包裹成 {前缀rr:*}:permits/:value，
 * 键首字符 '{' 逃逸前缀 SCAN；且无 TTL（Lua 源码实证：仅
 * keepAliveTime&gt;0 或配置 Hash 有 TTL 才 pexpire，trySetRate 不设
 * keepAliveTime）永不过期——ExternalResidualCleanup 退出钩子按模式
 * 定向清是唯一合法清场路径；②trySetRate 幂等不覆盖——rate=2
 * 用尽后换 rate=100 再调仍拒，getConfig 读回 rate=2 实证配置未变
 * （误用 setRate 强制覆盖，额度凭空复活）；③删键自愈——手动
 * delete 后下次取牌按原参数幂等初始化重建满额放行，「每次调用
 * 幂等初始化」的价值实证；④补牌时序——rate=1/1s 用尽睡 1200ms
 * 服务端时钟补牌≥1 张再放行。读者需注意：@AfterAll 显式
 * registerPattern("{gavel:test:*:rr:*") 保证单跑本类时钩子登记不缺席；
 * 限额测试间隔给 10s 排除测试期间补牌对计数断言的干扰。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：RRateLimiter 内置令牌桶第四路线全契约——
 *       每 interval 发放 rate 张用尽即拒（OVERALL 全实例共享）/
 *       批量取牌余量不足整批拒不部分扣/trySetRate 幂等不覆盖/
 *       删键自愈重建/非法参数前置拒不建键/间隔过后许可恢复
 *       （服务端时钟补牌，长期平均速率语义）。</li>
 *   <li><b>②怎么测</b>：真实 Redis+RedissonClient 与服务同一客户端
 *       （getConfig 读回配置/isExists 实证不建键/delete 手动删键）
 *       +runId 前缀键+「用尽 rate=2 再换 rate=100」幂等编排+短间隔
 *       1s 睡 1200ms+@AfterAll 配置键 SCAN+UNLINK、许可键
 *       registerPattern 交退出钩子。</li>
 *   <li><b>③为什么可以这样测</b>：Redisson Lua 确定性语义（限额/
 *       批量/幂等/自愈）精确断言合法；hash-tag 逃逸+无 TTL 是键
 *       命名机制事实（Lua 源码实证），退出钩子是这类键唯一合法
 *       清场而非随意设计；补牌睡眠留余量是性质断言（≥1 张必补）
 *       依赖服务端时钟不依赖客户端精确计时。</li>
 * </ul>
 */
class RedissonRateLimiterTest extends AbstractEmbeddedRedisTest {

    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    private final RedissonRateLimiter limiter;

    /** Redisson 客户端：直接观察限流器配置/存在性（与服务同一客户端） */
    private final RedissonClient redisson;

    /** 【文章 27-16】构造器注入：显式 @Autowired（测试构造器默认不自动装配） */
    @Autowired
    RedissonRateLimiterTest(RedissonRateLimiter limiter, RedissonClient redisson) {
        this.limiter = limiter;
        this.redisson = redisson;
    }

    /**
     * 【文章 27-16】限额语义：rate=3/10s 前 3 次放行、第 4 次拒绝。
     * 间隔给 10s 保证测试期间不触发补牌（排除时间因素干扰计数断言）。
     */
    @Test
    void allowsUpToRateThenRejects() {
        String key = CLEANUP.keyPrefix() + "rr:limit";

        assertThat(limiter.tryAcquire(key, 3, Duration.ofSeconds(10))).isTrue();
        assertThat(limiter.tryAcquire(key, 3, Duration.ofSeconds(10))).isTrue();
        assertThat(limiter.tryAcquire(key, 3, Duration.ofSeconds(10))).isTrue();
        assertThat(limiter.tryAcquire(key, 3, Duration.ofSeconds(10)))
                .as("许可用尽必须非阻塞拒绝").isFalse();
    }

    /**
     * 【文章 27-16】批量取牌：rate=5 一次索 3 张成功（余 2）→再索 3 张
     * 整批拒绝（不部分扣）→索 2 张成功（余 0）→单张拒绝。
     */
    @Test
    void batchPermitsDeductExactly() {
        String key = CLEANUP.keyPrefix() + "rr:batch";

        assertThat(limiter.tryAcquire(key, 5, Duration.ofSeconds(10), 3)).isTrue();
        assertThat(limiter.tryAcquire(key, 5, Duration.ofSeconds(10), 3))
                .as("余 2 张不足 3 张必须整批拒绝").isFalse();
        assertThat(limiter.tryAcquire(key, 5, Duration.ofSeconds(10), 2)).isTrue();
        assertThat(limiter.tryAcquire(key, 5, Duration.ofSeconds(10), 1)).isFalse();
    }

    /**
     * 【文章 27-16】trySetRate 幂等不覆盖：先按 rate=2 用尽额度，
     * 再以 rate=100 调用——trySetRate 内部 Lua 判断已存在返回 false，
     * 配置仍是 2（getConfig 读回实证），取牌照旧被拒。
     * 若误用 setRate（强制覆盖），配置会被改成 100、额度凭空复活。
     */
    @Test
    void trySetRateDoesNotOverrideExistingConfig() {
        String key = CLEANUP.keyPrefix() + "rr:idempotent";

        assertThat(limiter.tryAcquire(key, 2, Duration.ofSeconds(10))).isTrue();
        assertThat(limiter.tryAcquire(key, 2, Duration.ofSeconds(10))).isTrue();
        assertThat(limiter.tryAcquire(key, 100, Duration.ofSeconds(10)))
                .as("换大 rate 再调不得覆盖已有配置、不得复活额度").isFalse();

        RRateLimiter raw = redisson.getRateLimiter(key);
        assertThat(raw.getConfig().getRate())
                .as("配置必须仍是首次设置的 rate=2").isEqualTo(2L);
    }

    /**
     * 【文章 27-16】删键自愈：额度用尽后人为删除限流器键，
     * 下次取牌 trySetRate 发现不存在按原参数重建、满额放行——
     * "每次调用幂等初始化"让键过期/误删后无需人工干预自动恢复。
     */
    @Test
    void deletedKeySelfHealsOnNextAcquire() {
        String key = CLEANUP.keyPrefix() + "rr:self-heal";

        assertThat(limiter.tryAcquire(key, 1, Duration.ofSeconds(10))).isTrue();
        assertThat(limiter.tryAcquire(key, 1, Duration.ofSeconds(10))).isFalse();

        assertThat(redisson.getRateLimiter(key).delete()).isTrue();
        assertThat(limiter.tryAcquire(key, 1, Duration.ofSeconds(10)))
                .as("键删除后下次调用必须自动重建并放行").isTrue();
    }

    /**
     * 【文章 27-16】前置校验：四种非法参数全部 false 且不建键。
     * 与手写令牌桶同一纪律——非法参数不进 Redis，不产生垃圾键。
     */
    @Test
    void invalidParamsRejectedWithoutCreatingKey() {
        String key = CLEANUP.keyPrefix() + "rr:invalid";

        assertThat(limiter.tryAcquire(key, 0, Duration.ofSeconds(1))).as("rate<1").isFalse();
        assertThat(limiter.tryAcquire(key, 1, Duration.ZERO)).as("间隔为零").isFalse();
        assertThat(limiter.tryAcquire(key, 1, Duration.ofSeconds(-1))).as("间隔为负").isFalse();
        assertThat(limiter.tryAcquire(key, 1, Duration.ofSeconds(1), 0)).as("permits<1").isFalse();

        assertThat(redisson.getRateLimiter(key).isExists())
                .as("非法参数不进 Redis：限流器键绝不创建").isFalse();
    }

    /**
     * 【文章 27-16】间隔过后许可恢复：rate=1/1s 用尽后睡 1200ms，
     * 服务端时钟补牌≥1 张，再次放行——令牌桶"长期平均速率"语义。
     */
    @Test
    void permitsRefillAfterInterval() throws InterruptedException {
        String key = CLEANUP.keyPrefix() + "rr:refill";

        assertThat(limiter.tryAcquire(key, 1, Duration.ofSeconds(1))).isTrue();
        assertThat(limiter.tryAcquire(key, 1, Duration.ofSeconds(1))).isFalse();

        Thread.sleep(1200);
        assertThat(limiter.tryAcquire(key, 1, Duration.ofSeconds(1)))
                .as("一个间隔过后许可必须恢复").isTrue();
    }

    /**
     * 【文章 27-16】类级清场：配置 Hash 键同前缀 SCAN+UNLINK 删除；
     * {} 包裹的 permits/value 许可键扫不到，显式触碰退出清理设施
     * 保证钩子登记（设施 static 块已含 rr 模式，幂等；单跑本类时
     * 无其他类触发设施加载，此调用保证定向清场不缺席）。
     */
    @AfterAll
    static void cleanupKeys() {
        CLEANUP.cleanup();
        ExternalResidualCleanup.registerPattern("{gavel:test:*:rr:*");
    }
}