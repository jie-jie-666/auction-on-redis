package com.example.gavel.demo.lua;

import com.example.gavel.support.AbstractEmbeddedRedisTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 【文章 29-2】【文章 27-12】LuaPcallDemo 的逐项实测：把保护调用与错误处理的
 * 每个知识点钉死成可回归的断言。
 *
 * <p>验证什么：pcall 成功/失败两种返回模式、error 级别 0/1/2 的位置前缀差异、
 * pcall 传参与多返回值、pcall 捕获不了编译错误。
 *
 * <p>为什么这样测：pcall 是写健壮脚本与理解 redis.pcall 的基础；级别参数与
 * "编译错误不可捕获"是易错边界。错误信息含动态行号，故对带前缀项只断言关键
 * 子串而非整串，对级别 0 项断言精确值。
 *
 * <p>接入方式：继承 AbstractEmbeddedRedisTest；纯语法演示不写键，无需清场；
 * 构造器显式 @Autowired 注入被测 Demo。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：保护调用与错误处理的每个知识点，对应健壮脚本
 *       与 redis.pcall 的语言基础：pcall 成功 true+结果/失败 false+消息
 *       且外层不中断；error 级别 0 无前缀、1/2 带 user_script 位置前缀；
 *       pcall 传参与多返回值（除零被捕获得 false,divide by zero）；
 *       编译错误绕过 pcall（if 缺 end 整段编译失败）。</li>
 *   <li><b>②怎么测</b>：真实 Redis 执行纯语法脚本（基类双模式路由）；
 *       级别 0 精确断言 'nopos'，带前缀项只断言关键子串（user_script/
 *       withpos/blame——错误信息含动态行号）；编译错误 rootCause 含
 *       "Error compiling script"；不写键无清场需求；超时预算基类继承。</li>
 *   <li><b>③为什么可以这样测</b>：动态行号是脚本文本决定的确定性行为
 *       非环境噪声——子串断言保住语义可验证部分（位置前缀有无/消息
 *       关键词）而非容忍掩盖；pcall 捕获不了编译错误是重要边界
 *       （编译在执行前，保护调用无从介入）；级别参数语义是 Lua 语言
 *       事实，实测钉死确保文章讲解准确。</li>
 * </ul>
 */
class LuaPcallDemoTest extends AbstractEmbeddedRedisTest {

    private final LuaPcallDemo demo;

    /** 【文章 29-2】【文章 27-12】构造器注入被测 Demo，@Autowired 必须显式标注。 */
    @Autowired
    LuaPcallDemoTest(LuaPcallDemo demo) {
        this.demo = demo;
    }

    /**
     * 【文章 29-2】【文章 27-12】pcall 成功返回 true+结果，失败返回 false+消息且外层不中断。
     */
    @Test
    void pcallReturnsOkAndResultOrError() {
        assertThat(demo.pcallCatchesRuntimeError()).isEqualTo("true,42|false,boom");
    }

    /**
     * 【文章 29-2】【文章 27-12】error 级别：0 无前缀（精确 'nopos'）、1 与 2 都带
     * user_script 位置前缀且含各自消息。行号动态故只断言子串。
     */
    @Test
    void errorLevelControlsPositionPrefix() {
        String[] parts = demo.errorLevelControlsPosition().split("\\|");
        assertThat(parts).hasSize(3);
        assertThat(parts[0]).isEqualTo("nopos");
        assertThat(parts[1]).contains("user_script").contains("withpos");
        assertThat(parts[2]).contains("user_script").contains("blame");
    }

    /**
     * 【文章 29-2】【文章 27-12】pcall 传参：正常除得 true,5；除零被捕获得 false,divide by zero。
     */
    @Test
    void pcallPassesArgumentsAndCatchesError() {
        assertThat(demo.pcallPassesArguments()).isEqualTo("true,5|false,divide by zero");
    }

    /**
     * 【文章 29-2】【文章 27-12】编译错误绕过 pcall：if 缺 end 整段编译失败，
     * 调用方收到含 "Error compiling script" 的底层异常。
     */
    @Test
    void compileErrorCannotBeCaughtByPcall() {
        assertThatThrownBy(() -> demo.compileErrorBypassesPcall())
                .rootCause()
                .hasMessageContaining("Error compiling script");
    }
}