package com.example.gavel.demo.lua;

import com.example.gavel.support.AbstractEmbeddedRedisTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【文章 29-3】【文章 27-12】【复杂】LuaSandboxDemo 的逐项实测：把沙箱限制钉死成可回归
 * 的断言。
 *
 * <p>验证什么：全局写被拒（pcall 捕获）、危险能力缺席（io/require/
 * os.execute/os.getenv）、math.random 序列与整数跨运行确定、TIME 命令取时间、
 * redis.sha1hex 可用。
 *
 * <p>为什么这样测（任务28 跨版本性质断言）：沙箱限制决定脚本能用什么，
 * 但具体值/文案随版本演进（云 8.2 实测）：随机数断言"两次相等"而非具体值
 * （demo 显式播种后两代都确定）；全局写错误文案 5.0 是 "create global
 * variable"、7.0+ 是 "readonly table"，断言两代之一（性质：被拒）；
 * 危险库探测钉"危险能力全 nil"而非"os 表不存在"（7.4+ os 是受限表）。
 * 全局写错误含动态行号故断言子串。
 *
 * <p>接入方式：继承 AbstractEmbeddedRedisTest；纯沙箱演示不写键，无需清场；
 * 构造器显式 @Autowired 注入被测 Demo。
 *
 * <p>【复杂】复杂点：①跨版本性质断言（任务28，既有★段保留）——沙箱
 * 限制决定脚本能用什么，但具体值/文案随版本演进：全局写错误文案 5.0 是
 * "create global variable"、7.0+ 是 "readonly table"，satisfiesAnyOf 断言两代
 * 之一（钉的是"被拒"性质非某代措辞）；②危险能力探测钉"四个能力全 nil"
 * 而非"os 表不存在"——5.0 整体移除 os，7.4+ 保留受限表只暴露 os.clock
 * （云实测 type(os)==table），但 io/require/os.execute/os.getenv 两代都缺席
 * ——这才是沙箱的安全性质；③math.random 跨版本确定性——5.0 天然固定
 * 种子、7.0+ 每次随机重播种（云实测 45→36 漂移），demo 显式 randomseed(42)
 * 后两代都跨运行同序列，断言"两次相等"而非具体值；④全局写错误含动态
 * 行号故断言子串。读者需注意：性质断言不是放宽——"被拒/缺席/确定"才是
 * 沙箱的不变量，具体措辞/随机值是实现细节；sha1hex('abc') 是公开已知
 * SHA1 值可精确断言。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：Redis Lua 沙箱的安全限制与可用能力，对应脚本
 *       能用什么/不能用什么的生产边界：全局写被拒（pcall 捕获）；
 *       io/require/os.execute/os.getenv 全 nil；显式播种后随机序列跨运行
 *       确定；os 不可用时 TIME 命令取时间（table|2）；redis.sha1hex 可用。</li>
 *   <li><b>②怎么测</b>：真实 Redis（内嵌 5.0.14 与云 8.2.13 双模式都跑）；
 *       全局写 satisfiesAnyOf 两代文案之一 + 子串断言（动态行号）；
 *       危险能力 "nil|nil|nil|nil" 精确断言；随机两次调用相等断言 +
 *       区间断言 [1,100]；sha1hex 公开已知值逐字断言；不写键无清场。</li>
 *   <li><b>③为什么可以这样测</b>：沙箱的安全性质（全局写被拒/危险能力
 *       缺席）跨版本不变，具体文案/表形态随版本演进——钉性质不钉实现
 *       细节是跨版本断言的合法口径（非掩盖：两代文案都是真实拒绝证据）；
 *       显式播种把 7.0+ 的随机重播种收敛为确定序列，"两次相等"是可重复
 *       验证的性质；TIME/sha1hex 是沙箱内合法替代能力，确定性可精确断言。</li>
 * </ul>
 */
class LuaSandboxDemoTest extends AbstractEmbeddedRedisTest {

    private final LuaSandboxDemo demo;

    /** 【文章 29-3】【文章 27-12】构造器注入被测 Demo，@Autowired 必须显式标注。 */
    @Autowired
    LuaSandboxDemoTest(LuaSandboxDemo demo) {
        this.demo = demo;
    }

    /**
     * 【文章 29-3】【文章 27-12】创建全局变量被沙箱拒绝：pcall 得 false 与错误消息。
     * ★文案随版本演进（任务28）：5.0 全局保护报 "Script attempted to create
     * global variable 'counter'"；7.0+ 只读表保护报 "Attempt to modify a
     * readonly table"（云 8.2 实测）。断言两代文案之一——钉的是"全局写
     * 被拒"的性质，不是某一代的具体措辞。
     */
    @Test
    void globalWriteIsRejected() {
        assertThat(demo.globalWriteRejected())
                .startsWith("false|")
                .satisfiesAnyOf(
                        msg -> assertThat(msg).contains("Script attempted to create global variable 'counter'"),
                        msg -> assertThat(msg).contains("Attempt to modify a readonly table"));
    }

    /**
     * 【文章 29-3】【文章 27-12】危险能力缺席：io/require/os.execute/os.getenv 全 nil。
     * ★不钉 type(os)：5.0 整体移除 os，7.4+ 保留受限表只暴露 os.clock
     * （云实测 type(os)==table）；但四个危险能力两代都缺席——这才是沙箱的安全性质。
     */
    @Test
    void dangerousLibrariesAreAbsent() {
        assertThat(demo.dangerousLibsAbsent()).isEqualTo("nil|nil|nil|nil");
    }

    /**
     * 【文章 29-3】【文章 27-12】math.random 序列确定性：连续两次运行结果完全一致。
     * demo 显式 math.randomseed(42)：5.0 天然固定种子、7.0+ 每次随机重播种，
     * 显式播种后两代都跨运行同序列（断言"相等"的性质不随版本变）。
     */
    @Test
    void randomSequenceIsDeterministic() {
        assertThat(demo.randomDeterministicAcrossRuns())
                .isEqualTo(demo.randomDeterministicAcrossRuns());
    }

    /**
     * 【文章 29-3】【文章 27-12】math.random(1,100) 确定性：两次同值且落在区间内。
     * demo 显式播种后跨版本确定（7.0+ 不播种则每次随机，云实测 45→36 漂移）。
     */
    @Test
    void randomIntIsDeterministicAndInRange() {
        Long first = demo.randomIntDeterministic();
        Long second = demo.randomIntDeterministic();
        assertThat(first).isEqualTo(second).isBetween(1L, 100L);
    }

    /**
     * 【文章 29-3】【文章 27-12】os 不可用时用 TIME 命令：返回含两元素的 table。
     */
    @Test
    void timeIsAvailableViaRedisCommand() {
        assertThat(demo.timeViaRedisCommand()).isEqualTo("table|2");
    }

    /**
     * 【文章 29-3】【文章 27-12】redis.sha1hex('abc') 等于公开已知的 SHA1 值。
     */
    @Test
    void sha1hexIsAvailable() {
        assertThat(demo.sha1hexAvailable())
                .isEqualTo("a9993e364706816aba3e25717850c26c9cd0d89d");
    }
}