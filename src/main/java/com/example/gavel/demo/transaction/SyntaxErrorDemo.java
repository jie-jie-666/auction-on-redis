package com.example.gavel.demo.transaction;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 【文章 27-12】【文章 27-16】【文章 29-8】反例 Demo：Lua 编译期错误——整个脚本被拒，一条命令都不执行。
 * （对照：RuntimeErrorDemo 的运行时错误"已执行不回滚"；MULTI 入队错误的"全不执行"同构）
 *
 * <p>═══ 类头四问 ═══
 *
 * <p><b>① 为什么用它（不用会怎样）</b>：本类是<b>刻意保留的反例</b>，
 * 用于讲清 Lua 原子性的第一层边界：<b>编译期错误=全不执行</b>。
 * Redis 执行 EVAL 时先把整段脚本交给 Lua 解释器编译（load），编译失败
 * 直接返回错误——脚本里哪怕第一行是合法的 SET，也一条都不会执行。
 * 不懂这条边界的人会误以为"脚本执行到一半出错，前面的命令可能已生效"，
 * 对编译错误做多余的补偿清理；或反过来，把运行时错误也当成"全不执行"
 * 而漏掉脏数据排查（那才是真事故，见 RuntimeErrorDemo）。
 * 本 Demo 用"故意写坏的脚本+键不存在断言"把边界实证出来。
 *
 * <p><b>② 利用 Redis 的什么性质</b>：
 * <ul>
 *   <li><b>EVAL 先编译后执行</b>：脚本文本先经 Lua 语法检查，编译错误
 *       在任何 redis.call 发生之前就被拒绝——服务端状态零污染；</li>
 *   <li><b>错误即命令失败</b>：编译错误作为 EVAL 命令的错误回复返回，
 *       客户端收到异常（Spring 翻译为 DataAccessException 族），
 *       与"脚本执行成功返回 nil"是两种完全不同的失败形态。</li>
 * </ul>
 *
 * <p><b>③ 怎么实现</b>：BROKEN_SCRIPT 第一行是合法 SET，第二行是未闭合的
 * if（语法错误）——整体编译失败。demonstrate 执行它并捕获异常，
 * 随后 hasKey 断言键不存在：第一行 SET 从未执行，实证"全不执行"。
 *
 * <p><b>④ 同等或更优替代（只列同等或更好，附边界）</b>：
 * <ul>
 *   <li><b>MULTI 入队校验（同等语义的原生路线）</b>：命令入队时即做
 *       语法/命令名检查，入队错误导致 EXEC 整体拒绝执行——与 Lua 编译期
 *       错误同构的"全不执行"；但 MULTI 无法表达条件分支，复杂原子逻辑
 *       仍须 Lua；</li>
 *   <li><b>SCRIPT LOAD 预编译（工程纪律更优）</b>：上线前 SCRIPT LOAD
 *       验证脚本可编译，把编译错误拦在部署期而非运行期——生产脚本
 *       必须经过测试覆盖（本 Demo 的测试即此纪律的示范）。</li>
 * </ul>
 *
 * <p>═══ Lua 脚本逐行讲解（语法+作用+不这么写的后果） ═══
 * 脚本拼接处每行 Lua 配注释；脚本文本保持纯净。本脚本<b>故意</b>含
 * 语法错误——它是反例教材，不是可运行脚本，严禁复制进任何生产路径。
 *
 * <p>语法机制：DefaultRedisScript&lt;Long&gt; 常量；execute 抛出的异常
 * 是 RuntimeException 族（Lettuce 的编译错误经 Spring 异常翻译），
 * 捕获 RuntimeException 即可覆盖；hasKey 返回 Boolean 用 TRUE.equals
 * null 安全判定。键用 TestKeyCleanup 前缀，即使意外写入也可定向清理。
 */
@Component
public class SyntaxErrorDemo {

    /**
     * 【文章 27-12】【文章 27-16】【文章 29-8】故意写坏的脚本（编译期错误教材）。
     * KEYS[1]=演示键；ARGV[1]=期望写入的值（实际永远不会写入）。
     */
    private static final DefaultRedisScript<Long> BROKEN_SCRIPT;

    static {
        BROKEN_SCRIPT = new DefaultRedisScript<>();
        BROKEN_SCRIPT.setScriptText(
                // 第 1 行：合法的 SET——若脚本能执行，键会被写入。
                // 但编译失败时这行同样不执行（实证点：键不存在）
                "redis.call('SET', KEYS[1], ARGV[1])\n"
                // 第 2 行：病灶——if 开了头却没有 then 主体与 end 闭合，
                // Lua 语法检查在此失败，整个脚本编译被拒。
                // 不这么写（语法正确但逻辑错）：那就变成运行时错误教材了，
                // 边界完全不同（见 RuntimeErrorDemo：已执行的命令不回滚）
                + "if true then\n");
        BROKEN_SCRIPT.setResultType(Long.class);
    }

    /** 唯一依赖：字符串模板（执行坏脚本+断言键不存在） */
    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 27-16】构造器注入：final 不可变 */
    public SyntaxErrorDemo(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 27-16】反例实测结果：编译错误被拒+服务端零污染两个事实。
     * rejected=true（异常被捕获，脚本被拒）；keyExists=false（第一行 SET 也没执行）。
     */
    public static class Outcome {

        /** 脚本执行被拒（客户端收到异常）：true=编译错误实证 */
        private final boolean rejected;

        /** 演示键是否存在：false=全不执行实证（服务端状态零污染） */
        private final boolean keyExists;

        /** 【文章 27-16】全参构造：事实一次给齐，只读 */
        public Outcome(boolean rejected, boolean keyExists) {
            this.rejected = rejected;
            this.keyExists = keyExists;
        }

        /** 【文章 27-16】脚本被拒事实访问器（断言 true） */
        public boolean isRejected() {
            return rejected;
        }

        /** 【文章 27-16】键存在事实访问器（断言 false） */
        public boolean isKeyExists() {
            return keyExists;
        }
    }

    /**
     * 【文章 27-16】反例主方法：执行编译错误脚本，实证"全不执行、零污染"。
     *
     * <p>业务作用（反例演示）：讲清 Lua 失败形态的第一种——编译期错误
     * 在任何命令执行前被拒，无需任何补偿清理。与 RuntimeErrorDemo 对照
     * 阅读：两种失败的处置方式截然不同，混淆它们是生产事故的温床。
     *
     * <p>语法机制：execute 内部先尝试 EVALSHA（脚本 SHA 已缓存时），
     * NOSCRIPT 回退 EVAL——无论哪条路径，编译错误都在服务端 load 阶段
     * 被拒，异常经 Spring 翻译后抛出。捕获后必须再查 hasKey：
     * "抛了异常"不等于"没写数据"，键不存在才是零污染的完整实证。
     *
     * @param key 演示键（测试用 TestKeyCleanup 前缀键）
     * @return 两个断言事实（测试断言 rejected=true、keyExists=false）
     */
    public Outcome demonstrate(String key) {
        boolean rejected = false;
        try {
            stringRedisTemplate.execute(BROKEN_SCRIPT, List.of(key), "should-not-be-written");
        } catch (RuntimeException e) {
            // 编译错误：服务端 load 阶段拒绝，异常是预期教材结果
            rejected = true;
        }
        // 零污染实证：第一行合法 SET 也从未执行，键不存在
        boolean keyExists = Boolean.TRUE.equals(stringRedisTemplate.hasKey(key));
        return new Outcome(rejected, keyExists);
    }
}