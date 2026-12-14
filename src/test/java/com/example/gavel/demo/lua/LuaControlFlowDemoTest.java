package com.example.gavel.demo.lua;

import com.example.gavel.support.AbstractEmbeddedRedisTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【文章 29-2】【文章 27-12】LuaControlFlowDemo 的逐项实测：把分支与四种循环
 * 钉死成可回归的断言。
 *
 * <p>验证什么：if/elseif/else 三分支、numeric for 含负步长、generic for 配合 pairs、
 * while 先判后做、repeat-until 至少执行一次、break 提前退出。
 *
 * <p>为什么这样测：控制流决定脚本逻辑走向，repeat-until 与 while 的判断时机差异、
 * break 的退出范围都是易错点，实测钉死避免文章讲错。
 *
 * <p>接入方式：继承 AbstractEmbeddedRedisTest；纯语法演示不写键，无需清场；
 * 构造器显式 @Autowired 注入被测 Demo。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：Lua 分支与四种循环的控制流语义，对应脚本逻辑
 *       走向的易错点：if/elseif/else 三分支各命中一次；numeric for 含负
 *       步长倒序；generic for 配 pairs 遍历哈希表；while 先判后做；
 *       repeat-until 至少执行一次（until 恒真时 body 仍执行）；break 命中
 *       即退出不迭代后续。</li>
 *   <li><b>②怎么测</b>：真实 Redis 执行纯语法脚本（基类双模式路由）；
 *       确定性字符串/数值精确断言（"high|mid|low"、"15|10,8,6,4,2"、
 *       60、"5|0"、"3|11"、7）；不写键无清场需求；超时预算基类继承。</li>
 *   <li><b>③为什么可以这样测</b>：控制流是 Lua 语言的确定性语义事实，
 *       真实 Redis 内嵌 Lua 解释器执行结果可精确断言无需容忍；
 *       repeat-until 与 while 的判断时机差异、break 退出范围都是易错点，
 *       实测钉死避免文章讲错；继承基类只为复用双模式路由与超时预算
 *       （云跑同样成立，控制流语义不随版本/链路漂移）。</li>
 * </ul>
 */
class LuaControlFlowDemoTest extends AbstractEmbeddedRedisTest {

    private final LuaControlFlowDemo demo;

    /** 【文章 29-2】【文章 27-12】构造器注入被测 Demo，@Autowired 必须显式标注。 */
    @Autowired
    LuaControlFlowDemoTest(LuaControlFlowDemo demo) {
        this.demo = demo;
    }

    /**
     * 【文章 29-2】【文章 27-12】if/elseif/else 按价格分级，三个分支各命中一次。
     */
    @Test
    void ifElseifElseCoversAllBranches() {
        assertThat(demo.ifElseifElse()).isEqualTo("high|mid|low");
    }

    /**
     * 【文章 29-2】【文章 27-12】numeric for：1..5 累加 15；步长 -2 倒序得 10,8,6,4,2。
     */
    @Test
    void numericForWithPositiveAndNegativeStep() {
        assertThat(demo.numericFor()).isEqualTo("15|10,8,6,4,2");
    }

    /**
     * 【文章 29-2】【文章 27-12】generic for 配合 pairs 遍历哈希表累加得 60。
     */
    @Test
    void genericForIteratesTable() {
        assertThat(demo.genericFor()).isEqualTo(60L);
    }

    /**
     * 【文章 29-2】【文章 27-12】while 先判后做：循环 5 次后 n 归 0。
     */
    @Test
    void whileChecksConditionFirst() {
        assertThat(demo.whileLoop()).isEqualTo("5|0");
    }

    /**
     * 【文章 29-2】【文章 27-12】repeat-until 先做后判：n 到 3 退出；until 恒真时 body 仍执行一次得 11。
     */
    @Test
    void repeatUntilRunsAtLeastOnce() {
        assertThat(demo.repeatUntil()).isEqualTo("3|11");
    }

    /**
     * 【文章 29-2】【文章 27-12】break 命中即退出：found=7，不再迭代后续。
     */
    @Test
    void breakExitsLoopEarly() {
        assertThat(demo.breakExample()).isEqualTo(7L);
    }
}