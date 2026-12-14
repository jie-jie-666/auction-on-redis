package com.example.gavel.demo.structure;

import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.RequiresRedisVersion;
import com.example.gavel.support.TestKeyCleanup;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【文章 27-9】【复杂】Redis82Demo 镜像测试：XACKDEL/XDELEX 守卫实证。
 *
 * <p>验证什么（全部 ≥8.2 守卫，内嵌 5.0.14 自动 skip）：
 * <ol>
 *   <li>XACKDEL 单消费组场景：确认+删除一条命令完成——PEL 清零、
 *       流长度归零（对照 8.2 前 XACK+XDEL 两条命令）；</li>
 *   <li>★引用计数安全：两个消费组都持有 PEL 引用时，先确认的组
 *       XACKDEL 回 2（确认但因他组引用未删），XDELEX 默认策略回 2
 *       （有引用不删）；最后一个组确认才真删（回 1）——
 *       裸 XDEL 会让其他组 PEL 出现悬空引用，这是 8.2 的核心升级；</li>
 *   <li>状态码语义：-1=PEL 无此 id / 无此条目（正常分支不报错）。</li>
 * </ol>
 *
 * <p>业务价值：成交流高吞吐回收——只 XACK 不删消息体无限堆积吃内存；
 * XACKDEL 逐条精确回收且引用安全，与 XADD MAXLEN 总量修剪互补。
 *
 * <p>守卫标方法级；每测试独立子前缀键；@AfterAll SCAN+UNLINK。
 *
 * <p>【复杂】复杂点：①崩溃消费者等效模拟——XREADGROUP ">"
 * 读走不 ack 制造 PEL 滞留（模拟消费者收到后未确认即崩溃
 * 的场景），pendingCount=1 与 XLEN=1 双证"消息体仍在流里"；
 * ②多组引用计数状态机——两个消费组各持 PEL 引用，确认顺序
 * 决定删除时机：g1 先 ackDel → 2（确认但他组引用未删），
 * g2 最后 → 1（最后一个引用清除真删），-1=无此 id 正常分支；
 * ③悬空引用安全边界——XDELEX 默认 KEEPREF 会照删留悬空
 * 引用（他组 PEL 指向已删条目、历史读不到），显式 ACKED
 * 策略才是安全边界（冻结语法 XACKDEL key group IDS numids
 * id...）。读者需注意：引用安全必须显式传策略——这是 8.2
 * 的核心升级（8.2 前 XACK+XDEL 两条命令，裸 XDEL 会让其他
 * 组 PEL 悬空）；状态码 1/2/-1 是确定性契约，顺序断言即可
 * 完整实证引用计数语义。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：XACKDEL/XDELEX 确认+删除与引用计数
 *       安全，对应成交流高吞吐回收：单组确认+删除一条命令
 *       （PEL 清零流长度归零）；多组引用时最后一个确认才
 *       真删；状态码语义（-1 正常分支）。</li>
 *   <li><b>②怎么测</b>：真实 Redis + 容器 demo；读走不 ack 制造
 *       PEL 滞留（崩溃消费者等效模拟）；两组各自 XREADGROUP
 *       ">" 独立投递游标；状态码 1/2/-1 与 pendingCount/XLEN
 *       双重断言；XDELEX 显式 ACKED 策略对照；方法级守卫
 *       ≥8.2（内嵌 5.0.14 自动 skip，云 8.2.13 真跑）；标准
 *       runId 清场；超时预算基类继承。</li>
 *   <li><b>③为什么可以这样测</b>：引用计数是确定性状态机
 *       （每消费组 PEL 存引用，所有组确认才真删），顺序确认
 *       即可完整实证无需并发；读走不 ack 是崩溃场景的等效
 *       模拟（PEL 滞留终态与真实崩溃一致，官方语义保证）；
 *       悬空引用事故是裸 XDEL 的真实风险（他组 PEL 指向已删
 *       条目），ACKED 策略断言钉死安全边界。</li>
 * </ul>
 */
class Redis82DemoTest extends AbstractEmbeddedRedisTest {

    /** 本类专属清场器 */
    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    /** 被测演示：手动实例化（纯 POJO，键由调用方给定） */
    private final Redis82Demo demo;

    /** 【文章 27-9】构造器注入（测试构造器必须显式 @Autowired） */
    @Autowired
    Redis82DemoTest(StringRedisTemplate redis) {
        this.demo = new Redis82Demo(redis);
    }

    /**
     * 【文章 27-9】XACKDEL：单组确认+删除一条命令。
     * 业务：成交流单消费组（结算服务）消费完即回收——8.2 前要
     * XACK（清 PEL）+XDEL（删消息体）两条，现在一条原子完成。
     * 语法点：★冻结语法 XACKDEL key group IDS numids id...；
     * 回复逐 id 状态码数组：1=确认且删除。前置：XREADGROUP ">"
     * 读走不 ack 制造 PEL 滞留（模拟崩溃消费者），pendingCount=1；
     * ackDel 后 PEL=0、XLEN=0；对已不在 PEL 的 id 再 ackDel 回 -1。
     */
    @Test
    @RequiresRedisVersion("8.2")
    void xackdelConfirmsAndDeletesWhenLastReference() {
        String key = CLEANUP.keyPrefix() + "xackdel:single";
        demo.createGroup(key, "g1");
        String id = demo.addEntry(key, "orderNo", "GV1001");
        assertThat(id).isNotNull();

        // 读走不确认：PEL 滞留 1 条，消息体仍在流里
        assertThat(demo.consumeWithoutAck(key, "g1", "c1")).isEqualTo(id);
        assertThat(demo.pendingCount(key, "g1")).isEqualTo(1L);
        assertThat(demo.xlen(key)).isEqualTo(1L);

        // 确认+删除：状态码 1，PEL 与流同时清空
        assertThat(demo.ackDel(key, "g1", id)).isEqualTo(1L);
        assertThat(demo.pendingCount(key, "g1")).isZero();
        assertThat(demo.xlen(key)).isZero();

        // PEL 已无此 id：-1 正常分支
        assertThat(demo.ackDel(key, "g1", id)).isEqualTo(-1L);
    }

    /**
     * 【文章 27-9】★引用计数安全：他组仍引用时绝不真删。
     * 业务：成交流同时被结算组与审计组消费——结算组先确认完，
     * 消息体必须留给审计组（裸 XDEL 会造成审计组 PEL 悬空引用、
     * 历史读不到）。XACKDEL 利用"每消费组 PEL 存引用"的结构，
     * 所有组都确认了才真删。
     * 语法点：两组各自 XREADGROUP ">"（每组独立投递游标，同一条
     * 消息两组都收到）；g1 先 ackDel → 2（确认但他组引用未删），
     * g1 PEL=0 但 XLEN 仍 1；XDELEX 显式 ACKED 策略 → 2（有引用
     * 不删，官方语法 XDELEX key [KEEPREF|DELREF|ACKED] IDS numids
     * id...，默认 KEEPREF 会照删留悬空引用）；g2 ackDel → 1
     * （最后一个引用清除，真删）XLEN=0；条目已删再 XDELEX → -1。
     */
    @Test
    @RequiresRedisVersion("8.2")
    void xackdelAndXdelExRespectOtherGroupReferences() {
        String key = CLEANUP.keyPrefix() + "xackdel:multi";
        demo.createGroup(key, "g1");
        demo.createGroup(key, "g2");
        String id = demo.addEntry(key, "orderNo", "GV1002");

        // 两个组各自读走不确认：同一消息两份 PEL 引用
        assertThat(demo.consumeWithoutAck(key, "g1", "c1")).isEqualTo(id);
        assertThat(demo.consumeWithoutAck(key, "g2", "c2")).isEqualTo(id);

        // g1 先确认：2=确认但因 g2 仍引用未删；消息体保留
        assertThat(demo.ackDel(key, "g1", id)).isEqualTo(2L);
        assertThat(demo.pendingCount(key, "g1")).isZero();
        assertThat(demo.pendingCount(key, "g2")).isEqualTo(1L);
        assertThat(demo.xlen(key)).isEqualTo(1L);

        // XDELEX 显式 ACKED：有 PEL 引用不删（2），对照裸 XDEL 的悬空事故
        // （默认 KEEPREF 会照删——引用安全必须显式传策略，见 demo javadoc）
        assertThat(demo.xdelEx(key, id)).isEqualTo(2L);
        assertThat(demo.xlen(key)).isEqualTo(1L);

        // g2 确认：最后一个引用清除 → 1=真删
        assertThat(demo.ackDel(key, "g2", id)).isEqualTo(1L);
        assertThat(demo.xlen(key)).isZero();
        // 条目已不存在：-1 正常分支
        assertThat(demo.xdelEx(key, id)).isEqualTo(-1L);
    }

    /** 【文章 27-16】类级清场：SCAN MATCH 本类 runId 前缀 → UNLINK，只删自己 */
    @AfterAll
    static void cleanupKeys() {
        CLEANUP.cleanup();
    }
}