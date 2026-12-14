package com.example.gavel.auth;

import com.example.gavel.common.BusinessException;
import com.example.gavel.common.RedisKeyConstants;
import com.example.gavel.entity.GavelUser;
import com.example.gavel.repository.UserRepository;
import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.TestKeyCleanup;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 【文章 27-16】【复杂】SocialLoginService 镜像测试：模拟授权码流程全分支实证。
 *
 * <p>验证什么：①全流程（发码→回调→复用 TOKEN 发证）成功且与账号密码
 * 登录同构；②授权码一次性——重放被拒（ConcurrentHashMap.remove 原子消费）；
 * ③未知平台/未知码/空白码拒绝；④平台不匹配拒绝且码已消费（取码在
 * 匹配校验之前，失败不留活码）；⑤未绑定本地账号 404；⑥空白账号拒绝。
 *
 * <p>虚构纪律：平台名只用 yunjiang-pass/yunjiang-mail（SocialLoginService
 * 常量），未知平台分支用 "unknown-platform"——绝不出现真实第三方平台名，
 * 无任何真实凭证/域名（禁词隐私契约）。
 *
 * <p>清理纪律：回调发的令牌走冻结前缀 gavel:token:*，自追踪列表
 * @AfterAll 显式 DEL（TestKeyCleanup 只扫测试前缀）；授权码登记在
 * JVM 内存 Map，成功/失败路径都已 remove 消费或从未登记，无 Redis 残留。
 *
 * <p>语法机制：测试构造器显式 @Autowired（漏标报 No ParameterResolver）；
 * isInstanceOfSatisfying 断言业务码与文案；种子账号经仓储查询取
 * （不硬编码 id，防序列漂移——平台断言纪律）。
 *
 * <p>【复杂】复杂点：授权码一次性消费的时序安全性质——「取码在
 * 匹配校验之前」（ConcurrentHashMap.remove 原子取走），任何进入
 * 业务校验的码都已被消费，失败也不留可重放的活码。为什么这样测：
 * 串行两次回调即钉死消费语义，并发双回调只有一个成功由 remove
 * 原子性契约保证（无需真并发编排）。读者需注意：平台不匹配分支的
 * 关键断言是「第二次用正确平台也 400」——若实现先校验后取码，
 * 失败路径会留下活码被重放，该断言即防回归门。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：模拟授权码登录全分支——全流程与密码登录同构
 *       （复用同一 TOKEN 存储）、码一次性重放被拒、未知平台/未知码/
 *       空白码拒绝、平台不匹配且码已消费、未绑定 404、空白账号拒绝。</li>
 *   <li><b>②怎么测</b>：继承 AbstractEmbeddedRedisTest 获完整容器+真实
 *       内嵌 Redis+H2（timeout=30s 基类继承）；发码→回调→getUserByToken
 *       全链路串接；字符串模板读原始 JSON 断言 @class 且无摘要；
 *       拒绝分支 isInstanceOfSatisfying 精确到码值+文案；令牌自追踪
 *       ISSUED_TOKENS，@AfterAll 显式 DEL 冻结前缀键+CLEANUP 兜底。</li>
 *   <li><b>③为什么可以这样测</b>：模拟授权码流程测的是与真实 OAuth2
 *       同构的契约（code 只能换一次身份），平台名全虚构无真实凭证
 *       （禁词隐私契约）；业务前缀键 gavel:token:* 不带测试前缀，
 *       TestKeyCleanup 扫不到——自追踪显式删是唯一不污染共享实例的
 *       清场方式；码登记在 JVM 内存 Map，成功/失败路径都已 remove
 *       消费或从未登记，无 Redis 残留；种子账号经仓储查取不硬编码
 *       id，防序列漂移。</li>
 * </ul>
 */
class SocialLoginServiceTest extends AbstractEmbeddedRedisTest {

    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    /** 自追踪令牌：业务前缀键显式删（与 TokenAuthServiceTest 同一纪律） */
    private static final List<String> ISSUED_TOKENS = new ArrayList<>();

    /** @AfterAll 静态清理的模板桥接（构造器赋值，容器单例幂等） */
    private static StringRedisTemplate cleanupTemplate;

    private final SocialLoginService socialLoginService;
    private final TokenAuthService tokenAuthService;
    private final UserRepository userRepository;
    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 27-16】构造器注入：@Autowired 显式标注，@Qualifier 消歧字符串模板 */
    @Autowired
    SocialLoginServiceTest(SocialLoginService socialLoginService,
                           TokenAuthService tokenAuthService,
                           UserRepository userRepository,
                           @Qualifier("stringRedisTemplate") StringRedisTemplate stringRedisTemplate) {
        this.socialLoginService = socialLoginService;
        this.tokenAuthService = tokenAuthService;
        this.userRepository = userRepository;
        this.stringRedisTemplate = stringRedisTemplate;
        cleanupTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 27-16】全流程：发码→回调→LoginVO 与密码登录同构，令牌进同一 TOKEN 存储。
     *
     * <p>业务作用：第三方登录的核心承诺——前端拿 token 后走同一套
     * token 头契约，后续出价/结算无感知登录方式差异。断言：
     * VO 三字段齐备；getUserByToken 查回同一用户（复用单点发证，
     * 绝无第二套令牌体系）；Redis 原始 JSON 带 @class 指纹且无摘要。
     */
    @Test
    void fullFlowReusesSameTokenStore() {
        GavelUser seed = userRepository.findByUsername("bidder_a").orElseThrow();
        String code = socialLoginService.simulateAuthorize(
                SocialLoginService.PROVIDER_YUNJIANG_PASS, "bidder_a");
        assertThat(code).isNotBlank();

        LoginVO vo = socialLoginService.handleCallback(SocialLoginService.PROVIDER_YUNJIANG_PASS, code);
        ISSUED_TOKENS.add(vo.getToken());

        assertThat(vo.getToken()).isNotBlank();
        assertThat(vo.getUserId()).isEqualTo(seed.getId());
        assertThat(vo.getNickname()).isEqualTo("竞买人甲");

        // 与密码登录同一种令牌：同一服务查回、同一键前缀、同一脱敏纪律
        GavelUser back = tokenAuthService.getUserByToken(vo.getToken());
        assertThat(back.getId()).isEqualTo(seed.getId());
        assertThat(back.getPasswordHash()).isNull();
        String rawJson = stringRedisTemplate.opsForValue()
                .get(RedisKeyConstants.TOKEN + vo.getToken());
        assertThat(rawJson).contains("@class").doesNotContain("$2a$");
    }

    /**
     * 【文章 27-16】授权码一次性：同一码第二次回调被拒（防截获重放）。
     *
     * <p>业务作用：真实 OAuth2 的硬要求——code 只能换一次身份。
     * remove 原子取走保证并发双回调也只有一个成功（本测试串行实证
     * 语义，原子性由 ConcurrentHashMap.remove 的契约保证）。
     */
    @Test
    void codeReplayRejected() {
        String code = socialLoginService.simulateAuthorize(
                SocialLoginService.PROVIDER_YUNJIANG_PASS, "bidder_b");
        LoginVO first = socialLoginService.handleCallback(SocialLoginService.PROVIDER_YUNJIANG_PASS, code);
        ISSUED_TOKENS.add(first.getToken());
        assertThat(first.getToken()).isNotBlank();

        assertThatThrownBy(() -> socialLoginService.handleCallback(
                SocialLoginService.PROVIDER_YUNJIANG_PASS, code))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(400);
                    assertThat(e.getMessage()).isEqualTo("授权码无效或已使用");
                });
    }

    /**
     * 【文章 27-16】平台白名单：未知平台连码都不发，回调也拒绝。
     *
     * <p>业务作用：防伪造平台参数。两个入口（发码/回调）同一白名单
     * 校验，未知平台统一 400"不支持的第三方平台"。
     */
    @Test
    void unknownProviderRejectedAtBothEnds() {
        assertThatThrownBy(() -> socialLoginService.simulateAuthorize("unknown-platform", "bidder_a"))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(400);
                    assertThat(e.getMessage()).isEqualTo("不支持的第三方平台");
                });
        assertThatThrownBy(() -> socialLoginService.handleCallback("unknown-platform", "any-code"))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getCode()).isEqualTo(400));
    }

    /**
     * 【文章 27-16】未知码/空白码拒绝：伪造与缺失都是 400。
     *
     * <p>业务作用：随机 UUID 码在登记表里不存在，remove 返回 null
     * 走"授权码无效或已使用"；空白码先行拒绝（省一次 Map 操作）。
     */
    @Test
    void unknownAndBlankCodeRejected() {
        assertThatThrownBy(() -> socialLoginService.handleCallback(
                SocialLoginService.PROVIDER_YUNJIANG_PASS, UUID.randomUUID().toString()))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(400);
                    assertThat(e.getMessage()).isEqualTo("授权码无效或已使用");
                });
        assertThatThrownBy(() -> socialLoginService.handleCallback(
                SocialLoginService.PROVIDER_YUNJIANG_PASS, "  "))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getMessage()).isEqualTo("授权码缺失"));
    }

    /**
     * 【文章 27-16】平台不匹配：码被消费后拒绝，正确平台也无法再用。
     *
     * <p>业务作用：yunjiang-pass 发的码拿 yunjiang-mail 回调→400
     * "授权码与平台不匹配"；关键断言是第二次用正确平台回调也 400
     * "授权码无效或已使用"——实证"取码在匹配校验之前"的设计：
     * 任何进入业务校验的码都已被消费，失败也不留可重放的活码。
     */
    @Test
    void providerMismatchConsumesCode() {
        String code = socialLoginService.simulateAuthorize(
                SocialLoginService.PROVIDER_YUNJIANG_PASS, "bidder_c");

        assertThatThrownBy(() -> socialLoginService.handleCallback(
                SocialLoginService.PROVIDER_YUNJIANG_MAIL, code))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(400);
                    assertThat(e.getMessage()).isEqualTo("授权码与平台不匹配");
                });
        // 码已消费：正确平台再来也无效（失败不留活码）
        assertThatThrownBy(() -> socialLoginService.handleCallback(
                SocialLoginService.PROVIDER_YUNJIANG_PASS, code))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getMessage()).isEqualTo("授权码无效或已使用"));
    }

    /**
     * 【文章 27-16】未绑定本地账号：404 拒绝，语义位置与真实绑定表一致。
     *
     * <p>业务作用：真实流程查"openid→本地 userId"绑定表，本模拟
     * 以 username 查账号——查无即"未绑定"。404 与登录的 401 区分：
     * 这里不是凭证错误，是绑定关系不存在。
     */
    @Test
    void unboundAccountRejected() {
        String code = socialLoginService.simulateAuthorize(
                SocialLoginService.PROVIDER_YUNJIANG_PASS, "ghost_unbound");
        assertThatThrownBy(() -> socialLoginService.handleCallback(
                SocialLoginService.PROVIDER_YUNJIANG_PASS, code))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(404);
                    assertThat(e.getMessage()).isEqualTo("该第三方账号未绑定本地竞买人账号");
                });
    }

    /**
     * 【文章 27-16】空白账号拒绝发码：码必须指向明确的预绑定账号。
     */
    @Test
    void blankUsernameRejected() {
        assertThatThrownBy(() -> socialLoginService.simulateAuthorize(
                SocialLoginService.PROVIDER_YUNJIANG_PASS, "   "))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(400);
                    assertThat(e.getMessage()).isEqualTo("授权账号不能为空");
                });
    }

    /** 【文章 27-16】类级清场：显式删自追踪令牌键 + CLEANUP 兜底测试前缀 */
    @AfterAll
    static void cleanupKeys() {
        for (String token : ISSUED_TOKENS) {
            cleanupTemplate.delete(RedisKeyConstants.TOKEN + token);
        }
        ISSUED_TOKENS.clear();
        CLEANUP.cleanup();
    }
}