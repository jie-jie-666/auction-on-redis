package com.example.gavel.ratelimit;

import com.example.gavel.common.BusinessException;
import com.example.gavel.common.RedisKeyConstants;
import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.TestKeyCleanup;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 【文章 27-16】【复杂】RateLimitAspect 镜像测试：注解式声明限流的织入与判定语义。
 *
 * <p>验证什么（与切面主代码注释一一对应）：
 * <ol>
 *   <li>配额内放行：方法体真实执行、返回值原样透传（proceed 不吞语义）；</li>
 *   <li>超限拒绝：抛 BusinessException(4290) 短路，方法体绝不执行
 *       （AtomicInteger 哨兵==0），且拒绝也计数（固定窗口严格语义）；</li>
 *   <li>维度隔离：不同 lotId 各自独立配额（键=RATE+"lot-entry:"+lotId）；</li>
 *   <li>窗口重置：TTL 到期键自动删除、额度恢复（无需定时清理）；</li>
 *   <li>配置错误快速暴露：首参非 long 抛 IllegalStateException，绝不静默放行；</li>
 *   <li>注解属性生效：limit/windowSeconds 按声明值判定（非硬编码默认）。</li>
 * </ol>
 *
 * <p>织入方式（语法机制）：AspectJProxyFactory 手动织入——与容器自动代理
 * 同一套 AspectJ 切点解析与环绕通知机制，但不依赖 MVC/容器代理链路，
 * 判定语义可独立断言；目标类必须 public（CGLIB 子类代理要能继承覆写）。
 * 容器真实织入的实证见 BidControllerRateLimitIntegrationTest。
 *
 * <p>隔离纪律（跨类键碰撞硬化，run3 flaky 根因修复）：lotId 必须真唯一——
 * 旧派生 900000+nanoTime%1_000_000 的模 1e6 每 1ms 回绕，不同调用可产出
 * 相同 id；而本类与 BidControllerRateLimitIntegrationTest 共用同一
 * RATE+"lot-entry:"+lotId 计数键（10s TTL、无每方法清场），一旦撞号
 * 计数跨类累加，配额内调用被误拒 4290（时序依赖型 flaky）。
 * 现改：本类独占 1_100_000_000 基址段 + AtomicLong 递增（去模），
 * 与其余测试类的 id 段互不重叠——同 JVM 全量跑键永不碰撞；
 * 段远离种子 1-8，@AfterAll 兜底 SCAN 测试前缀键，业务键随唯一 id
 * 天然隔离（TTL 到期亦自动消失）。
 *
 * <p>【复杂】复杂点：①CGLIB/Objenesis 代理字段陷阱——代理是
 * Target 的子类实例，但调用经通知链最终执行在传入的目标对象上，
 * 代理自身字段与目标字段是两份，且 Objenesis 绕过构造器创建代理
 * （字段初始化器不执行，proxy.calls 甚至是 null）——哨兵断言必须
 * 读 target.calls，直接读 proxy.calls 是 NPE 或恒 0 的假断言；
 * ②短路独立实证——「抛了异常」不等于「方法体没跑」，超限时
 * calls==3 而非 4，AtomicInteger 哨兵独立证明被拒请求零业务代价；
 * ③跨类键碰撞硬化（run3 flaky 根因修复）——本类与
 * BidControllerRateLimitIntegrationTest 共用 RATE+"lot-entry:"+lotId
 * 计数键（10s TTL、无每方法清场），旧 nanoTime%1e6 每 1ms 回绕撞号，
 * 计数跨类累加、配额内调用被误拒 4290；现独占 1_100_000_000 段
 * +AtomicLong 去模递增，同 JVM 全量跑键永不碰撞；④TTL 窗口断言
 * [8000,10000]ms 吸收落盘到读取之间的耗时。读者需注意：
 * AspectJProxyFactory 手动织入与容器自动代理是同一套 AspectJ
 * 切点/通知机制，判定语义等价（容器真实织入实证见
 * BidControllerRateLimitIntegrationTest）；目标类必须 public
 * （CGLIB 子类代理要能继承覆写）。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：注解式声明限流的织入与判定语义——配额内
 *       放行且 proceed 返回值原样透传/超限抛 4290 短路方法体绝不
 *       执行且拒绝也计数/lotId 维度独立配额/TTL 到期窗口重置/
 *       首参非 long 抛 IllegalStateException 快速暴露绝不静默放行/
 *       limit 与 windowSeconds 注解属性真实生效/默认 50 次 10s 冒烟。</li>
 *   <li><b>②怎么测</b>：真实 Redis+Spring 容器注入真实切面（判定
 *       委托真实 FixedWindowRateLimiter）+AspectJProxyFactory 手动
 *       织入+AtomicInteger 哨兵记录方法体真实执行次数+
 *       StringRedisTemplate 直接 GET 计数键/getExpire 读 TTL（断言
 *       Redis 端事实）+独占 1.1e9 id 段+@AfterAll 兜底 SCAN+UNLINK。</li>
 *   <li><b>③为什么可以这样测</b>：手动织入与容器同一套机制、判定
 *       语义等价，独立断言合法；4290 错误码/哨兵计数/计数键值是
 *       Lua 确定性语义的冻结契约，精确断言；TTL 区间吸收耗时非
 *       精确计时；独占 id 段是 run3 根因修复（跨类键碰撞属时序
 *       依赖型 flaky），段基址互异+段内单调=绝对唯一。</li>
 * </ul>
 */
class RateLimitAspectTest extends AbstractEmbeddedRedisTest {

    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    /** 被测切面：容器注入真实实例（判定委托真实 FixedWindowRateLimiter+内嵌 Redis） */
    private final RateLimitAspect aspect;

    /** 字符串模板：直接读计数键值/TTL（断言 Redis 端事实而非仅返回值） */
    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 27-16】构造器注入：显式 @Autowired（测试构造器默认不自动装配） */
    @Autowired
    RateLimitAspectTest(RateLimitAspect aspect, StringRedisTemplate stringRedisTemplate) {
        this.aspect = aspect;
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 27-16】目标类：public 供 CGLIB 代理；方法体用计数器记录真实执行次数
     * （短路断言的哨兵——"抛了异常"不等于"方法体没跑"，必须独立实证）。
     */
    public static class Target {

        /** 方法体执行次数哨兵：超限短路时必须为 0 */
        public final AtomicInteger calls = new AtomicInteger();

        /** 默认配额（50/10s）：常规入口闸门形态 */
        @RateLimit
        public String bid(long lotId) {
            calls.incrementAndGet();
            return "ok-" + lotId;
        }

        /** 自定义配额（3 次/10 秒）：验证注解属性真实生效 */
        @RateLimit(limit = 3, windowSeconds = 10)
        public String strict(long lotId) {
            calls.incrementAndGet();
            return "strict-" + lotId;
        }

        /** 短窗口（2 次/1 秒）：验证 TTL 到期额度自动重置 */
        @RateLimit(limit = 2, windowSeconds = 1)
        public String shortWindow(long lotId) {
            calls.incrementAndGet();
            return "short-" + lotId;
        }

        /** 错误配置：首参 String 违反"首参 long 拍品 id"约定，必须快速暴露 */
        @RateLimit
        public String badConfig(String notALotId) {
            calls.incrementAndGet();
            return "never";
        }
    }

    /**
     * 【文章 27-16】手动织入：与容器自动代理同一套 AspectJ 机制。
     *
     * <p>语法机制（踩坑记录）：CGLIB 代理是 Target 的子类实例，但方法调用
     * 经通知链最终执行在传入的目标对象上——代理实例自身的字段与目标字段
     * 是两份，且 Objenesis 绕过构造器创建代理（字段初始化器不执行，
     * proxy.calls 甚至是 null）。因此哨兵断言必须读目标对象的 calls，
     * 绝不能直接读 proxy.calls（NPE 或恒 0 的假断言）。
     */
    private Target proxied(Target target) {
        AspectJProxyFactory factory = new AspectJProxyFactory(target);
        factory.addAspect(aspect);
        return factory.getProxy();
    }

    /** 本类专属 id 段基址：与其余测试类（1.2/1.3/1.4 段）互不重叠，跨类键天然隔离 */
    private static final long LOT_ID_BASE = 1_100_000_000L;

    /** 段内递增序号：AtomicLong 保证并发调用也不重号（去模，无回绕） */
    private static final AtomicLong LOT_ID_SEQ = new AtomicLong();

    /**
     * 唯一 lotId：本类独占基址段 + AtomicLong 递增。
     * 为什么不用 nanoTime%1e6：模每 1ms 回绕，跨类可撞号→同一
     * RATE+"lot-entry:" 计数键跨类累加→配额内误拒 4290（run3 实测）。
     * 段基址互异 + 段内单调递增 = 同 JVM 全量跑绝对唯一。
     */
    private long freshLotId() {
        return LOT_ID_BASE + LOT_ID_SEQ.incrementAndGet();
    }

    /**
     * 【文章 27-16】配额内放行：3 次调用全部执行，返回值原样透传。
     * 语法点：proceed() 的返回值必须原样带回——切面吞返回值等于破坏业务语义。
     */
    @Test
    void withinQuotaProceedsAndReturnsValue() {
        Target target = new Target();
        Target proxy = proxied(target);
        long lotId = freshLotId();

        assertThat(proxy.strict(lotId)).isEqualTo("strict-" + lotId);
        assertThat(proxy.strict(lotId)).isEqualTo("strict-" + lotId);
        assertThat(proxy.strict(lotId)).isEqualTo("strict-" + lotId);

        assertThat(target.calls.get()).as("配额内方法体必须真实执行 3 次").isEqualTo(3);
    }

    /**
     * 【文章 27-16】超限短路：第 4 次抛 4290 且方法体绝不执行；拒绝也计数。
     *
     * <p>语法点：短路断言用 calls 哨兵独立实证（==3 而非 4）——被拒请求
     * 零业务代价（不触方法体）；计数键 GET 读回 "4"：固定窗口"拒绝也计数"
     * 语义（重试风暴挤占窗口，防刷价严格纪律），若先判断再 INCR 拒绝不计数，
     * 重试风暴可无限挤占窗口。
     */
    @Test
    void overQuotaThrows4290ShortCircuitsAndStillCounts() {
        Target target = new Target();
        Target proxy = proxied(target);
        long lotId = freshLotId();
        proxy.strict(lotId);
        proxy.strict(lotId);
        proxy.strict(lotId);

        assertThatThrownBy(() -> proxy.strict(lotId))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getCode()).isEqualTo(4290));

        assertThat(target.calls.get()).as("超限请求必须短路：方法体只执行过 3 次").isEqualTo(3);
        String key = RedisKeyConstants.RATE + "lot-entry:" + lotId;
        assertThat(stringRedisTemplate.opsForValue().get(key))
                .as("拒绝也计数：4 次请求后计数必须是 4").isEqualTo("4");
    }

    /**
     * 【文章 27-16】维度隔离：lot A 配额用尽被拒，lot B 不受影响照常放行。
     * 语法点：键=RATE+"lot-entry:"+lotId——拍品维度独立计数，
     * 与用户维度 RATE+"bid:"+userId 键段不同，两道闸门互不干扰。
     */
    @Test
    void differentLotsHaveIndependentQuota() {
        Target target = new Target();
        Target proxy = proxied(target);
        long lotA = freshLotId();
        long lotB = freshLotId();
        proxy.strict(lotA);
        proxy.strict(lotA);
        proxy.strict(lotA);

        assertThatThrownBy(() -> proxy.strict(lotA))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getCode()).isEqualTo(4290));
        assertThat(proxy.strict(lotB))
                .as("另一拍品配额独立：不受 lot A 用尽影响").isEqualTo("strict-" + lotB);
    }

    /**
     * 【文章 27-16】窗口重置：1s 窗口配额用尽后睡过 TTL，键消失、额度恢复。
     * 语法点：TTL 就是"关窗器"（只首设 TTL，到期自动删除计数键），
     * 无需任何定时清理任务——与 FixedWindowRateLimiterTest 同构，
     * 这里实证经切面路径同样成立。
     */
    @Test
    void windowExpiryResetsQuota() throws InterruptedException {
        Target target = new Target();
        Target proxy = proxied(target);
        long lotId = freshLotId();
        proxy.shortWindow(lotId);
        proxy.shortWindow(lotId);
        assertThatThrownBy(() -> proxy.shortWindow(lotId))
                .isInstanceOf(BusinessException.class);

        Thread.sleep(1200);
        String key = RedisKeyConstants.RATE + "lot-entry:" + lotId;
        assertThat(stringRedisTemplate.hasKey(key))
                .as("窗口到期计数键必须自动删除").isFalse();
        assertThat(proxy.shortWindow(lotId))
                .as("新窗口首个请求必须重新放行").isEqualTo("short-" + lotId);
    }

    /**
     * 【文章 27-16】配置错误快速暴露：首参非 long 抛 IllegalStateException。
     * 语法点：约定校验绝不静默放行——静默放行=限流形同虚设（比报错更隐蔽）；
     * 方法体同样不得执行（calls==0），错误在第一次调用就暴露。
     */
    @Test
    void nonLongFirstParameterFailsFast() {
        Target target = new Target();
        Target proxy = proxied(target);

        assertThatThrownBy(() -> proxy.badConfig("not-a-lot-id"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("@RateLimit");
        assertThat(target.calls.get()).as("配置错误必须短路：方法体绝不执行").isEqualTo(0);
    }

    /**
     * 【文章 27-16】注解属性生效：limit=3 精确判定（第 3 次过第 4 次拒），
     * windowSeconds=10 落盘 TTL≈10s——配额与窗口都来自注解声明而非硬编码。
     */
    @Test
    void annotationAttributesDriveQuotaAndWindow() {
        Target target = new Target();
        Target proxy = proxied(target);
        long lotId = freshLotId();
        proxy.strict(lotId);
        proxy.strict(lotId);
        proxy.strict(lotId);
        assertThatThrownBy(() -> proxy.strict(lotId))
                .isInstanceOf(BusinessException.class);

        String key = RedisKeyConstants.RATE + "lot-entry:" + lotId;
        Long ttlMillis = stringRedisTemplate.getExpire(key, TimeUnit.MILLISECONDS);
        assertThat(ttlMillis).isNotNull()
                .as("windowSeconds=10 必须落盘为≈10s TTL（只首设，随时间递减）")
                .isBetween(8_000L, 10_000L);
    }

    /**
     * 【文章 27-16】默认配额冒烟：@RateLimit 无参声明=50 次/10 秒，
     * 单笔调用放行（生产入口闸门配额远高于正常竞买人频率，冒烟绝不触发）。
     */
    @Test
    void defaultQuotaAllowsSingleCall() {
        Target target = new Target();
        Target proxy = proxied(target);
        long lotId = freshLotId();

        assertThat(proxy.bid(lotId)).isEqualTo("ok-" + lotId);
        assertThat(target.calls.get()).isEqualTo(1);
    }

    /** 【文章 27-16】类级清场：SCAN 本 runId 前缀 + UNLINK 批删（兜底） */
    @AfterAll
    static void cleanupKeys() {
        CLEANUP.cleanup();
    }
}