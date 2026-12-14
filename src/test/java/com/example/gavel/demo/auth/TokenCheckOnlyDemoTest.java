package com.example.gavel.demo.auth;

import com.example.gavel.common.RedisKeyConstants;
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

/**
 * 【文章 27-16】【复杂】TokenCheckOnlyDemo 反例测试："只校验不消费"可重放缺陷实证。
 *
 * <p>验证什么（对照实验，唯一变量="校验时消不消费"——发证与生产
 * SettlementService 同构：UUID + ORDER_TOKEN 键 userId 命名空间 +
 * 值=token 本身 + TTL 30 分钟）：①checkOnly（GET 比对不删键）连续
 * 多次都 true——TTL 窗口内无限重放，防重形同虚设；②consumeAtomically
 * （共享 COMPARE_AND_DEL 脚本）首次 true 键即删、第二次 false——
 * 校验即消费堵死重放；③checkOnly 通过后正解消费，再 checkOnly 也
 * false（票根已撕，两种校验读到同一物理键）；④错令牌两法皆拒且
 * 原令牌不受影响（拒绝不烧别人的凭证）；⑤userId 命名空间隔离——
 * 他人拿令牌串拼不出存在的键，两法皆拒、原键完好。
 *
 * <p>清理纪律：演示键走冻结业务前缀 gavel:order:token:*（TestKeyCleanup
 * 只扫测试前缀）——自追踪键全名列表 + 静态模板桥接 @AfterAll 显式 DEL
 * （checkOnly 不删键，残留责任全在测试；consumeAtomically 已删的键
 * 再 DEL 幂等无害）；CLEANUP 兜底测试前缀。userId 用 999_999/888_888
 * 演示值（种子账号 id 1/2/3，避开业务命名空间防碰撞）。
 *
 * <p>语法机制：checkOnly 的 GET 不存在返回 null，token.equals(null)
 * 恒 false 无 NPE；consumeAtomically 返回 Long 判 null 防御后拆箱
 * 比较 ==1L。断言"键仍存活"用 hasKey（EXISTS，O(1) 存在性观察，
 * 不必 GET 全值）。测试构造器显式 @Autowired（平台纪律）。
 *
 * <p>【复杂】复杂点：①对照实验单一变量纪律——唯一变量是"校验时消不消费"，
 * 发证与生产 SettlementService 同构（UUID + ORDER_TOKEN 键 userId 命名空间 +
 * 值=token 本身 + TTL 30 分钟，键形逐字节一致），缺陷归因才成立；
 * ②Lua COMPARE_AND_DEL 原子消费——比较+删除不可分割（Redis 单线程执行
 * 脚本期间不插队），并发双提交只有一个返回 1；checkOnly GET 比对不删键
 * = TTL 窗口内无限重放；③业务前缀键清场——gavel:order:token:* 是冻结
 * 业务前缀，TestKeyCleanup 只扫测试前缀扫不到它，必须 ISSUED_KEYS 自追踪
 * 全名 + 静态模板桥接 @AfterAll 显式 DEL（checkOnly 不删键，残留责任全在
 * 测试；已删键再 DEL 幂等无害）。读者需注意：userId 用 999_999/888_888
 * 演示值避开种子账号 1/2/3，命名空间隔离意味着令牌串泄露不等于可冒用。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>："把一次性票根当密码校验"的可重放缺陷与正解对照，
 *       对应支付令牌的一次性消费语义与 Lua 原子性：checkOnly 三次连续 true +
 *       hasKey 仍 true（无限重放证据链）；consumeAtomically 首次 true 键即删、
 *       二次 false；两种校验读同一物理键；错令牌拒绝不误伤；命名空间隔离。</li>
 *   <li><b>②怎么测</b>：真实 Redis + 容器 demo；五测试对照链（缺陷/正解/
 *       交叉消费/错令牌/跨命名空间）；hasKey（EXISTS，O(1) 存在性观察）断言
 *       键存活/消失的 Redis 端事实；issueAndTrack 发证即登记键全名，
 *       @AfterAll 静态桥接显式 DEL + CLEANUP 兜底测试前缀。</li>
 *   <li><b>③为什么可以这样测</b>：单一变量对照是缺陷归因的合法性基础
 *       （键形/值形/TTL 逐字节一致，差别只在校验姿势）；Lua 原子性由
 *       Redis 单线程执行模型保证，无需真并发也能证明一次性语义（并发
 *       双提交的裁决在脚本内部完成）；token.equals(null) 恒 false 无 NPE
 *       是防御姿势；业务前缀键必须自追踪显式删是平台隔离纪律的硬要求。</li>
 * </ul>
 */
class TokenCheckOnlyDemoTest extends AbstractEmbeddedRedisTest {

    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    /** 演示 userId：避开种子账号 1/2/3 的业务命名空间（防碰撞） */
    private static final long DEMO_USER_ID = 999_999L;

    /** 另一命名空间 userId：隔离对照用 */
    private static final long OTHER_USER_ID = 888_888L;

    /** 自追踪令牌键全名：@AfterAll 显式 DEL（checkOnly 不删键，清理责任在测试） */
    private static final List<String> ISSUED_KEYS = new ArrayList<>();

    /** @AfterAll 静态清理的模板桥接（构造器赋值，容器单例幂等） */
    private static StringRedisTemplate cleanupTemplate;

    private final TokenCheckOnlyDemo demo;
    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 27-16】构造器注入：@Autowired 显式标注，@Qualifier 消歧字符串模板 */
    @Autowired
    TokenCheckOnlyDemoTest(TokenCheckOnlyDemo demo,
                           @Qualifier("stringRedisTemplate") StringRedisTemplate stringRedisTemplate) {
        this.demo = demo;
        this.stringRedisTemplate = stringRedisTemplate;
        cleanupTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 27-16】缺陷实证：checkOnly 连续三次都 true，键原样存活。
     *
     * <p>业务作用：把令牌当"密码"校验（存在且匹配即放行）忘了它是
     * "一次性票根"（检票即撕毁）——用户双击/网络重试/恶意重放全部
     * 通过，防重目标完全落空。三次连续 true + hasKey 仍 true 即
     * "TTL 窗口内可无限重放"的完整证据链。
     */
    @Test
    void checkOnlyAllowsUnlimitedReplay() {
        String token = issueAndTrack(DEMO_USER_ID);

        assertThat(demo.checkOnly(DEMO_USER_ID, token)).isTrue();
        assertThat(demo.checkOnly(DEMO_USER_ID, token)).isTrue();
        assertThat(demo.checkOnly(DEMO_USER_ID, token)).isTrue();
        // 缺陷本体：校验通过后键依然存活（第四次、第 N 次都会通过）
        assertThat(stringRedisTemplate.hasKey(key(DEMO_USER_ID, token))).isTrue();
    }

    /**
     * 【文章 27-16】正解对照：consumeAtomically 首次 true 键即删，重放 false。
     *
     * <p>业务作用：Lua 脚本比较+删除不可分割（Redis 单线程执行脚本
     * 期间不插队），同一令牌并发双提交只有一个返回 1。首次消费后
     * hasKey false（校验即消费的物理证据），第二次 false（重放堵死），
     * checkOnly 也 false（键已不存在，GET 返回 null）。
     */
    @Test
    void consumeAtomicallyBlocksReplay() {
        String token = issueAndTrack(DEMO_USER_ID);

        assertThat(demo.consumeAtomically(DEMO_USER_ID, token)).isTrue();
        assertThat(stringRedisTemplate.hasKey(key(DEMO_USER_ID, token))).isFalse();
        assertThat(demo.consumeAtomically(DEMO_USER_ID, token)).isFalse();
        assertThat(demo.checkOnly(DEMO_USER_ID, token)).isFalse();
    }

    /**
     * 【文章 27-16】两种校验读同一物理键：checkOnly 放行后正解消费即撕票。
     *
     * <p>业务作用：checkOnly 通过不消耗凭证（键还在），随后
     * consumeAtomically 消费成功，再 checkOnly 也 false——票根只有一张，
     * 谁撕掉都算数。实证反例与正解操作的是同一个键（键形逐字节一致，
     * 对照实验单一变量纪律），差别只在"校验时消不消费"。
     */
    @Test
    void checkOnlyThenConsumeThenCheckOnlyFails() {
        String token = issueAndTrack(DEMO_USER_ID);

        assertThat(demo.checkOnly(DEMO_USER_ID, token)).isTrue();
        assertThat(stringRedisTemplate.hasKey(key(DEMO_USER_ID, token))).isTrue();
        assertThat(demo.consumeAtomically(DEMO_USER_ID, token)).isTrue();
        assertThat(demo.checkOnly(DEMO_USER_ID, token)).isFalse();
    }

    /**
     * 【文章 27-16】错令牌两法皆拒，原令牌不受影响（拒绝不误伤）。
     *
     * <p>业务作用：随机 UUID 令牌键不存在——checkOnly GET null 比对
     * false，consumeAtomically 脚本返回 0 false；原令牌键完好、
     * checkOnly 仍 true。拒绝路径不烧别人的凭证（键名不同，
     * 脚本 DEL 只作用于传入的 KEYS）。
     */
    @Test
    void wrongTokenRejectedByBothAndOriginalSurvives() {
        String token = issueAndTrack(DEMO_USER_ID);
        String forged = UUID.randomUUID().toString();

        assertThat(demo.checkOnly(DEMO_USER_ID, forged)).isFalse();
        assertThat(demo.consumeAtomically(DEMO_USER_ID, forged)).isFalse();
        assertThat(stringRedisTemplate.hasKey(key(DEMO_USER_ID, token))).isTrue();
        assertThat(demo.checkOnly(DEMO_USER_ID, token)).isTrue();
    }

    /**
     * 【文章 27-16】userId 命名空间隔离：他人拿令牌串两法皆拒，原键完好。
     *
     * <p>业务作用：键=前缀+操作者userId+":"+token——OTHER_USER_ID
     * 拿 DEMO_USER_ID 的令牌串校验/消费，拼出的是自己命名空间的键
     * （不存在），两法皆 false；原命名空间键完好、本人校验仍 true。
     * 令牌串泄露不等于可冒用（与 SettlementServiceTest 的隔离测试
     * 同一结构防线，这里在反例对照语境下再实证）。
     */
    @Test
    void namespaceIsolatesUsers() {
        String token = issueAndTrack(DEMO_USER_ID);

        assertThat(demo.checkOnly(OTHER_USER_ID, token)).isFalse();
        assertThat(demo.consumeAtomically(OTHER_USER_ID, token)).isFalse();
        assertThat(stringRedisTemplate.hasKey(key(DEMO_USER_ID, token))).isTrue();
        assertThat(demo.checkOnly(DEMO_USER_ID, token)).isTrue();
    }

    // ==================== 辅助与清理 ====================

    /** 【文章 27-16】令牌键全名：冻结前缀 + userId 命名空间 + ":" + token */
    private static String key(long userId, String token) {
        return RedisKeyConstants.ORDER_TOKEN + userId + ":" + token;
    }

    /**
     * 【文章 27-16】发证 + 键全名登记：demo.issueOrderToken 与生产同构
     * （UUID/键形/值形/TTL 30 分钟），键入静态追踪列表供 @AfterAll 显式删
     * （实例方法用注入的 demo，静态列表跨实例累积——@AfterAll 统一清）。
     */
    private String issueAndTrack(long userId) {
        String token = demo.issueOrderToken(userId);
        ISSUED_KEYS.add(key(userId, token));
        return token;
    }

    /** 【文章 27-16】类级清场：显式删自追踪令牌键 + CLEANUP 兜底测试前缀 */
    @AfterAll
    static void cleanupKeys() {
        if (cleanupTemplate != null) {
            cleanupTemplate.delete(ISSUED_KEYS);
        }
        ISSUED_KEYS.clear();
        CLEANUP.cleanup();
    }
}