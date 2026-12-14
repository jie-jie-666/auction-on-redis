package com.example.gavel.demo.lua;

import com.example.gavel.support.AbstractEmbeddedRedisTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【文章 29-2】【文章 27-12】LuaStringDemo 的逐项实测：把 string 库与模式匹配的
 * 每个知识点钉死成可回归的断言。
 *
 * <p>验证什么：format 占位符与对齐、len 字节数（含中文）、sub 负下标、byte/char、
 * find 的 plain 与模式之别、字符类 %d/%a 与 match/gsub、惰性 .- 与贪婪 .*、
 * gmatch 迭代、rep 与大小写反转。
 *
 * <p>为什么这样测：解析与格式化是脚本的高频操作，模式匹配规则与 Java 正则不同，
 * 量词选错会多吞少吞字符。全部断言基于内嵌 Redis 真实执行结果。
 *
 * <p>接入方式：继承 AbstractEmbeddedRedisTest；纯语法演示不写键，无需清场；
 * 构造器显式 @Autowired 注入被测 Demo。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：string 库与模式匹配的每个知识点，对应脚本高频
 *       的解析与格式化操作：format 占位符与三种宽度对齐；len 字节数
 *       （含中文 '落槌'=6）；sub 负下标；byte/char 互转；find 的 plain
 *       与模式之别；字符类 %d/%a 与 match/gsub；惰性 .- 与贪婪 .*；
 *       gmatch 迭代；rep 与大小写反转。</li>
 *   <li><b>②怎么测</b>：真实 Redis 纯语法脚本不写键，无需清场；确定性
 *       字符串逐字断言（"lot-42-3.14|ff|100%|[   42][42   ][00042]"、
 *       "5|6|ave|el|65,66|HI"、"2,2|1,1|nil"、"123|lot|aXbX|2"、
 *       "a|a&gt;&lt;b|price"、"hammer,price"、"ababab|GAVEL|gavel|levag"）；
 *       超时预算基类继承。</li>
 *   <li><b>③为什么可以这样测</b>：Lua 模式匹配规则与 Java 正则不同
 *       （量词选错会多吞少吞字符），len 是字节数非字符数（中文 UTF-8
 *       每字 3 字节）——全部断言基于内嵌 Redis 真实执行结果而非凭空
 *       推断，确保文章里写的每条规则都跑得通；字符串处理是确定性
 *       计算，精确断言合法且必要。</li>
 * </ul>
 */
class LuaStringDemoTest extends AbstractEmbeddedRedisTest {

    private final LuaStringDemo demo;

    /** 【文章 29-2】【文章 27-12】构造器注入被测 Demo，@Autowired 必须显式标注。 */
    @Autowired
    LuaStringDemoTest(LuaStringDemo demo) {
        this.demo = demo;
    }

    /**
     * 【文章 29-2】【文章 27-12】format：%s/%d/%.2f/%x/%% 与三种宽度对齐都按预期产出。
     */
    @Test
    void formatPlaceholdersAndPadding() {
        assertThat(demo.formatBasics())
                .isEqualTo("lot-42-3.14|ff|100%|[   42][42   ][00042]");
    }

    /**
     * 【文章 29-2】【文章 27-12】len 返回字节数（'落槌'=6）、sub 负下标取尾部、byte/char 互转。
     */
    @Test
    void lenCountsBytesAndSubSupportsNegativeIndex() {
        assertThat(demo.lenSubByteChar()).isEqualTo("5|6|ave|el|65,66|HI");
    }

    /**
     * 【文章 29-2】【文章 27-12】find：plain=true 按字面匹配点号命中下标 2，模式 '.' 命中首字符，
     * 找不到返回 nil。
     */
    @Test
    void findPlainVersusPattern() {
        assertThat(demo.findPlainVsPattern()).isEqualTo("2,2|1,1|nil");
    }

    /**
     * 【文章 29-2】【文章 27-12】字符类与 match/gsub：提取数字 123、开头字母 lot、替换得 aXbX 共 2 次。
     */
    @Test
    void characterClassesMatchAndGsub() {
        assertThat(demo.patternClasses()).isEqualTo("123|lot|aXbX|2");
    }

    /**
     * 【文章 29-2】【文章 27-12】量词：惰性 .- 捕获最短 'a'，贪婪 .* 捕获最长 'a><b'，%a+ 取 price。
     */
    @Test
    void lazyVersusGreedyQuantifier() {
        assertThat(demo.quantifiersLazyGreedy()).isEqualTo("a|a><b|price");
    }

    /**
     * 【文章 29-2】【文章 27-12】gmatch 迭代提取单词：hammer,price（数字不被 %a+ 匹配）。
     */
    @Test
    void gmatchIteratesAllMatches() {
        assertThat(demo.gmatchIteration()).isEqualTo("hammer,price");
    }

    /**
     * 【文章 29-2】【文章 27-12】rep 重复、upper/lower/reverse 转换。
     */
    @Test
    void repAndCaseConversion() {
        assertThat(demo.repAndCase()).isEqualTo("ababab|GAVEL|gavel|levag");
    }
}