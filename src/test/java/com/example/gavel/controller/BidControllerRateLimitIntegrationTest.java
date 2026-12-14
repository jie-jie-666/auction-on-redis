package com.example.gavel.controller;

import com.example.gavel.common.BusinessException;
import com.example.gavel.common.RedisKeyConstants;
import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.TestKeyLedger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.mock.web.MockHttpServletRequest;

import java.math.BigDecimal;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 【文章 27-16】【复杂】BidController @RateLimit 容器织入集成测试：真实代理链上的入口闸门。
 *
 * <p>验证什么（与 RateLimitAspectTest 的手动织入互补——这里证明容器自动代理生效）：
 * <ol>
 *   <li>真实织入：容器里的 BidController 是 AOP 代理（CGLIB 子类），
 *       @RateLimit 注解被 AopAutoConfiguration 的自动代理 creator 识别织入；</li>
 *   <li>先闸门后身份：51 次无身份请求——前 50 次进方法体抛 401（未登录），
 *       第 51 次被切面短路抛 4290（限流判定先于 resolveUserId 执行）；</li>
 * </ol>
 *
 * <p>为什么用无身份请求打探针：401 在 resolveUserId 就抛出，绝不触
 * BidService/DB/防重键——51 次探针只留下入口计数键一个 Redis 写，
 * 测试代价最小且断言目标纯粹（切面行为，不掺业务链路）。
 * 直接调用代理 bean 的方法（MVC 也是经代理调用，路径等价），
 * 不依赖 MockMvc 的 servlet 分发链。
 *
 * <p>语法机制（踩坑记录）：直接调 bean 方法时 BusinessException 原样上抛——
 * GlobalExceptionHandler 是 MVC 层 @RestControllerAdvice，只在 servlet
 * 分发链生效，不经 MockMvc 就不会把异常翻译成 Result.fail。因此断言用
 * assertThatThrownBy 读业务码（401/4290），而非 Result.getCode()。
 *
 * <p>Redis 端事实：入口计数键=RATE+"lot-entry:"+lotId，51 次探针后
 * 值必须是 "51"（拒绝也计数），TTL=10s 只首设、随时间递减——
 * ★TTL 断言口径（云延迟校正）：第 1 次探针后立即读钉≈10s 窗口，
 * 尾部只断言"为正且≤首读"（51 探针云上耗时≈4s，TTL 自然递减，
 * 尾部硬断≈10s 会把正常递减误判为缺陷）。
 *
 * <p>隔离纪律（登记清单机制 + 跨类键碰撞硬化）：lotId 用本类独占
 * 1_200_000_000 基址段 + AtomicLong 递增（不存在的拍品也无妨——
 * 401/4290 都在查拍品之前短路）。为什么必须真唯一：旧派生
 * 900000+nanoTime%1e6 模每 1ms 回绕，与 RateLimitAspectTest 共用同一
 * RATE+"lot-entry:"+lotId 计数键（10s TTL），撞号时本类 51 探针的
 * 计数会串进对方配额（或反之）造成误拒 4290（run3 flaky 实测）。
 * 段基址与其余测试类互异 = 同 JVM 全量跑键永不碰撞。入口计数键
 * 写入前 register 登记，@AfterAll 精确 UNLINK；PER_CLASS 生命周期
 * 让 @AfterAll 可用非静态方法访问实例字段。
 *
 * <p>【复杂】复杂点：①真实容器织入——容器里的 BidController 是 CGLIB
 * 子类代理（AopUtils.isAopProxy + 类名含 $$SpringCGLIB$$），@RateLimit
 * 被 AopAutoConfiguration 自动代理 creator 识别织入（与 RateLimitAspectTest
 * 手动织入互补）；②先闸门后身份探针设计——51 次无身份请求前 50 进
 * 方法体抛 401、第 51 被切面短路抛 4290，两种业务码先后顺序本身就是
 * "切面在方法前判定"的行为级证明；③云延迟 TTL 两阶段测量（flaky D
 * 修复，云 8.2.13 首跑 6119∉[8000,10000]）——51 探针×2RTT×≈40ms≈4s
 * elapsed，TTL 自然递减到≈6s，旧断言尾部硬断≈10s 隐含"探针瞬时完成"
 * 只在本地亚毫秒 RTT 下成立；修法第 1 次探针后立即读钉≈10s 窗口、
 * 尾部只断"为正且≤首读"；④跨类键碰撞硬化（run3 flaky 修复）——lotId
 * 用本类独占 1_200_000_000 基址段 + AtomicLong 递增（去模无回绕），旧派生
 * 900000+nanoTime%1e6 模每 1ms 回绕与 RateLimitAspectTest 共用同一计数键
 * 撞号串配额误拒 4290。读者需注意：直接调 bean 方法 BusinessException
 * 原样上抛（GlobalExceptionHandler 是 MVC 层 Advice 只在 servlet 分发链
 * 生效），断言用 assertThatThrownBy 读业务码而非 Result.getCode()。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：BidController @RateLimit 入口闸门在容器真实
 *       代理链上的织入（证明容器自动代理生效）+ 先闸门后身份的短路
 *       顺序 + 拒绝也计数 + TTL 只首设不续命。对应 Spring AOP 自动
 *       代理 creator 织入机制与 Redis INCR 计数 + EXPIRE 窗口限流特性。</li>
 *   <li><b>②怎么测</b>：真实 Redis（内嵌单例/external 云 db15）+ 容器
 *       注入 BidController（CGLIB 代理）；AopUtils.isAopProxy 判代理身份、
 *       类名含 $$SpringCGLIB$$；51 次无身份 MockHttpServletRequest 探针
 *       （不设 gavelUserId attribute）直接调 bean 方法（MVC 也是经代理
 *       调用路径等价，不依赖 MockMvc servlet 分发）；第 1 次探针后立即
 *       读 TTL 钉≈10s 窗口、尾部断为正且≤首读；读回计数值"51"（拒绝
 *       也计数）；lotId 本类独占 1.2e9 段 + AtomicLong 递增，入口计数键
 *       register 登记 TestKeyLedger 后 @AfterAll 精确 UNLINK，PER_CLASS。
 *       超时预算继承基类 30s。</li>
 *   <li><b>③为什么可以这样测</b>：401/4290 两种业务码的先后顺序是
 *       "切面在方法前判定"的行为级证明（配额内 proceed 放行进方法体
 *       抛 401，超配额短路抛 4290 连身份解析都没执行）；无身份探针在
 *       resolveUserId 就短路绝不触 BidService/DB/防重键，51 探针只留
 *       入口计数键一个 Redis 写，测试代价最小且断言目标纯粹；TTL 两
 *       阶段测量是云延迟校正（51 探针云上耗时≈4s TTL 自然递减，尾部
 *       硬断≈10s 会把正常递减误判为缺陷）——修测试测量时序不碰生产
 *       逻辑不碰绿，纯延迟 flaky（D 类）；id 段唯一化是跨类键碰撞硬化
 *       （去模无回绕 + 段基址互异，同 JVM 全量跑键永不碰撞），run3 flaky
 *       实测修复；直接调 bean 异常原样上抛（不经 MVC 处理器翻译），
 *       assertThatThrownBy 读业务码是合法断言姿势。</li>
 * </ul>
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BidControllerRateLimitIntegrationTest extends AbstractEmbeddedRedisTest {

    /** 容器注入的控制器：若切面织入成功，这里拿到的是 CGLIB 代理 */
    private final BidController bidController;

    /** 业务键登记清单：入口计数键登记后 @AfterAll 精确 UNLINK */
    private final TestKeyLedger ledger;

    /** 字符串模板：读回计数值/TTL（Redis 端事实断言） */
    private final StringRedisTemplate stringRedisTemplate;

    /** 本类专属 id 段基址：与 RateLimitAspectTest（1.1 段）等互不重叠，跨类键天然隔离 */
    private static final long LOT_ID_BASE = 1_200_000_000L;

    /** 段内递增序号：去模无回绕，同 JVM 全量跑与任何测试类不撞号 */
    private static final AtomicLong LOT_ID_SEQ = new AtomicLong();

    /** 【文章 27-16】构造器注入：显式 @Autowired（测试构造器默认不自动装配） */
    @Autowired
    BidControllerRateLimitIntegrationTest(BidController bidController,
                                          StringRedisTemplate stringRedisTemplate) {
        this.bidController = bidController;
        this.stringRedisTemplate = stringRedisTemplate;
        this.ledger = new TestKeyLedger(stringRedisTemplate);
    }

    /**
     * 【文章 27-16】容器真实织入+先闸门后身份+拒绝也计数，一条探针链全实证。
     *
     * <p>语法点：AopUtils.isAopProxy 判定代理身份；CGLIB 代理类名含
     * "$$SpringCGLIB$$"（Objenesis 子类代理，BidController 无接口）。
     * 无身份请求在方法体 resolveUserId 抛 401——切面 proceed 放行的请求
     * 才会走到这一步；第 51 次连方法体都进不去（4290 短路），
     * 两种业务码的先后顺序本身就是"切面在方法前判定"的行为级证明。
     */
    @Test
    void entryGateWovenInContainerAndShortCircuitsBeforeIdentity() {
        assertThat(AopUtils.isAopProxy(bidController))
                .as("容器里的 BidController 必须是 AOP 代理（@RateLimit 织入成功）").isTrue();
        assertThat(bidController.getClass().getName())
                .as("无接口类走 CGLIB 子类代理").contains("$$SpringCGLIB$$");

        // 唯一 lotId：本类独占段 + 递增（去模）——与 RateLimitAspectTest 共用
        // lot-entry 键段，撞号会跨类累加计数误拒 4290，唯一 id 即唯一键
        long lotId = LOT_ID_BASE + LOT_ID_SEQ.incrementAndGet();
        String key = RedisKeyConstants.RATE + "lot-entry:" + lotId;
        ledger.register(key);

        BidController.BidRequest body = new BidController.BidRequest();
        body.setAmount(new BigDecimal("2000.00"));
        // 无身份探针：不设置 gavelUserId attribute——方法体内 resolveUserId 必抛 401
        MockHttpServletRequest request = new MockHttpServletRequest();

        // 前 50 次：切面放行（配额内）→方法体抛 401（未登录），绝不触业务链路。
        // 直接调 bean：异常原样上抛（不经 MVC 处理器翻译），用 assertThatThrownBy 断言码值
        long firstTtlMillis = -1;
        for (int i = 0; i < 50; i++) {
            assertThatThrownBy(() -> bidController.bid(lotId, body, request))
                    .as("配额内第 %d 次必须进方法体（401 未登录，而非 4290）", i + 1)
                    .isInstanceOfSatisfying(BusinessException.class,
                            e -> assertThat(e.getCode()).isEqualTo(401));
            if (i == 0) {
                // ★云延迟校正（云 8.2.13 首跑 6119∉[8000,10000] 的根因）：
                // 51 探针×2RTT×≈40ms≈4s elapsed，TTL 自然递减到≈6s——
                // 旧断言在尾部读 TTL 硬断≈10s 隐含"探针瞬时完成"，只在
                // 本地亚毫秒 RTT 下成立。第 1 次探针后立即读，钉住
                // "windowSeconds=10 刚落盘"的事实（单次探针≈80ms，窗口安全）
                firstTtlMillis = stringRedisTemplate.getExpire(key, TimeUnit.MILLISECONDS);
                assertThat(firstTtlMillis).isNotNull()
                        .as("首设必须落盘为≈10s TTL（windowSeconds=10）")
                        .isBetween(8_000L, 10_000L);
            }
        }

        // 第 51 次：超配额，切面短路——连身份解析都没执行，直接 4290
        assertThatThrownBy(() -> bidController.bid(lotId, body, request))
                .as("第 51 次必须被入口闸门短路（4290 先于 401，证明判定在方法前）")
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getCode()).isEqualTo(4290));

        assertThat(stringRedisTemplate.opsForValue().get(key))
                .as("拒绝也计数：51 次请求后入口计数必须是 51").isEqualTo("51");
        Long ttlMillis = stringRedisTemplate.getExpire(key, TimeUnit.MILLISECONDS);
        assertThat(ttlMillis).isNotNull()
                .as("TTL 只随时间递减绝不重置（后续 50 次探针不续命，只首设实证）")
                .isPositive()
                .isLessThanOrEqualTo(firstTtlMillis);
    }

    /** 【文章 27-16】类级清场：对登记清单精确 UNLINK（业务键不带测试前缀） */
    @AfterAll
    void cleanupLedger() {
        ledger.unlinkRegistered();
    }
}