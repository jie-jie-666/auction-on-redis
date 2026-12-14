package com.example.gavel.demo.transaction;

import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.TestKeyCleanup;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【文章 27-16】【复杂】SyntaxErrorDemo 镜像测试：Lua 编译期错误——整个脚本被拒，一条命令都不执行。
 *
 * <p>验证什么（与反例主代码注释一一对应）：
 * <ol>
 *   <li>编译错误被拒：故意写坏的脚本（if 未闭合）执行抛异常，rejected==true
 *       ——EVAL 先编译后执行，load 阶段失败直接返回错误；</li>
 *   <li>服务端零污染：脚本第一行是合法 SET，但编译失败时它同样不执行，
 *       keyExists==false——"全不执行"的完整实证；</li>
 *   <li>已有键不受影响：预先写入的值在坏脚本执行后原样保留，
 *       进一步实证没有任何命令生效（无需任何补偿清理）。</li>
 * </ol>
 *
 * <p>对照阅读：RuntimeErrorDemo 的运行时错误"已执行不回滚"——两种失败形态
 * 处置方式截然不同，混淆它们是生产事故的温床。
 *
 * <p>隔离纪律：键全部 TestKeyCleanup 前缀；即使意外写入也可定向清理。
 *
 * <p>【复杂】复杂点：①Lua 编译期/运行期失败形态边界——EVAL 先编译后
 * 执行，load 阶段失败整个脚本被拒（第一行合法 SET 也从未执行），与
 * RuntimeErrorDemo 的"已执行不回滚"处置截然不同：编译错误无需补偿，
 * 运行时错误必须排查已生效的写；②故意写坏的脚本（if 未闭合）——
 * 语法检查在第二行失败但第一行完全合法，这正是"全不执行"的必要
 * 构造（若第一行就坏无法区分编译拒绝与执行中断）；③零污染需双重
 * 实证——新键不存在 + 预写值原样保留（若"执行到一半出错"第一行 SET
 * 会覆盖预写值）。读者需注意："抛了异常"不等于"没写数据"，必须
 * 再查 hasKey/读回值才是零污染完整实证；混淆两种失败形态是生产
 * 事故的温床。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：Lua 编译期错误的"全不执行、零污染"语义，对应
 *       EVAL 先编译后执行的脚本生命周期：坏脚本被拒（rejected==true）；
 *       第一行合法 SET 也未执行（keyExists==false）；预写值原样保留
 *       （没有任何命令生效，无需补偿清理）。</li>
 *   <li><b>②怎么测</b>：真实 Redis + 容器坏脚本 demo；Outcome 两独立事实
 *       断言（rejected + keyExists）；预写 original-value 后执行坏脚本
 *       读回值逐字相等断言；键全 TestKeyCleanup 前缀，@AfterAll 定向
 *       SCAN+UNLINK（即使意外写入也可清）。</li>
 *   <li><b>③为什么可以这样测</b>：编译期拒绝是 Redis 官方语义事实
 *       （load 失败直接返回错误，任何 redis.call 都没发生）；新键不存在
 *       + 预写值不变的双重实证排除"执行到一半出错"的另一种可能；
 *       返回值与数据状态分开断言才是完整实证；与运行时错误对照阅读
 *       钉死两种失败形态的处置边界。</li>
 * </ul>
 */
class SyntaxErrorDemoTest extends AbstractEmbeddedRedisTest {

    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    /** 反例主角：故意含语法错误的脚本（编译期错误教材） */
    private final SyntaxErrorDemo demo;

    /** 字符串模板：预写键值/断言键存在性（Redis 端事实） */
    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 27-16】构造器注入：显式 @Autowired（测试构造器默认不自动装配） */
    @Autowired
    SyntaxErrorDemoTest(SyntaxErrorDemo demo, StringRedisTemplate stringRedisTemplate) {
        this.demo = demo;
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 27-16】编译错误全不执行：脚本被拒+键不存在，两个事实都必须成立。
     *
     * <p>语法点："抛了异常"不等于"没写数据"——必须再查 hasKey 才是零污染的
     * 完整实证。脚本第一行 SET 完全合法，但 Lua 语法检查在第二行（if 未闭合）
     * 失败，整个脚本编译被拒，任何 redis.call 都没发生。
     */
    @Test
    void brokenScriptRejectedAndNothingExecuted() {
        String key = CLEANUP.keyPrefix() + "syntax:clean";

        SyntaxErrorDemo.Outcome outcome = demo.demonstrate(key);

        assertThat(outcome.isRejected())
                .as("语法错误脚本必须在编译阶段被拒（客户端收到异常）").isTrue();
        assertThat(outcome.isKeyExists())
                .as("第一行合法 SET 也从未执行：键必须不存在（全不执行实证）").isFalse();
    }

    /**
     * 【文章 27-16】已有键零影响：预写值在坏脚本执行后原样保留。
     *
     * <p>语法点：若脚本"执行到一半出错"，第一行 SET 会覆盖预写值——
     * 值保持不变证明编译错误发生在任何命令之前，与运行时错误
     * （RuntimeErrorDemo：已执行的写不回滚）的边界截然不同。
     */
    @Test
    void preExistingValueUntouchedByBrokenScript() {
        String key = CLEANUP.keyPrefix() + "syntax:preexisting";
        stringRedisTemplate.opsForValue().set(key, "original-value");

        SyntaxErrorDemo.Outcome outcome = demo.demonstrate(key);

        assertThat(outcome.isRejected()).isTrue();
        assertThat(outcome.isKeyExists()).as("预写键当然存在").isTrue();
        assertThat(stringRedisTemplate.opsForValue().get(key))
                .as("坏脚本不得改动已有值（编译错误=零命令执行）")
                .isEqualTo("original-value");
    }

    /** 【文章 27-16】类级清场：SCAN 本 runId 前缀 + UNLINK 批删 */
    @AfterAll
    static void cleanupKeys() {
        CLEANUP.cleanup();
    }
}