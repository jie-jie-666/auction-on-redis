package com.example.gavel.demo.lua;

import com.example.gavel.support.AbstractEmbeddedRedisTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 【文章 29-4】【文章 27-12】【复杂】LuaReturnConversionDemo 的逐项实测：把整张返回值
 * 转换表钉死成可回归的断言。
 *
 * <p>验证什么：number 向零截断、true/false/nil 配 INTEGER 与 BOOLEAN 的不同结果、
 * table 遇真 nil 截断 vs false 变 null 元素不截断、嵌套截断、哈希部分丢弃、空表、
 * 字符串元素保持 String、string→bulk、nil→null、多返回值取首、status_reply、
 * ReturnType 错配抛异常、error_reply 抛异常、math.random() 配 INTEGER 恒 0。
 *
 * <p>为什么这样测：转换陷阱是脚本返回值 bug 的高发区，每项都基于内嵌 Redis 真实
 * 执行结果。特别注意 false 配 INTEGER 得 null 而配 BOOLEAN 得 FALSE 这一客户端
 * 映射差异，以及数组中 false 与真 nil 的不同行为。
 *
 * <p>接入方式：继承 AbstractEmbeddedRedisTest；纯转换演示不写键，无需清场；
 * 构造器显式 @Autowired 注入被测 Demo。
 *
 * <p>【复杂】复杂点：①类型映射陷阱（Lua→RESP→Java 三层转换）——
 * false 配 INTEGER 得 null（协议 nil，不是 0）而配 BOOLEAN 得 FALSE
 * （Lettuce 把协议 nil 映射成 false），nil 配 BOOLEAN 也得 FALSE 与 false
 * 不可区分——同一 Lua 值在不同 ReturnType 下结果截然不同；②真 nil
 * 截断 vs false 变 null 元素——{1,nil,3}→[1] 截断，{true,false,1}→
 * [1,null,1] 不截断，嵌套 table 同理；③哈希部分被丢弃/number 向零
 * 截断（-3.9→-3、-0.5→0）/2^53 精度边界/字符串元素保持 String 非 Long；
 * ④ReturnType 错配抛 NumberFormatException、error_reply 抛异常、
 * math.random() 配 INTEGER 恒 0（[0,1) 向零截断）。读者需注意：转换表
 * 是脚本返回值 bug 高发区，每项都基于内嵌 Redis 真实执行结果（协议
 * 事实非推测）；生产脚本返回值选型必须对照本表，否则 false/nil 语义
 * 在客户端静默失真。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：整张 Lua→客户端返回值转换表，对应脚本返回值
 *       的类型映射契约：number 向零截断；true/false/nil 配 INTEGER 与
 *       BOOLEAN 的不同结果；table 真 nil 截断 vs false null 元素；嵌套
 *       截断；哈希丢弃；空表；字符串保持；string→bulk；nil→null；多返回
 *       值取首；status_reply；错配抛异常；error_reply；random 配 INTEGER 恒 0。</li>
 *   <li><b>②怎么测</b>：真实 Redis 执行纯转换脚本（基类双模式路由）；
 *       逐项精确断言（containsExactly 钉死元素顺序与 null 位置，
 *       isNull/isFalse 区分协议 nil 与布尔映射）；异常项 rootCause 含
 *       关键文案；不写键无清场需求；超时预算基类继承。</li>
 *   <li><b>③为什么可以这样测</b>：转换规则是 RESP 协议 + Lettuce 映射
 *       的确定性事实，每项基于真实执行结果可精确断言无需容忍；
 *       false/nil 在不同 ReturnType 下的差异是客户端映射陷阱的直接
 *       证据（非环境相关，云跑同样成立）；2^53 边界钉死 double 精度
 *       极限；实测钉死整张表避免文章讲错、生产选型踩坑。</li>
 * </ul>
 */
class LuaReturnConversionDemoTest extends AbstractEmbeddedRedisTest {

    private final LuaReturnConversionDemo demo;

    /** 【文章 29-4】【文章 27-12】构造器注入被测 Demo，@Autowired 必须显式标注。 */
    @Autowired
    LuaReturnConversionDemoTest(LuaReturnConversionDemo demo) {
        this.demo = demo;
    }

    /** 【文章 29-4】【文章 27-12】number 向零截断：3.9→3、-3.9→-3、-0.5→0，2^53 精确。 */
    @Test
    void numberTruncatesTowardZero() {
        assertThat(demo.numberTruncatesTowardZero())
                .containsExactly(3L, -3L, 0L, 9007199254740992L);
    }

    /** 【文章 29-4】【文章 27-12】true 配 INTEGER 得 1。 */
    @Test
    void trueAsLongIsOne() {
        assertThat(demo.trueAsLong()).isEqualTo(1L);
    }

    /** 【文章 29-4】【文章 27-12】false 配 INTEGER 得 null（协议 nil，不是 0）。 */
    @Test
    void falseAsLongIsNull() {
        assertThat(demo.falseAsLong()).isNull();
    }

    /** 【文章 29-4】【文章 27-12】true 配 BOOLEAN 得 TRUE。 */
    @Test
    void trueAsBooleanIsTrue() {
        assertThat(demo.trueAsBoolean()).isTrue();
    }

    /** 【文章 29-4】【文章 27-12】false 配 BOOLEAN 得 FALSE（Lettuce 把协议 nil 映射成 false）。 */
    @Test
    void falseAsBooleanIsFalse() {
        assertThat(demo.falseAsBoolean()).isFalse();
    }

    /** 【文章 29-4】【文章 27-12】nil 配 BOOLEAN 也得 FALSE，与 false 不可区分。 */
    @Test
    void nilAsBooleanIsFalse() {
        assertThat(demo.nilAsBoolean()).isFalse();
    }

    /** 【文章 29-4】【文章 27-12】table 遇真 nil 截断：{1,nil,3} → [1]。 */
    @Test
    void tableTruncatesAtRealNil() {
        assertThat(demo.tableTruncatesAtNil()).containsExactly(1L);
    }

    /** 【文章 29-4】【文章 27-12】false 在数组里变 null 元素但不截断：{true,false,1} → [1,null,1]。 */
    @Test
    void falseInArrayIsNullElementWithoutTruncation() {
        assertThat(demo.falseInArrayBecomesNullNotTruncate()).containsExactly(1L, null, 1L);
    }

    /** 【文章 29-4】【文章 27-12】嵌套 table 遇 nil 截断：{1,{2,nil,3}} → [1,[2]]。 */
    @Test
    void nestedTableTruncatesAtNil() {
        assertThat(demo.nestedTableTruncates()).containsExactly(1L, List.of(2L));
    }

    /** 【文章 29-4】【文章 27-12】数组里的 number 向零截断：{1.9,2.9} → [1,2]。 */
    @Test
    void tableFloatsTruncate() {
        assertThat(demo.tableFloatsTruncate()).containsExactly(1L, 2L);
    }

    /** 【文章 29-4】【文章 27-12】哈希部分被丢弃：{a=1,b=2} → 空数组。 */
    @Test
    void hashPartIsDropped() {
        assertThat(demo.hashPartDropped()).isEmpty();
    }

    /** 【文章 29-4】【文章 27-12】空 table → 空数组。 */
    @Test
    void emptyTableIsEmptyList() {
        assertThat(demo.emptyTable()).isEmpty();
    }

    /** 【文章 29-4】【文章 27-12】字符串元素保持 String：{'1','2'} → ["1","2"]（非 Long）。 */
    @Test
    void stringElementsStayStrings() {
        assertThat(demo.stringElementsStayStrings()).containsExactly("1", "2");
    }

    /** 【文章 29-4】【文章 27-12】string → bulk → String。 */
    @Test
    void stringToBulk() {
        assertThat(demo.stringToBulk()).isEqualTo("gavel");
    }

    /** 【文章 29-4】【文章 27-12】nil → null（配 VALUE）。 */
    @Test
    void nilToNull() {
        assertThat(demo.nilToNull()).isNull();
    }

    /** 【文章 29-4】【文章 27-12】多返回值只取第一个：return 1,2 → 1。 */
    @Test
    void multipleReturnsOnlyFirstKept() {
        assertThat(demo.multipleReturnsOnlyFirst()).isEqualTo(1L);
    }

    /** 【文章 29-4】【文章 27-12】status_reply 配 STATUS 得 "OK"。 */
    @Test
    void statusReplyAsString() {
        assertThat(demo.statusReply()).isEqualTo("OK");
    }

    /** 【文章 29-4】【文章 27-12】ReturnType 错配：status_reply 配 INTEGER 抛 NumberFormatException。 */
    @Test
    void returnTypeMismatchThrows() {
        assertThatThrownBy(() -> demo.returnTypeMismatch())
                .rootCause()
                .hasMessageContaining("For input string");
    }

    /** 【文章 29-4】【文章 27-12】error_reply 使客户端抛异常，底层消息为 custom-bad。 */
    @Test
    void errorReplyThrowsWithMessage() {
        assertThatThrownBy(() -> demo.errorReply())
                .rootCause()
                .hasMessageContaining("custom-bad");
    }

    /** 【文章 29-4】【文章 27-12】math.random() 配 INTEGER 恒 0（[0,1) 向零截断）。 */
    @Test
    void randomAsIntegerIsZero() {
        assertThat(demo.randomAsIntegerIsZero()).isZero();
    }
}