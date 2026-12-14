package com.example.gavel.demo.transaction;

import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.TestKeyCleanup;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【文章 27-16】【复杂】RuntimeErrorDemo 镜像测试：Lua 运行时错误——已执行的命令不回滚，脏数据残留。
 *
 * <p>验证什么（与反例主代码注释一一对应）：
 * <ol>
 *   <li>运行时错误实证：SET 毒值（合法命令立即生效）后 INCR 同键解析失败，
 *       脚本中断、客户端收到异常（failed==true）；</li>
 *   <li>不回滚实证：失败后 GET 读回，毒值 "poison-not-a-number" 仍在键里
 *       （valueAfter==毒值，绝非 null）——Redis 无 undo log，
 *       原子性=不被插队，≠事务回滚；</li>
 *   <li>脏数据不自动消失：毒值键无 TTL（-1 永久残留），后续读全部中毒，
 *       必须显式清理/补偿——把异常当"没发生"是脏数据事故的起点。</li>
 * </ol>
 *
 * <p>对照阅读：SyntaxErrorDemo 编译期错误"全不执行、零污染"——两种失败
 * 形态的处置截然不同：编译错误无需补偿，运行时错误必须排查已生效的写。
 *
 * <p>隔离纪律：键全部 TestKeyCleanup 前缀；毒值键是<b>永久键</b>（无 TTL），
 * @AfterAll 的 SCAN+UNLINK 必须覆盖，否则残留毒害后续测试。
 *
 * <p>【复杂】复杂点：①Lua 原子性语义边界——原子性=不被插队，≠事务
 * 回滚：Redis 无 undo log，SET 毒值后 INCR 解析失败只中断未来、不撤
 * 过去（与 SyntaxErrorDemo 编译期错误"全不执行零污染"处置截然不同，
 * 混淆两种失败形态是生产事故温床）；②故意制造运行时错误的毒脚本——
 * 合法命令立即生效后才触发错误，这是"已执行不回滚"的必要构造（错误
 * 必须在写之后）；③永久毒值键清场责任——脚本里 SET 不带过期，错误
 * 中断也不会补 TTL（-1 永久残留），@AfterAll 必须覆盖否则毒害后续
 * 所有运行。读者需注意："抛了异常"与"数据状态"是两个独立事实，
 * 教材说服力全在读回值上；生产处置是脚本编排"先校验后写入"从根上
 * 避免（AtomicStockService 的 check-and-decr 结构），或失败后补偿清理/
 * 以 DB 重建——把异常当"没发生"是脏数据事故的起点。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：Lua 运行时错误的无回滚语义与脏数据残留，对应
 *       Redis 脚本原子性的真实边界：脚本中断客户端收到异常
 *       （failed==true）；已执行的 SET 毒值原样残留（绝非 null）；
 *       毒值键无 TTL 永久残留后续读全部中毒，必须显式清理/补偿。</li>
 *   <li><b>②怎么测</b>：真实 Redis + 容器毒脚本 demo；Outcome 两独立事实
 *       断言（failed + valueAfter==毒值）；getExpire==-1 证永久残留 +
 *       再次 GET 依旧中毒；测试内显式 unlink 后 hasKey false 实证"必须
 *       人工/补偿清理"而非自动恢复；键全 TestKeyCleanup 前缀，
 *       @AfterAll SCAN+UNLINK 覆盖永久毒值键。</li>
 *   <li><b>③为什么可以这样测</b>：无回滚是 Redis 官方语义事实（错误只
 *       中断后续命令），读回毒值是直接证据非推测；返回值与数据状态
 *       分开断言才是完整实证（若只断言异常会漏掉脏数据后果）；
 *       TTL=-1 是确定性命令契约；永久键定向清场是共享实例隔离纪律
 *       的硬要求（残留即事故）。</li>
 * </ul>
 */
class RuntimeErrorDemoTest extends AbstractEmbeddedRedisTest {

    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    /** 反例主角：故意制造运行时错误的毒脚本（SET 后 INCR 毒值） */
    private final RuntimeErrorDemo demo;

    /** 字符串模板：读回残留值/TTL，断言 Redis 端事实 */
    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 27-16】构造器注入：显式 @Autowired（测试构造器默认不自动装配） */
    @Autowired
    RuntimeErrorDemoTest(RuntimeErrorDemo demo, StringRedisTemplate stringRedisTemplate) {
        this.demo = demo;
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 27-16】不回滚实证：脚本失败+毒值残留，两个独立事实都必须成立。
     *
     * <p>语法点："抛了异常"与"数据状态"是两个独立事实——教材的说服力
     * 全在读回值上。若 Redis 有回滚机制，valueAfter 应是 null；实际读回
     * 毒值证明第一行 SET 已生效且不会撤销，错误只中断未来、不撤过去。
     */
    @Test
    void runtimeErrorLeavesPoisonValueBehind() {
        String key = CLEANUP.keyPrefix() + "runtime:poison";

        RuntimeErrorDemo.Outcome outcome = demo.demonstrate(key);

        assertThat(outcome.isFailed())
                .as("INCR 解析毒值必须触发运行时错误（客户端收到异常）").isTrue();
        assertThat(outcome.getValueAfter())
                .as("已执行的 SET 不回滚：毒值必须原样残留（绝非 null）")
                .isEqualTo("poison-not-a-number");
    }

    /**
     * 【文章 27-16】脏数据永久残留：毒值键无 TTL，不会自动消失，后续读全部中毒。
     *
     * <p>语法点：getExpire==-1（键存在但永不过期）——脚本里的 SET 不带过期，
     * 错误中断也不会补 TTL；再次 GET 依旧读回毒值，证明脏数据持续毒害
     * 所有后续业务读。生产处置：脚本编排"先校验后写入"从根上避免
     * （AtomicStockService 的 check-and-decr 结构），或失败后补偿清理/以 DB 重建。
     */
    @Test
    void poisonKeyHasNoTtlAndKeepsPoisoningReads() {
        String key = CLEANUP.keyPrefix() + "runtime:permanent";
        demo.demonstrate(key);

        assertThat(stringRedisTemplate.getExpire(key))
                .as("毒值键无 TTL：-1 永久残留，不会自动消失").isEqualTo(-1L);
        assertThat(stringRedisTemplate.opsForValue().get(key))
                .as("后续读依旧中毒：脏数据持续存在直到显式清理")
                .isEqualTo("poison-not-a-number");

        // 显式清理后键消失——实证"必须人工/补偿清理"而非自动恢复
        assertThat(stringRedisTemplate.unlink(key)).isTrue();
        assertThat(stringRedisTemplate.hasKey(key)).isFalse();
    }

    /** 【文章 27-16】类级清场：SCAN 本 runId 前缀 + UNLINK 批删（永久毒值键必须覆盖） */
    @AfterAll
    static void cleanupKeys() {
        CLEANUP.cleanup();
    }
}