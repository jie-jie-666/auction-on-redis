package com.example.gavel.demo.lua;

import com.example.gavel.support.AbstractEmbeddedRedisTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【文章 29-2】【文章 27-12】LuaFunctionDemo 的逐项实测：把函数的每个知识点
 * 钉死成可回归的断言。
 *
 * <p>验证什么：多返回值全取/只取首个、变长参数求和、select('#',...) 含 nil 精确计数、
 * 闭包 upvalue 各实例独立、函数作值传递与匿名函数、local function 递归。
 *
 * <p>为什么这样测：多返回值是 redis.pcall 返回模式的基础，select 计数与闭包独立性
 * 都是易错点，实测钉死确保文章讲解准确。
 *
 * <p>接入方式：继承 AbstractEmbeddedRedisTest；纯语法演示不写键，无需清场；
 * 构造器显式 @Autowired 注入被测 Demo。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：Lua 函数机制的每个知识点，对应健壮脚本的语言
 *       基础：多返回值全取/只取首个；变长参数 select 逐个取值求和；
 *       select('#',...) 含 nil 仍精确计数；闭包 upvalue 各实例独立
 *       （c1 三次得 3、c2 一次得 1）；函数作值传递/匿名函数；
 *       local function 递归 6!=720。</li>
 *   <li><b>②怎么测</b>：真实 Redis 执行纯语法脚本（基类双模式路由）；
 *       确定性字符串/数值精确断言（"3,9|3"、"6|3"、3、"3|1"、
 *       "10|8|-3"、720）；不写键无清场需求；超时预算基类继承。</li>
 *   <li><b>③为什么可以这样测</b>：多返回值是 redis.pcall 返回模式的
 *       基础（true+结果/false+消息），select 计数与闭包独立性都是
 *       易错点；Lua 函数语义是语言确定性事实，真实内嵌解释器执行
 *       结果可精确断言无需容忍；实测钉死确保文章讲解准确，云跑
 *       同样成立（语义不随版本/链路漂移）。</li>
 * </ul>
 */
class LuaFunctionDemoTest extends AbstractEmbeddedRedisTest {

    private final LuaFunctionDemo demo;

    /** 【文章 29-2】【文章 27-12】构造器注入被测 Demo，@Autowired 必须显式标注。 */
    @Autowired
    LuaFunctionDemoTest(LuaFunctionDemo demo) {
        this.demo = demo;
    }

    /**
     * 【文章 29-2】【文章 27-12】多返回值：全取得 3,9，只声明一个变量取首个 3。
     */
    @Test
    void multipleReturnsCanBePartiallyReceived() {
        assertThat(demo.multipleReturns()).isEqualTo("3,9|3");
    }

    /**
     * 【文章 29-2】【文章 27-12】变长参数求和：select(i,...) 逐个取值累加得 6，个数 3。
     */
    @Test
    void varargsSumWithSelect() {
        assertThat(demo.varargsSum()).isEqualTo("6|3");
    }

    /**
     * 【文章 29-2】【文章 27-12】select('#',...) 含 nil 仍精确计数得 3。
     */
    @Test
    void selectCountsNilArguments() {
        assertThat(demo.varargsCount()).isEqualTo(3L);
    }

    /**
     * 【文章 29-2】【文章 27-12】闭包：两个计数器各自独立，c1 三次得 3、c2 一次得 1。
     */
    @Test
    void closureUpvaluesAreIndependent() {
        assertThat(demo.closureUpvalue()).isEqualTo("3|1");
    }

    /**
     * 【文章 29-2】【文章 27-12】函数作值：高阶函数调用、table 存函数、匿名函数都得预期值。
     */
    @Test
    void functionsAreFirstClassValues() {
        assertThat(demo.functionAsValue()).isEqualTo("10|8|-3");
    }

    /**
     * 【文章 29-2】【文章 27-12】local function 递归：6! = 720。
     */
    @Test
    void recursionWithLocalFunction() {
        assertThat(demo.recursion()).isEqualTo(720L);
    }
}