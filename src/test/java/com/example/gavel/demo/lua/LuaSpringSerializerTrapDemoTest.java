package com.example.gavel.demo.lua;

import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.TestKeyCleanup;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【文章 29-9】【文章 27-12】【复杂】LuaSpringSerializerTrapDemo 的实测：把序列化陷阱与外置脚本
 * 加载钉死成可回归的断言。
 *
 * <p>验证什么：字符串模板正确释放（返回 1、键删除）、错误令牌拒绝（返回 0、键保留）、
 * JSON 模板静默失败（逻辑值相同却返回 0、键仍是原始值）、两种序列化器字节差异、外置 .lua
 * 资源脚本回显参数。
 *
 * <p>为什么这样测：序列化陷阱的危险在于"无异常却失败"，必须同时断言返回值与键的最终状态，
 * 才能证明锁/令牌没被释放。字节差异断言把根因（多出一对引号）直接钉死。
 *
 * <p>接入方式：继承 AbstractEmbeddedRedisTest；构造器显式 @Autowired 注入被测 Demo 与字符串
 * 模板（后者用于读回键状态）。涉及键，统一测试前缀并 @AfterAll 清场。
 *
 * <p>【复杂】复杂点：①codec/序列化陷阱——JSON 模板把 ARGV 多序列化出
 * 一对引号（token → "token" 带引号字节），Lua 里字符串比较逻辑值相同
 * 却字节不同——静默失败（无异常却返回 0，锁/令牌没被释放）；
 * ②双重断言必要——返回值与键最终状态是两个独立事实，只断言返回值
 * 会漏掉"键仍是原始值"的脏状态；③字节差异断言把根因直接钉死
 * （token|"token" 多出的这对引号就是比较失败的根因）；④外置 .lua
 * 资源经 ClassPathResource 加载（生产脚本管理形态，与内联脚本对照）。
 * 读者需注意：序列化陷阱的危险在于"无异常却失败"——生产里锁释放
 * 静默失败会累积成死锁/重复支付；写入与执行必须同一序列化器
 * （COMPARE_AND_DEL 的 ARGV 字节必须与键值字节逐字相等）。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：Spring 序列化器与 Lua 脚本 ARGV 的字节契约陷阱，
 *       对应 COMPARE_AND_DEL 原子释放的生产纪律：字符串模板正确释放
 *       （返回 1、键删除）；错误令牌拒绝（返回 0、键保留）；JSON 模板
 *       静默失败（逻辑值相同却返回 0、键仍是原始值）；两种序列化器
 *       字节差异；外置 .lua 资源脚本回显参数。</li>
 *   <li><b>②怎么测</b>：真实 Redis + 容器 demo；返回值断言 + hasKey/get
 *       直查键最终状态双重断言；字节差异逐字断言 token|"token"；
 *       外置资源脚本回显断言；键全 TestKeyCleanup 前缀（runId），
 *       @AfterAll 定向清场；超时预算基类继承。</li>
 *   <li><b>③为什么可以这样测</b>：序列化字节差异是确定性事实（JSON
 *       序列化器给字符串加引号是协议行为），字节断言把根因钉死非推测；
 *       静默失败必须双重断言才能完整实证（无异常不等于成功）；正确/
 *       错误/陷阱三路径对照钉死"同一序列化器"纪律的必要性；外置资源
 *       加载证明脚本管理形态不影响执行语义。</li>
 * </ul>
 */
class LuaSpringSerializerTrapDemoTest extends AbstractEmbeddedRedisTest {

    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    private final LuaSpringSerializerTrapDemo demo;
    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 29-9】【文章 27-12】构造器注入被测 Demo 与字符串模板，@Autowired 必须显式标注。 */
    @Autowired
    LuaSpringSerializerTrapDemoTest(LuaSpringSerializerTrapDemo demo, StringRedisTemplate stringRedisTemplate) {
        this.demo = demo;
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 29-9】【文章 27-12】正确路径：字符串模板写+执行，值匹配返回 1，键被删除。
     */
    @Test
    void stringTemplateReleasesOnMatch() {
        String key = CLEANUP.keyPrefix() + "lock-match";
        assertThat(demo.releaseWithMatchingToken(key, "holder-uuid")).isEqualTo(1L);
        assertThat(stringRedisTemplate.hasKey(key)).isFalse();
    }

    /**
     * 【文章 29-9】【文章 27-12】错误令牌：字符串模板执行，期望值不符返回 0，键保留原值。
     */
    @Test
    void wrongTokenIsRejected() {
        String key = CLEANUP.keyPrefix() + "lock-wrong";
        assertThat(demo.releaseWithWrongToken(key, "holder-uuid", "intruder-uuid")).isZero();
        assertThat(stringRedisTemplate.opsForValue().get(key)).isEqualTo("holder-uuid");
    }

    /**
     * 【文章 29-9】【文章 27-12】序列化陷阱：字符串模板写入原始 token，JSON 模板执行比较并删除，
     * 逻辑值相同却返回 0，键仍是原始 token（锁没释放，且无异常）。
     */
    @Test
    void jsonTemplateSilentlyFailsToRelease() {
        String key = CLEANUP.keyPrefix() + "lock-trap";
        assertThat(demo.jsonTemplateSilentlyFailsRelease(key, "holder-uuid")).isZero();
        assertThat(stringRedisTemplate.hasKey(key)).isTrue();
        assertThat(stringRedisTemplate.opsForValue().get(key)).isEqualTo("holder-uuid");
    }

    /**
     * 【文章 29-9】【文章 27-12】字节差异：字符串序列化器输出 token，JSON 序列化器输出带引号的
     * "token"——多出的这对引号就是比较失败的根因。
     */
    @Test
    void argvBytesDifferByQuotes() {
        assertThat(demo.argvBytesDifference("token")).isEqualTo("token|\"token\"");
    }

    /**
     * 【文章 29-9】【文章 27-12】外置 .lua 资源：经 ClassPathResource 加载的脚本成功执行并回显参数。
     */
    @Test
    void luaResourceScriptEchoesArgument() {
        assertThat(demo.echoFromLuaResource("gavel-price")).isEqualTo("gavel-price");
    }

    /** 【文章 29-9】【文章 27-12】类级清场：只删本类 runId 前缀键，共享内嵌实例零污染。 */
    @AfterAll
    static void cleanupKeys() {
        CLEANUP.cleanup();
    }
}