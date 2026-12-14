package com.example.gavel.demo.transaction;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 【文章 27-12】【文章 27-16】【文章 29-8】反例 Demo：Lua 运行时错误——已执行的命令不回滚，脏数据留在服务端。
 * （对照：SyntaxErrorDemo 编译期错误"全不执行"；Lua 原子性=不被插队，≠事务回滚）
 *
 * <p>═══ 类头四问 ═══
 *
 * <p><b>① 为什么用它（不用会怎样）</b>：本类是<b>刻意保留的反例</b>，
 * 讲清 Lua 原子性最容易被误解的边界：<b>原子性只保证"不被插队"，
 * 不保证"失败回滚"</b>。脚本执行到第 N 行出错时，前 N-1 行的写命令
 * 已经生效且不会撤销——Redis 没有 Lua 回滚机制。不懂这条边界的人
 * 会把"脚本抛异常"当成"什么都没发生"，漏掉脏数据：本 Demo 里
 * SET 已把毒值写进键，INCR 才报错，键里的毒值永久残留（直到 TTL/人工清理），
 * 后续所有读这个键的业务全部中毒。生产脚本必须"先校验后写入"
 * （把所有可能失败的判断放在任何写命令之前），或写入后用补偿逻辑兜底。
 *
 * <p><b>② 利用 Redis 的什么性质</b>：
 * <ul>
 *   <li><b>脚本逐行即时生效</b>：redis.call 的写命令执行一条生效一条，
 *       服务端不会为脚本维护 undo log——错误发生时已生效的写无法撤销；</li>
 *   <li><b>错误中断后续执行</b>：运行时错误让脚本立即终止（后续行不执行），
 *       错误作为 EVAL 回复返回——"中断"与"回滚"是两回事，
 *       中断只停未来，不撤过去；</li>
 *   <li><b>不被插队</b>（原子性的真实含义）：脚本执行期间其他客户端
 *       的命令排队等待——脏数据不会被并发进一步搅乱，但脏数据本身存在。</li>
 * </ul>
 *
 * <p><b>③ 怎么实现</b>：POISON_SCRIPT 第一行 SET 写入非数字毒值（合法命令，
 * 立即生效），第二行 INCR 同键（要求整数值，毒值触发运行时错误）。
 * demonstrate 捕获异常后 GET 读回——毒值仍在键里，实证"不回滚"。
 *
 * <p><b>④ 同等或更优替代（只列同等或更好，附边界）</b>：
 * <ul>
 *   <li><b>先校验后写入的脚本纪律（更优，正例写法）</b>：所有可能失败的
 *       判断（tonumber 解析/类型检查/余量比较）放在任何写命令之前，
 *       校验全过才开始写——AtomicStockService 的 check-and-decr 即此结构
 *       （先 GET+比较，最后才 DECRBY），从编排上消灭"写了一半出错"；</li>
 *   <li><b>DB 事务（回滚能力更优）</b>：需要"失败全撤销"语义时用 DB 事务
 *       （ACID 的 A 由 undo log 保证），Redis 不提供等价能力——
 *       这正是"钱/货最终防线在 DB"的又一层理由（BidService 锁内事务即此分层）；</li>
 *   <li><b>Redis 7+ Function（工程化更优）</b>：FUNCTION LOAD 持久化脚本+
 *       库级管理，错误处理纪律相同（仍无回滚），但脚本治理更完备。</li>
 * </ul>
 *
 * <p>═══ Lua 脚本逐行讲解（语法+作用+不这么写的后果） ═══
 * 脚本拼接处每行 Lua 配注释；脚本文本保持纯净。本脚本<b>故意</b>制造
 * 运行时错误——它是反例教材，严禁复制进任何生产路径。
 *
 * <p>语法机制：INCR 要求键值是整数文本，非数字值触发
 * "value is not an integer or out of range" 运行时错误（编译期完全合法，
 * 错误只在执行到该行时暴露——与 SyntaxErrorDemo 的失败时机截然不同）。
 * 毒值键无 TTL，测试必须显式清理（TestKeyCleanup 前缀键 SCAN 可扫到）。
 */
@Component
public class RuntimeErrorDemo {

    /** 毒值：非数字文本——SET 合法写入，INCR 解析失败触发运行时错误 */
    private static final String POISON_VALUE = "poison-not-a-number";

    /**
     * 【文章 27-12】【文章 27-16】【文章 29-8】故意制造运行时错误的脚本。
     * KEYS[1]=演示键；ARGV[1]=毒值（非数字文本）。
     */
    private static final DefaultRedisScript<Long> POISON_SCRIPT;

    static {
        POISON_SCRIPT = new DefaultRedisScript<>();
        POISON_SCRIPT.setScriptText(
                // 第 1 行：SET 写入毒值——语法与命令都合法，立即生效。
                // 这一行就是"已执行不回滚"的实证载体：第 2 行报错后它仍在
                "redis.call('SET', KEYS[1], ARGV[1])\n"
                // 第 2 行：病灶——INCR 要求整数文本，毒值触发运行时错误，
                // 脚本在此中断。第 1 行的 SET 不会撤销（Redis 无 undo log）。
                // 不这么写（先 tonumber 校验再 SET）：错误会在写入前暴露，
                // 键零污染——那正是正例纪律，本反例刻意反着写来实证边界
                + "return redis.call('INCR', KEYS[1])");
        POISON_SCRIPT.setResultType(Long.class);
    }

    /** 唯一依赖：字符串模板（执行毒脚本+读回残留值） */
    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 27-16】构造器注入：final 不可变 */
    public RuntimeErrorDemo(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 27-16】反例实测结果：脚本失败+脏数据残留两个事实。
     * failed=true（运行时错误被捕获）；valueAfter=毒值（第一行 SET 已生效，不回滚实证）。
     */
    public static class Outcome {

        /** 脚本执行失败（客户端收到异常）：true=运行时错误实证 */
        private final boolean failed;

        /** 失败后键里的值：==毒值 即"已执行不回滚"实证；null 才是零污染 */
        private final String valueAfter;

        /** 【文章 27-16】全参构造：事实一次给齐，只读 */
        public Outcome(boolean failed, String valueAfter) {
            this.failed = failed;
            this.valueAfter = valueAfter;
        }

        /** 【文章 27-16】脚本失败事实访问器（断言 true） */
        public boolean isFailed() {
            return failed;
        }

        /** 【文章 27-16】残留值访问器（断言==毒值，绝非 null） */
        public String getValueAfter() {
            return valueAfter;
        }
    }

    /**
     * 【文章 27-16】反例主方法：执行运行时错误脚本，实证"已执行的写不回滚"。
     *
     * <p>业务作用（反例演示）：讲清 Lua 失败形态的第二种——运行时错误
     * 中断后续执行但保留已生效的写。生产处置：要么脚本编排"先校验后写入"
     * 从根上避免，要么失败后补偿清理/以 DB 事实源重建。把异常当"没发生"
     * 是脏数据事故的起点。
     *
     * <p>语法机制：捕获 RuntimeException 后必须 GET 读回实际值——
     * "抛了异常"与"数据状态"是两个独立事实，教材的说服力全在读回值上。
     * 毒值键无 TTL 永久残留，测试清理必须覆盖（前缀键 SCAN+UNLINK）。
     *
     * @param key 演示键（测试用 TestKeyCleanup 前缀键）
     * @return 两个断言事实（测试断言 failed=true、valueAfter==毒值）
     */
    public Outcome demonstrate(String key) {
        boolean failed = false;
        try {
            stringRedisTemplate.execute(POISON_SCRIPT, List.of(key), POISON_VALUE);
        } catch (RuntimeException e) {
            // 运行时错误：INCR 解析毒值失败，脚本中断——但 SET 已生效
            failed = true;
        }
        // 不回滚实证：毒值仍在键里（若 Redis 有回滚机制，这里应是 null）
        String valueAfter = stringRedisTemplate.opsForValue().get(key);
        return new Outcome(failed, valueAfter);
    }
}