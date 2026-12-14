package com.example.gavel.demo.auth;

import com.example.gavel.auth.TokenAuthService;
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
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 【文章 27-16】【复杂】TokenNoLogoutDemo 反例测试："只发不销"缺陷与正解对照实证。
 *
 * <p>验证什么（对照实验，唯一变量="退出删不删键"——发证两边都复用
 * TokenAuthService.issueToken，键形/值形/TTL 逐字节一致）：
 * ①反例退出 logoutWithoutDelete（空操作）后，令牌键仍存活、
 * getUserByToken 仍能还原身份——被窃令牌在 TTL 窗口内可继续冒用
 * 出价/支付，用户以为已退出实际凭证还活着；②正解 logout（DEL）后
 * 键立即消失、getUserByToken 抛 401"登录已过期"——撤销毫秒级生效；
 * ③TTL 是过期兜底不是撤销机制——反例退出后 TTL 仍近满值（量化
 * "最长 2 小时"冒用窗口），正解退出后键不存在（TTL=-2）。
 *
 * <p>清理纪律：演示令牌走冻结业务前缀 gavel:token:*（TestKeyCleanup
 * 只扫测试前缀）——自追踪令牌列表 + 静态模板桥接，@AfterAll 显式 DEL
 * （反例退出不删键，清理责任全在测试）；CLEANUP 兜底测试前缀。
 *
 * <p>语法机制：getExpire(key, TimeUnit.SECONDS) 对不存在的键返回 -2
 * （Redis TTL 命令契约：-2 键不存在、-1 键存在但无过期）——正解退出后
 * 断言 -2 即"键已删"的另一种观察面。种子账号经仓储查询取（不硬编码
 * id，防序列漂移）。测试构造器显式 @Autowired（平台纪律）。
 *
 * <p>【复杂】复杂点：①对照实验单一变量——唯一变量是"退出删不删键"，
 * 发证两边都复用 TokenAuthService.issueToken（键形/值形/TTL 逐字节一致）；
 * ②缺陷量化测量——反例退出后 TTL∈(7100,7200] 量化"最长 2 小时"冒用窗口，
 * 把 TTL 调短只是缩短窗口不是合格修复，撤销语义必须显式 DEL；
 * ③Redis TTL 命令契约——-2 键不存在、-1 无过期，正解退出后 getExpire=-2
 * 是"键已删"的另一观察面；④业务前缀键清场——gavel:token:* 冻结前缀
 * TestKeyCleanup 扫不到，ISSUED_TOKENS 自追踪 + 静态模板桥接 @AfterAll
 * 显式 DEL（反例退出不删键，清理责任全在测试）。读者需注意：种子账号经
 * findByUsername 取（bidder_a/b/c，不硬编码 id 防序列漂移）；本类实证的是
 * "前端只清本地存储、服务端不 DEL"事故的完整形态（公共电脑残留/XSS
 * 窃取令牌在窗口内继续有效）。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>："只发不销"退出缺陷与正解对照，对应令牌撤销语义：
 *       logoutWithoutDelete 空操作后仍能还原身份（冒用成功）；正解 logout
 *       （DEL）后 getUserByToken 抛 401"登录已过期，请重新登录"（撤销
 *       毫秒级生效）；TTL 是过期兜底不是撤销机制。</li>
 *   <li><b>②怎么测</b>：真实 Redis + 真实 TokenAuthService/UserRepository；
 *       stillValid/getUserByToken 断言身份可否还原 + 异常类型/code/消息
 *       逐字断言；TTL 区间 (7100,7200] 量化冒用窗口 + getExpire=-2 观察面；
 *       自追踪令牌列表 @AfterAll 显式 DEL + CLEANUP 兜底。</li>
 *   <li><b>③为什么可以这样测</b>：TTL 区间是测量学容忍——吸收发证到断言
 *       的耗时，量化的是缺陷代价（近满 2 小时窗口）而非精确计时；
 *       -2/-1 是 Redis TTL 命令的确定性契约可精确断言；单一变量对照
 *       （同一发证来源）保证缺陷归因清晰；撤销与过期的本质区别由
 *       "退出后身份能否还原"的业务事实直接证明。</li>
 * </ul>
 */
class TokenNoLogoutDemoTest extends AbstractEmbeddedRedisTest {

    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    /** 自追踪令牌：业务前缀键显式删（反例退出不删键，清理责任全在测试） */
    private static final List<String> ISSUED_TOKENS = new ArrayList<>();

    /** @AfterAll 静态清理的模板桥接（构造器赋值，容器单例幂等） */
    private static StringRedisTemplate cleanupTemplate;

    private final TokenNoLogoutDemo demo;
    private final TokenAuthService tokenAuthService;
    private final UserRepository userRepository;
    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 27-16】构造器注入：@Autowired 显式标注，@Qualifier 消歧字符串模板 */
    @Autowired
    TokenNoLogoutDemoTest(TokenNoLogoutDemo demo,
                          TokenAuthService tokenAuthService,
                          UserRepository userRepository,
                          @Qualifier("stringRedisTemplate") StringRedisTemplate stringRedisTemplate) {
        this.demo = demo;
        this.tokenAuthService = tokenAuthService;
        this.userRepository = userRepository;
        this.stringRedisTemplate = stringRedisTemplate;
        cleanupTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 27-16】缺陷实证：反例退出后令牌仍能还原身份（冒用成功）。
     *
     * <p>业务作用：logoutWithoutDelete 是空操作——退出后 stillValid
     * 仍 true，getUserByToken 仍返回同一用户（拦截器/服务层都会放行）。
     * 这就是"前端只清本地存储、服务端不 DEL"事故的完整形态：
     * 公共电脑残留/XSS 窃取的令牌在窗口内继续有效。
     */
    @Test
    void logoutWithoutDeleteLeavesTokenUsable() {
        GavelUser seed = userRepository.findByUsername("bidder_a").orElseThrow();
        String token = demo.issueToken(seed);
        ISSUED_TOKENS.add(token);
        assertThat(demo.stillValid(token)).isTrue();

        demo.logoutWithoutDelete(token);

        // 缺陷本体：退出后键仍存活、身份仍可还原（冒用窗口敞开）
        assertThat(demo.stillValid(token)).isTrue();
        GavelUser back = tokenAuthService.getUserByToken(token);
        assertThat(back.getId()).isEqualTo(seed.getId());
        assertThat(back.getUsername()).isEqualTo("bidder_a");
    }

    /**
     * 【文章 27-16】正解对照：同一发证来源，logout（DEL）撤销立即生效。
     *
     * <p>业务作用：唯一变量是"退出删不删键"——正解退出后 stillValid
     * false、键不存在、getUserByToken 抛 401"登录已过期，请重新登录"
     * （拦截器会据此把后续请求全部拦下）。撤销不是等 TTL，是毫秒级。
     */
    @Test
    void properLogoutRevokesImmediately() {
        GavelUser seed = userRepository.findByUsername("bidder_b").orElseThrow();
        String token = demo.issueToken(seed);
        ISSUED_TOKENS.add(token);
        assertThat(demo.stillValid(token)).isTrue();

        tokenAuthService.logout(token);

        assertThat(demo.stillValid(token)).isFalse();
        assertThat(stringRedisTemplate.hasKey(RedisKeyConstants.TOKEN + token)).isFalse();
        assertThatThrownBy(() -> tokenAuthService.getUserByToken(token))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(401);
                    assertThat(e.getMessage()).isEqualTo("登录已过期，请重新登录");
                });
    }

    /**
     * 【文章 27-16】TTL 是过期兜底不是撤销：反例退出后窗口仍近满 2 小时。
     *
     * <p>业务作用：量化缺陷代价——反例退出后 TTL∈(7100,7200]，
     * 被窃令牌最长还能冒用近 2 小时；把 TTL 调短只是缩短窗口，
     * 不是合格修复（撤销语义必须显式 DEL）。正解退出后键不存在，
     * getExpire 返回 -2（Redis TTL 契约：-2 键不存在、-1 无过期）。
     */
    @Test
    void ttlIsExpiryFallbackNotRevocation() {
        GavelUser seed = userRepository.findByUsername("bidder_c").orElseThrow();
        String badToken = demo.issueToken(seed);
        String goodToken = demo.issueToken(seed);
        ISSUED_TOKENS.add(badToken);
        ISSUED_TOKENS.add(goodToken);

        demo.logoutWithoutDelete(badToken);
        Long badTtl = stringRedisTemplate.getExpire(RedisKeyConstants.TOKEN + badToken, TimeUnit.SECONDS);
        assertThat(badTtl).isNotNull().isGreaterThan(7100L).isLessThanOrEqualTo(7200L);

        tokenAuthService.logout(goodToken);
        Long goodTtl = stringRedisTemplate.getExpire(RedisKeyConstants.TOKEN + goodToken, TimeUnit.SECONDS);
        assertThat(goodTtl).isEqualTo(-2L);
    }

    /** 【文章 27-16】类级清场：显式删自追踪令牌键 + CLEANUP 兜底测试前缀 */
    @AfterAll
    static void cleanupKeys() {
        if (cleanupTemplate != null) {
            for (String token : ISSUED_TOKENS) {
                cleanupTemplate.delete(RedisKeyConstants.TOKEN + token);
            }
        }
        ISSUED_TOKENS.clear();
        CLEANUP.cleanup();
    }
}