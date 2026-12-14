package com.example.gavel.demo.lua;

import com.example.gavel.support.AbstractEmbeddedRedisTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 【文章 29-2】【文章 27-12】LuaSyntaxDemo 的逐项实测：把语法速成（一）的每个
 * 知识点钉死成可回归的断言。
 *
 * <p>验证什么：local 作用域与遮蔽、六种类型名、真值规则（0/空串为真）、
 * and/or 返回操作数与短路、.. 与 # 及自动转换、比较规则（跨类型不互转、
 * 字符串字典序、~=）、无 ++ 运算符（编译期报错）、多重赋值与交换。
 *
 * <p>为什么这样测：这些是读者读懂任何 Redis 脚本的最小语法集合，断言全部基于
 * 内嵌 Redis 真实执行结果而非凭空推断，确保文章里写的每条规则都跑得通。
 *
 * <p>接入方式：继承 AbstractEmbeddedRedisTest 获得完整容器 + 共享内嵌 Redis；
 * 本类纯语法演示不写任何键，无需 TestKeyCleanup 清场。构造器显式 @Autowired
 * 注入被测 Demo（Spring 测试构造器默认不自动装配）。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：语法速成的最小集合，对应读者读懂任何 Redis
 *       脚本的地基规则：local 词法作用域与遮蔽；六种类型名；真值
 *       规则（0 与空串为真）；and/or 返回操作数与短路；.. 与 # 及
 *       自动转换；比较规则（跨类型不互转、字符串字典序 '10'&lt;'9'、
 *       ~=）；无 ++ 运算符（编译期报错）；多重赋值右侧先整体求值
 *       与 a,b=b,a 交换。</li>
 *   <li><b>②怎么测</b>：真实 Redis 纯语法脚本不写键，无需清场；确定性
 *       精确断言（"outer"、"nil|boolean|number|string|table|function"、
 *       "true|true|false|false"、"fallback|set|nil|nil"、"lot-42|15|5"、
 *       "false|true|true|true"、"2,1|nil|2|2,2"）；编译错误用 rootCause
 *       断言文案含 "'=' expected near '+'"；超时预算基类继承。</li>
 *   <li><b>③为什么可以这样测</b>：真值规则防止把合法的 0 价格、0 库存
 *       误判为缺失（条件判断的地基）；local 词法作用域印证沙箱全局写
 *       被拒的纪律；编译期错误整段不执行是确定性语义，rootCause 穿透
 *       Spring 包装取底层文案；断言全部基于真实执行结果，确保文章里
 *       写的每条规则都跑得通。</li>
 * </ul>
 */
class LuaSyntaxDemoTest extends AbstractEmbeddedRedisTest {

    private final LuaSyntaxDemo demo;

    /** 【文章 29-2】【文章 27-12】构造器注入被测 Demo，@Autowired 必须显式标注。 */
    @Autowired
    LuaSyntaxDemoTest(LuaSyntaxDemo demo) {
        this.demo = demo;
    }

    /**
     * 【文章 29-2】【文章 27-12】内层块的同名 local 遮蔽外层，块结束后外层值不变。
     * 证明 local 是词法作用域，也印证脚本里必须用 local（全局写会被沙箱拒绝）。
     */
    @Test
    void localShadowsWithinBlockOnly() {
        assertThat(demo.localVsGlobal()).isEqualTo("outer");
    }

    /**
     * 【文章 29-2】【文章 27-12】type() 对六种常用值返回正确类型名。
     * number 不分整浮、table 是唯一复合结构、function 是一等值，这三点是后续
     * 返回值转换与函数式写法的基础。
     */
    @Test
    void typeNamesMatchLuaSemantics() {
        assertThat(demo.typeTour())
                .isEqualTo("nil|boolean|number|string|table|function");
    }

    /**
     * 【文章 29-2】【文章 27-12】只有 nil/false 为假：not 0 与 not '' 都是 false。
     * 这条规则防止把合法的 0 价格、0 库存误判为缺失，是条件判断的地基。
     */
    @Test
    void zeroAndEmptyStringAreTruthy() {
        assertThat(demo.truthiness()).isEqualTo("true|true|false|false");
    }

    /**
     * 【文章 29-2】【文章 27-12】and/or 返回操作数本身且短路：or 补默认值、
     * and 做 nil 安全导航，nil and error(...) 不触发 error，false or nil 得 nil。
     */
    @Test
    void andOrReturnOperandsAndShortCircuit() {
        assertThat(demo.andOrShortCircuit()).isEqualTo("fallback|set|nil|nil");
    }

    /**
     * 【文章 29-2】【文章 27-12】.. 拼接自动把数字转字符串，算术里字符串自动转数字，
     * # 对字符串返回字节长度。
     */
    @Test
    void concatLengthAndCoercion() {
        assertThat(demo.concatAndLength()).isEqualTo("lot-42|15|5");
    }

    /**
     * 【文章 29-2】【文章 27-12】比较规则：'1'==1 为 false（跨类型不互转）、
     * '10'<'9' 为 true（字符串字典序）、1==1.0 为 true、~= 表示不等。
     */
    @Test
    void comparisonDoesNotCoerceAcrossTypes() {
        assertThat(demo.comparisonRules()).isEqualTo("false|true|true|true");
    }

    /**
     * 【文章 29-2】【文章 27-12】x++ 在编译期就失败，整段脚本一行都不执行。
     * Spring 把真实 Redis 错误包在 cause 链里，故用 rootCause() 取底层文案断言。
     */
    @Test
    void incrementOperatorIsCompileError() {
        assertThatThrownBy(() -> demo.noIncrementOperator())
                .rootCause()
                .hasMessageContaining("'=' expected near '+'");
    }

    /**
     * 【文章 29-2】【文章 27-12】多重赋值右侧先整体求值：a,b=b,a 交换得 2,1；
     * 不足补 nil；多余丢弃；g,h=h,g+1 用旧值得 2,2。
     */
    @Test
    void multipleAssignmentEvaluatesRightSideFirst() {
        assertThat(demo.multipleAssignmentAndSwap()).isEqualTo("2,1|nil|2|2,2");
    }
}