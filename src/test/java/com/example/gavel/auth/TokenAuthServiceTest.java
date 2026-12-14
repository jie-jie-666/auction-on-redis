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
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 【文章 27-16】【复杂】TokenAuthService 镜像测试：登录发证/退出销证/凭证查人闭环实证。
 *
 * <p>验证什么：①登录成功回非空 token，Redis 值是脱敏 JSON（@class 指纹、
 * 无 BCrypt 摘要），TTL≈2 小时；②错密码与未知用户同码同文案（防账号枚举）；
 * ③getUserByToken 对空白/不存在令牌统一 401；④logout DEL 闭环且幂等；
 * ⑤extractToken 归一化（Bearer 前缀/空白/大小写）；⑥双模板共存——
 * JSON 模板写入的用户，字符串模板能读原始 JSON 也能 DEL 同一个键。
 *
 * <p>清理纪律（业务前缀键的特殊处理）：令牌键走冻结前缀 gavel:token:*，
 * TestKeyCleanup 只扫 gavel:test:{runId}:* 扫不到它们——本类自追踪
 * 发出的每个令牌（ISSUED_TOKENS 静态列表），@AfterAll 逐个显式 DEL，
 * 再调 CLEANUP.cleanup() 兜底测试前缀键。共享内嵌实例零残留。
 *
 * <p>语法机制：extends AbstractEmbeddedRedisTest 继承 @SpringBootTest +
 * 内嵌 Redis 接入器；测试构造器必须显式 @Autowired（Spring 测试构造器
 * 默认不自动装配，漏标报 No ParameterResolver——骨架期实测踩坑）。
 * 静态模板引用在构造器里赋值：@AfterAll 是静态方法拿不到实例字段，
 * 而清理必须用容器装配的模板（坐标来自内嵌接入器），静态桥接是
 * 既有测试同款纪律的延伸。断言用 AssertJ 流式 API。
 *
 * <p>【复杂】复杂点：①TTL 测量学容忍窗口——断言 (7100, 7200] 而非
 * 精确 7200：SET 带 TTL 写入后到 getExpire 观察之间必有执行耗时，
 * 窗口上界闭合（不得超契约）下界留 100s 耗时预算，是合法宽容非
 * 掩盖（TTL 错配成分钟/小时级必红）；②双模板 codec 交叉验证——
 * JSON 模板写入的键字符串模板能读能 DEL，前提是两模板 key 序列化器
 * 同为 StringRedisSerializer；③业务前缀键自追踪清场。读者需注意：
 * 静态模板桥接是 @AfterAll 静态方法拿不到实例字段的必然形态，
 * 构造器每次赋值同一容器单例幂等无害。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：令牌认证闭环——登录发证（脱敏 JSON/@class/
 *       TTL≈2h）、防账号枚举（错密码与未知用户同码同文案）、凭证
 *       查人拒绝分支统一 401、logout DEL 闭环且幂等、extractToken
 *       归一化（Bearer/空白/大小写）、双模板共存契约。</li>
 *   <li><b>②怎么测</b>：继承基类获完整容器+真实内嵌 Redis+H2
 *       （timeout=30s 基类继承）；字符串模板观察 JSON 模板写入的
 *       原始文本与 TTL 秒数窗口；拒绝分支 isInstanceOfSatisfying
 *       精确码值+文案；logout 后 hasKey=false + getUserByToken 必 401；
 *       令牌自追踪 ISSUED_TOKENS，@AfterAll 逐个显式 DEL+CLEANUP 兜底。</li>
 *   <li><b>③为什么可以这样测</b>：防枚举断言的是「响应不可区分」
 *       安全性质——两分支同码同文案是精确契约（分别提示会泄漏
 *       注册信息）；TTL 窗口断言合法：上界钉死契约值、下界容忍执行
 *       耗时，错配数量级必红；DEL 不存在键返回 0 不报错是 Redis 契约，
 *       幂等退出「确保不存在」语义无需特判；令牌键走冻结业务前缀，
 *       自追踪显式删是共享实例零残留的唯一途径。</li>
 * </ul>
 */
class TokenAuthServiceTest extends AbstractEmbeddedRedisTest {

    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    /** 自追踪令牌列表：业务前缀键无法走 TestKeyCleanup，必须显式删（类头清理纪律） */
    private static final List<String> ISSUED_TOKENS = new ArrayList<>();

    /** @AfterAll 静态清理用的模板桥接：构造器每次赋值（同一容器单例，幂等） */
    private static StringRedisTemplate cleanupTemplate;

    private final TokenAuthService tokenAuthService;
    private final UserRepository userRepository;
    private final StringRedisTemplate stringRedisTemplate;

    /**
     * 【文章 27-16】构造器注入：@Autowired 显式标注 + @Qualifier 消歧双模板。
     * 被测服务 + 账号仓储（取种子用户基准）+ 字符串模板（原始 JSON/TTL 观察）。
     */
    @Autowired
    TokenAuthServiceTest(TokenAuthService tokenAuthService,
                         UserRepository userRepository,
                         @Qualifier("stringRedisTemplate") StringRedisTemplate stringRedisTemplate) {
        this.tokenAuthService = tokenAuthService;
        this.userRepository = userRepository;
        this.stringRedisTemplate = stringRedisTemplate;
        cleanupTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 27-16】登录成功全链路：token 非空、值脱敏、TTL 对齐、查回还原。
     *
     * <p>业务作用：冻结契约 POST /api/auth/login 的服务层根基——
     * M5 冒烟取 data.token 的前提是这里发证的每个环节都正确。
     * 断言逐层：VO 三字段 → Redis 原始 JSON（字符串模板观察 JSON 模板
     * 的写入，双模板 key 序列化器同为 StringRedisSerializer 的实证）→
     * TTL 秒数窗口 → getUserByToken 还原对象且摘要恒 null。
     */
    @Test
    void loginIssuesSanitizedTokenWithTtl() {
        GavelUser seed = userRepository.findByUsername("bidder_a").orElseThrow();
        LoginVO vo = tokenAuthService.login("bidder_a", "123456");
        ISSUED_TOKENS.add(vo.getToken());

        assertThat(vo.getToken()).isNotBlank();
        assertThat(vo.getUserId()).isEqualTo(seed.getId());
        assertThat(vo.getNickname()).isEqualTo("竞买人甲");

        // 字符串模板读 JSON 模板写入的原始文本：@class 指纹 + 无摘要
        String key = RedisKeyConstants.TOKEN + vo.getToken();
        String rawJson = stringRedisTemplate.opsForValue().get(key);
        assertThat(rawJson)
                .contains("@class")
                .contains("com.example.gavel.entity.GavelUser")
                .contains("bidder_a")
                .doesNotContain("$2a$");

        // TTL≈2 小时：留出执行耗时窗口（7100, 7200]，精确值断言必脆
        Long ttlSeconds = stringRedisTemplate.getExpire(key, TimeUnit.SECONDS);
        assertThat(ttlSeconds).isNotNull().isGreaterThan(7100L).isLessThanOrEqualTo(7200L);

        // 凭证查人：还原 GavelUser，脱敏副本摘要恒 null
        GavelUser back = tokenAuthService.getUserByToken(vo.getToken());
        assertThat(back.getId()).isEqualTo(seed.getId());
        assertThat(back.getUsername()).isEqualTo("bidder_a");
        assertThat(back.getPasswordHash()).isNull();
    }

    /**
     * 【文章 27-16】防账号枚举：错密码与未知用户必须同码同文案。
     *
     * <p>业务作用：若分别提示"密码错误"/"账号不存在"，攻击者可批量
     * 探测哪些用户名已注册。两个分支都回 401"用户名或密码错误"，
     * 响应不可区分。isInstanceOfSatisfying 在断言类型的同时检查内部字段。
     */
    @Test
    void wrongPasswordAndUnknownUserIndistinguishable() {
        assertThatThrownBy(() -> tokenAuthService.login("bidder_a", "wrong-password"))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(401);
                    assertThat(e.getMessage()).isEqualTo("用户名或密码错误");
                });
        assertThatThrownBy(() -> tokenAuthService.login("ghost_unknown_user", "123456"))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(401);
                    assertThat(e.getMessage()).isEqualTo("用户名或密码错误");
                });
    }

    /**
     * 【文章 27-16】凭证查人的拒绝分支：空白令牌与不存在令牌统一 401。
     *
     * <p>业务作用：拦截器每请求调它，"缺失/过期/伪造"三种情况都必须是
     * 可预期的业务异常（而非 NPE/ClassCastException）。空白先行拒绝
     * 省一次 Redis 往返；随机 UUID 查空走"登录已过期"文案。
     */
    @Test
    void getUserByTokenRejectsBlankAndUnknown() {
        assertThatThrownBy(() -> tokenAuthService.getUserByToken(null))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getMessage()).isEqualTo("未登录或令牌缺失"));
        assertThatThrownBy(() -> tokenAuthService.getUserByToken("   "))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getCode()).isEqualTo(401));
        assertThatThrownBy(() -> tokenAuthService.getUserByToken(UUID.randomUUID().toString()))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(401);
                    assertThat(e.getMessage()).isEqualTo("登录已过期，请重新登录");
                });
    }

    /**
     * 【文章 27-16】退出闭环：DEL 立即撤销 + 幂等 + 跨模板删键实证。
     *
     * <p>业务作用：logout 用字符串模板 DEL JSON 模板写入的键——
     * 两模板 key 序列化器一致所以删得到（双模板共存契约的核心实证）。
     * 退出后 getUserByToken 必 401；重复退出/空白令牌安静成功
     * （DEL 不存在键返回 0 不报错，"确保不存在"语义）。
     */
    @Test
    void logoutClosesLoopAndIsIdempotent() {
        LoginVO vo = tokenAuthService.login("bidder_b", "123456");
        ISSUED_TOKENS.add(vo.getToken());
        String key = RedisKeyConstants.TOKEN + vo.getToken();
        assertThat(stringRedisTemplate.hasKey(key)).isTrue();

        tokenAuthService.logout(vo.getToken());
        assertThat(stringRedisTemplate.hasKey(key)).isFalse();
        assertThatThrownBy(() -> tokenAuthService.getUserByToken(vo.getToken()))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getCode()).isEqualTo(401));

        // 幂等：重复退出/已过期/空白令牌都不报错
        tokenAuthService.logout(vo.getToken());
        tokenAuthService.logout(null);
        tokenAuthService.logout("  ");
    }

    /**
     * 【文章 27-16】extractToken 归一化：裸串/Bearer 前缀/空白/大小写。
     *
     * <p>业务作用：拦截器与 Controller 共用的单一提取逻辑——
     * 部分 HTTP 客户端习惯加 Bearer 前缀（RFC 6750 写法），
     * 统一剥壳后业务代码只认裸令牌。纯静态方法无需 Redis，
     * 但放在集成测试里与真实调用链同容器验证（平台测试统一形态）。
     */
    @Test
    void extractTokenNormalizesHeaderForms() {
        assertThat(TokenAuthService.extractToken(null)).isNull();
        assertThat(TokenAuthService.extractToken("")).isNull();
        assertThat(TokenAuthService.extractToken("   ")).isNull();
        assertThat(TokenAuthService.extractToken("abc")).isEqualTo("abc");
        assertThat(TokenAuthService.extractToken("  abc  ")).isEqualTo("abc");
        assertThat(TokenAuthService.extractToken("Bearer abc")).isEqualTo("abc");
        assertThat(TokenAuthService.extractToken("bearer abc")).isEqualTo("abc");
        assertThat(TokenAuthService.extractToken("BEARER   abc  ")).isEqualTo("abc");
        assertThat(TokenAuthService.extractToken("Bearer ")).isNull();
    }

    /**
     * 【文章 27-16】类级清场：先显式删自追踪的业务前缀令牌键，
     * 再 CLEANUP 兜底测试前缀键——共享内嵌实例零残留（类头清理纪律）。
     */
    @AfterAll
    static void cleanupKeys() {
        for (String token : ISSUED_TOKENS) {
            cleanupTemplate.delete(RedisKeyConstants.TOKEN + token);
        }
        ISSUED_TOKENS.clear();
        CLEANUP.cleanup();
    }
}