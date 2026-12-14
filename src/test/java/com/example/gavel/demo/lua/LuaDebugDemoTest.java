package com.example.gavel.demo.lua;

import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.TestKeyCleanup;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【文章 29-11】【文章 27-12】LuaDebugDemo 的实测：把三种服务端调试手法的可观测结果钉死成断言。
 *
 * <p>验证什么：四级别日志脚本返回标记串（日志写服务端、不改返回值）、键状态诊断串（类型|存在|长度）、
 * 缺失键诊断为 none|0|0、pcall 捕获非整数 INCR 错误后返回 caught|错误文案（脚本不中断）。
 *
 * <p>为什么这样测：调试手段的价值在于"把黑盒里的信息捞出来"，返回值就是唯一可断言的出口。
 * redis.log 落服务端日志无法在客户端直接断言，故用返回标记证明日志语句都执行了；诊断串与错误文案
 * 则直接比对，证明 type/exists/strlen 探测与 pcall 容错留痕都按预期工作。
 *
 * <p>接入方式：继承 AbstractEmbeddedRedisTest；构造器显式 @Autowired 注入被测 Demo 与字符串模板
 * （后者用于预置键状态）。涉及键，统一测试前缀并 @AfterAll 清场。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：三种服务端调试手法的可观测结果，对应"把黑盒里的
 *       信息捞出来"的排错能力：四级别日志（DEBUG/VERBOSE/NOTICE/WARNING）
 *       返回标记串 logged-4；键状态诊断串 string|1|5（类型|存在|长度）；
 *       缺失键诊断 none|0|0；pcall 容错留痕 caught|错误文案（脚本不中断）。</li>
 *   <li><b>②怎么测</b>：真实 Redis + 预置键状态（hello/非整数值）；
 *       redis.log 落服务端日志无法客户端直接断言，用返回标记证明四条
 *       日志语句都执行了；TYPE 状态回复在 Lua 里取 .ok 得类型名；
 *       pcall 错误文案逐字断言（ERR value is not an integer or out of
 *       range）；键全 TestKeyCleanup 前缀 @AfterAll 定向清场。</li>
 *   <li><b>③为什么可以这样测</b>：返回值是调试黑盒唯一可断言的出口
 *       （间接证明是合法观察姿势：日志语句执行与否由标记串见证，
 *       是否落盘由服务端 loglevel 过滤不影响返回值）；诊断串与错误
 *       文案是确定性命令契约可精确比对；缺失键给确定诊断而非报错
 *       证明探测命令的容错语义；pcall 捕获错误表而非中断是"容错+留痕"
 *       排错模式的基础。</li>
 * </ul>
 */
class LuaDebugDemoTest extends AbstractEmbeddedRedisTest {

    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    private final LuaDebugDemo demo;
    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 29-11】【文章 27-12】构造器注入被测 Demo 与字符串模板，@Autowired 必须显式标注。 */
    @Autowired
    LuaDebugDemoTest(LuaDebugDemo demo, StringRedisTemplate stringRedisTemplate) {
        this.demo = demo;
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 29-11】【文章 27-12】四级别日志：redis.log 写服务端日志不影响返回值，脚本仍返回标记串，
     * 证明 DEBUG/VERBOSE/NOTICE/WARNING 四条日志语句都执行了（是否落盘由服务端 loglevel 过滤）。
     */
    @Test
    void logAtFourLevelsReturnsMarker() {
        assertThat(demo.logAtFourLevels()).isEqualTo("logged-4");
    }

    /**
     * 【文章 29-11】【文章 27-12】键状态诊断：预置字符串值 hello，脚本内 TYPE/EXISTS/STRLEN 探测，
     * 返回 string|1|5（类型 string、存在 1、长度 5）。TYPE 状态回复在 Lua 里取 .ok 得类型名。
     */
    @Test
    void diagnoseKeyStateReportsTypeExistsLength() {
        String key = CLEANUP.keyPrefix() + "debug-diag";
        stringRedisTemplate.opsForValue().set(key, "hello");
        assertThat(demo.diagnoseKeyState(key)).isEqualTo("string|1|5");
    }

    /**
     * 【文章 29-11】【文章 27-12】缺失键诊断：键不存在时 TYPE 为 none、EXISTS 为 0、STRLEN 为 0，
     * 返回 none|0|0。证明脚本能在键缺失时给出确定诊断而非报错。
     */
    @Test
    void diagnoseMissingKeyReportsNoneZeroZero() {
        String key = CLEANUP.keyPrefix() + "debug-missing";
        assertThat(demo.diagnoseKeyState(key)).isEqualTo("none|0|0");
    }

    /**
     * 【文章 29-11】【文章 27-12】pcall 容错留痕：预置非整数值，INCR 必失败，redis.pcall 捕获错误表
     * 而非中断脚本，返回 caught|错误文案。证明"容错 + 留痕"排错模式：错误被记录且客户端可见。
     */
    @Test
    void logCaughtErrorCapturesNonIntegerIncr() {
        String key = CLEANUP.keyPrefix() + "debug-bad";
        stringRedisTemplate.opsForValue().set(key, "not-a-number");
        assertThat(demo.logCaughtError(key))
                .isEqualTo("caught|ERR value is not an integer or out of range");
    }

    /** 【文章 29-11】【文章 27-12】类级清场：只删本类 runId 前缀键，共享内嵌实例零污染。 */
    @AfterAll
    static void cleanupKeys() {
        CLEANUP.cleanup();
    }
}