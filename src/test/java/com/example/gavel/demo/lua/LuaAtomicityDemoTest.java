package com.example.gavel.demo.lua;

import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.TestKeyCleanup;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 【文章 29-5】【文章 27-12】【复杂】LuaAtomicityDemo 的逐项实测：把"原子执行不等于回滚"
 * 的四种情形钉死成可回归的断言。
 *
 * <p>验证什么：Lua 运行时错误后报错前的写仍保留、Lua 编译错误整段不执行故键不存在、
 * MULTI 执行期错误使 exec 抛异常但同笔 SET 已生效、MULTI 队列期未知命令触发 EXECABORT
 * 整笔丢弃故键不存在。
 *
 * <p>为什么这样测：原子性边界是脚本事故的高发误解区，必须用键的最终状态与异常文案
 * 双重断言，才能证明"部分生效不回滚"与"全不执行"两类语义的差别。涉及键，统一用测试
 * 前缀并 @AfterAll 清场。
 *
 * <p>接入方式：继承 AbstractEmbeddedRedisTest；构造器显式 @Autowired 注入被测 Demo
 * 与字符串模板（后者用于验证键的副作用与存在性）。
 *
 * <p>【复杂】复杂点：①四种失败形态四象限边界——Lua 运行时错误（报错前
 * 的写保留）/Lua 编译错误（整段不执行）/MULTI 执行期错误（exec 抛异常但
 * 同笔 SET 已生效）/MULTI 队列期未知命令（EXECABORT 整笔丢弃），四种形态
 * 极易混淆，混淆它们是生产事故温床；②异常文案与键最终状态双重断言——
 * "抛了异常"与"数据状态"是两个独立事实，只断言异常会漏掉部分生效/
 * 零污染的差别；③rootCause() 穿透 Spring 包装异常直达 Redis 底层错误
 * 文案（boom-after-write/Error compiling script/value is not an integer/
 * EXECABORT）。读者需注意：原子性=不被插队，≠事务回滚——Redis 无
 * undo log，错误只中断未来不撤过去；队列期错误与执行期错误的处置
 * 截然不同（前者整笔丢弃无需补偿，后者必须排查已生效的写）。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>："原子执行不等于回滚"的四种情形，对应 Lua/MULTI
 *       原子性的真实边界：运行时错误后报错前的写仍保留（written）；
 *       编译错误整段不执行键不存在；MULTI 执行期错误同笔 SET 已生效
 *       （goodKey 保留、badKey 仍是原非整数值）；队列期 EXECABORT 连先
 *       入队的 SET 也不执行。</li>
 *   <li><b>②怎么测</b>：真实 Redis（基类双模式路由）+ 容器 demo；
 *       assertThatThrownBy.rootCause() 断言底层错误文案 + 模板直查键值/
 *       存在性断言最终状态；键全 TestKeyCleanup 前缀（runId），
 *       @AfterAll 定向清场共享实例零污染；超时预算基类继承。</li>
 *   <li><b>③为什么可以这样测</b>：四种形态都是 Redis 官方语义事实
 *       （确定性可精确断言）；键最终状态是部分生效/全不执行的直接
 *       证据非推测；错误文案是确定性契约（非动态行号类信息）可含子串
 *       断言；双重断言才能把两类语义的差别钉死成可回归防线。</li>
 * </ul>
 */
class LuaAtomicityDemoTest extends AbstractEmbeddedRedisTest {

    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    private final LuaAtomicityDemo demo;
    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 29-5】【文章 27-12】构造器注入被测 Demo 与字符串模板，@Autowired 必须显式标注。 */
    @Autowired
    LuaAtomicityDemoTest(LuaAtomicityDemo demo, StringRedisTemplate stringRedisTemplate) {
        this.demo = demo;
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 29-5】【文章 27-12】Lua 运行时错误不回滚：error 使脚本中断抛异常，
     * 但报错前的 SET 已生效，键值保留为 written。
     */
    @Test
    void runtimeErrorKeepsPriorWrite() {
        String key = CLEANUP.keyPrefix() + "runtime-after-write";
        assertThatThrownBy(() -> demo.runtimeErrorAfterWrite(key))
                .rootCause()
                .hasMessageContaining("boom-after-write");
        assertThat(stringRedisTemplate.opsForValue().get(key)).isEqualTo("written");
    }

    /**
     * 【文章 29-5】【文章 27-12】Lua 编译错误全不执行：整段编译失败抛异常，
     * 其中的 SET 根本没跑，键不存在。
     */
    @Test
    void compileErrorExecutesNothing() {
        String key = CLEANUP.keyPrefix() + "compile-nothing";
        assertThatThrownBy(() -> demo.compileErrorExecutesNothing(key))
                .rootCause()
                .hasMessageContaining("Error compiling script");
        assertThat(stringRedisTemplate.hasKey(key)).isFalse();
    }

    /**
     * 【文章 29-5】【文章 27-12】MULTI 执行期错误不回滚：INCR 对非整数报错使 exec
     * 抛异常，但同笔 SET 已生效（goodKey 保留），badKey 仍是原非整数值。
     */
    @Test
    void multiRuntimeErrorKeepsSuccessfulCommand() {
        String badKey = CLEANUP.keyPrefix() + "multi-bad";
        String goodKey = CLEANUP.keyPrefix() + "multi-good";
        assertThatThrownBy(() -> demo.multiRuntimeErrorNoRollback(badKey, goodKey))
                .rootCause()
                .hasMessageContaining("value is not an integer");
        assertThat(stringRedisTemplate.opsForValue().get(goodKey)).isEqualTo("set-in-multi");
        assertThat(stringRedisTemplate.opsForValue().get(badKey)).isEqualTo("not-a-number");
    }

    /**
     * 【文章 29-5】【文章 27-12】MULTI 队列期错误 EXECABORT：未知命令在入队阶段被拒，
     * EXEC 整笔丢弃抛 EXECABORT，连先入队的 SET 也不执行，键不存在。
     */
    @Test
    void multiQueueErrorAbortsAll() {
        String key = CLEANUP.keyPrefix() + "multi-abort";
        assertThatThrownBy(() -> demo.multiQueueErrorAbortsAll(key))
                .rootCause()
                .hasMessageContaining("EXECABORT");
        assertThat(stringRedisTemplate.hasKey(key)).isFalse();
    }

    /** 【文章 29-5】【文章 27-12】类级清场：只删本类 runId 前缀键，共享内嵌实例零污染。 */
    @AfterAll
    static void cleanupKeys() {
        CLEANUP.cleanup();
    }
}