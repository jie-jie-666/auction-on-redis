package com.example.gavel.demo.structure;

import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.RequiresRedisVersion;
import com.example.gavel.support.TestKeyCleanup;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【文章 27-9】【复杂】Redis70Demo 镜像测试：7.0 新命令族守卫实证。
 *
 * <p>验证什么（全部 ≥7.0 守卫，内嵌 5.0.14 自动 skip）：
 * <ol>
 *   <li>SINTERCARD 交集基数 + LIMIT 短路（数到上限即停）；</li>
 *   <li>LMPOP 多队列按声明顺序选第一个非空弹出（多优先级消费），
 *       全空回空列表（正常分支）；</li>
 *   <li>ZMPOP MIN 弹最低分（延时队列到点任务形态）；</li>
 *   <li>EXPIRETIME 过期绝对时间戳（对照 TTL 剩余秒数）；</li>
 *   <li>FUNCTION LOAD REPLACE → FCALL 回显 → FUNCTION DELETE
 *       全链路；★函数库是全局对象非键，SCAN 清不掉，
 *       测试 finally 必须显式 deleteFunction（残留污染下一轮）。</li>
 * </ol>
 *
 * <p>守卫标方法级（ExecutionCondition 求值早于容器 refresh）；
 * 每测试独立子前缀键；@AfterAll SCAN+UNLINK 清键；函数库清场
 * 由 FUNCTION 测试的 finally 保证（静态 @AfterAll 拿不到实例，
 * finally 是方法级清场的正确位置）。
 *
 * <p>【复杂】复杂点：①FUNCTION 函数库是全局对象非键——
 * SCAN 清不掉，测试 finally 必须显式 deleteFunction（残留会
 * 污染云端下一轮测试）；静态 @AfterAll 拿不到实例，finally
 * 是方法级清场的正确位置（断言失败也会执行）；②REPLACE
 * 幂等装载——共享实例重复跑测试不报"库已存在"；③EXPIRETIME
 * 时间容差——expireTime ≈ now+100（±5s），容差窗口覆盖 SET
 * 与查询之间的命令耗时非掩盖；④方法级守卫 ≥7.0（类级守卫
 * 求值早于容器 refresh 会误探坐标整类误 skip）。读者需注意：
 * 函数库持久化进 RDB/AOF 随主从复制（对照 EVAL 脚本缓存
 * 易失），重启/故障转移后仍在——这正是清场必须显式删除的
 * 根因；LMPOP/ZMPOP 的"选队列+弹出"原子性是 7.0 官方语义
 * （7.0 前要 Lua 模拟）。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：7.0 新命令族，对应多优先级消费/延时
 *       队列/审计对账/服务端函数沉淀：SINTERCARD 交集基数 +
 *       LIMIT 短路；LMPOP 按声明顺序选第一个非空弹出；ZMPOP
 *       MIN 弹最低分；EXPIRETIME 绝对时间戳；FUNCTION LOAD
 *       REPLACE → FCALL → DELETE 全链路。</li>
 *   <li><b>②怎么测</b>：真实 Redis + 容器 demo；确定性精确断言
 *       （交集基数 2/LIMIT 1 短路/弹出保序/全空空列表正常分支/
 *       -1与-2契约）；EXPIRETIME ±5s 容差；FUNCTION try-finally
 *       deleteFunction 断言删除成功；方法级守卫 ≥7.0（内嵌
 *       5.0.14 自动 skip，云 8.2.13 真跑）；标准 runId 清键 +
 *       函数库 finally 清场；超时预算基类继承。</li>
 *   <li><b>③为什么可以这样测</b>：函数库全局非键是 Redis 对象
 *       模型事实，SCAN 清场边界决定 finally 纪律（残留污染
 *       下一轮是真实风险非假想）；±5s 是命令耗时容差（SET
 *       与查询非原子），-1/-2 是确定性契约可精确断言；
 *       版本门槛的意义：7.0 前多队列原子弹出要 Lua 模拟，
 *       原生单命令中间不被插队。</li>
 * </ul>
 */
class Redis70DemoTest extends AbstractEmbeddedRedisTest {

    /** 本类专属清场器 */
    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    /** 被测演示：手动实例化（纯 POJO，键由调用方给定） */
    private final Redis70Demo demo;

    /** 字符串模板：播种/终态直读 */
    private final StringRedisTemplate redis;

    /** 【文章 27-9】构造器注入（测试构造器必须显式 @Autowired） */
    @Autowired
    Redis70DemoTest(StringRedisTemplate redis) {
        this.redis = redis;
        this.demo = new Redis70Demo(redis);
    }

    /**
     * 【文章 27-9】SINTERCARD：交集基数 + LIMIT 短路。
     * 业务：共同关注数量展示——只数个数不拉成员（对照 SINTER
     * 拉全量再 size）；LIMIT n 数到 n 即停（"至少 n 个共同点"判定）。
     * 语法点：SINTERCARD numkeys key... [LIMIT n]，LIMIT 0=不限制。
     */
    @Test
    @RequiresRedisVersion("7.0")
    void sintercardCountsIntersectionWithLimitShortCircuit() {
        String a = CLEANUP.keyPrefix() + "card:a";
        String b = CLEANUP.keyPrefix() + "card:b";
        demo.seedSet(a, "x", "y", "z");
        demo.seedSet(b, "y", "z", "w");

        assertThat(demo.sintercard(0, a, b)).isEqualTo(2L); // 交集 {y,z}
        assertThat(demo.sintercard(1, a, b)).isEqualTo(1L); // LIMIT 1 短路
    }

    /**
     * 【文章 27-9】LMPOP：多优先级队列原子弹出。
     * 业务：先弹高优先级队列，空则次之——7.0 前要 Lua 模拟，
     * 原生一条命令原子完成"选队列+弹出"（中间不被插队）。
     * 语法点：LMPOP numkeys key... LEFT [COUNT n] → [命中键, [元素]]；
     * 按声明顺序选第一个非空；全空 nil → 空列表（正常分支）。
     * 播种 leftPushAll(a,b,c) 后左端是 c（LPUSH 逐个左进）。
     */
    @Test
    @RequiresRedisVersion("7.0")
    void lmpopPicksFirstNonEmptyQueueInDeclaredOrder() {
        String high = CLEANUP.keyPrefix() + "pop:high";
        String low = CLEANUP.keyPrefix() + "pop:low";
        demo.seedList(low, "l1", "l2");
        demo.seedList(high, "h1", "h2", "h3");

        // 声明顺序 high 在前：先弹 high 左端 2 个（h3,h2）
        assertThat(demo.lmpopLeft(2, high, low)).containsExactly("h3", "h2");
        // high 剩 h1，再弹 5 个只拿到 h1（COUNT 是上限非精确）
        assertThat(demo.lmpopLeft(5, high, low)).containsExactly("h1");
        // high 空了：轮到 low（l2,l1）
        assertThat(demo.lmpopLeft(5, high, low)).containsExactly("l2", "l1");
        // 全空：空列表正常分支
        assertThat(demo.lmpopLeft(5, high, low)).isEmpty();
    }

    /**
     * 【文章 27-9】ZMPOP MIN：多榜弹最低分。
     * 业务：延时队列到点任务形态（score=到期时间，MIN 弹最先到点）；
     * MAX 对称是排行榜 Top 收割。
     * 语法点：ZMPOP numkeys key... MIN [COUNT n] →
     * [命中键, [[member,score],...]]，解析成保序 member→score 映射。
     */
    @Test
    @RequiresRedisVersion("7.0")
    void zmpopMinPopsLowestScoresAcrossQueues() {
        String a = CLEANUP.keyPrefix() + "zpop:a";
        String b = CLEANUP.keyPrefix() + "zpop:b";
        demo.seedZset(a, "task1", 100.0);
        demo.seedZset(a, "task2", 200.0);
        demo.seedZset(b, "task3", 50.0);

        // 声明顺序 a 在前且非空：弹 a 的最低分 2 个
        Map<String, Double> popped = demo.zmpopMin(2, a, b);
        assertThat(popped).containsExactly(
                Map.entry("task1", 100.0), Map.entry("task2", 200.0));
        // a 空了：轮到 b
        assertThat(demo.zmpopMin(2, a, b)).containsExactly(Map.entry("task3", 50.0));
        assertThat(demo.zmpopMin(2, a, b)).isEmpty();
    }

    /**
     * 【文章 27-9】EXPIRETIME：过期绝对时间戳（秒）。
     * 业务：审计/对账要"具体几点过期"——TTL 只给剩余秒数，
     * EXPIRETIME 直接给 epoch（-1 无 TTL / -2 键不存在）。
     * 手法：SET EX 100 后断言 expireTime ≈ now+100（±5s 容差）。
     */
    @Test
    @RequiresRedisVersion("7.0")
    void expireTimeReturnsAbsoluteEpochSeconds() {
        String key = CLEANUP.keyPrefix() + "exptime:k";
        String plain = CLEANUP.keyPrefix() + "exptime:plain";
        redis.opsForValue().set(key, "v", Duration.ofSeconds(100));
        redis.opsForValue().set(plain, "v");

        long now = Instant.now().getEpochSecond();
        assertThat(demo.expireTime(key)).isBetween(now + 95, now + 105);
        assertThat(demo.expireTime(plain)).isEqualTo(-1L);
        assertThat(demo.expireTime(CLEANUP.keyPrefix() + "exptime:ghost")).isEqualTo(-2L);
    }

    /**
     * 【文章 27-9】FUNCTION 全链路：LOAD REPLACE → FCALL → DELETE。
     * 业务：复杂原子逻辑沉淀为服务端函数库——持久化进 RDB/AOF
     * 随主从复制（对照 EVAL 脚本缓存易失），重启/故障转移后仍在。
     * 语法点：代码首行 "#!lua name=库名" 引擎声明 +
     * redis.register_function 注册；FCALL 函数名 numkeys arg...
     * 按名调用不需客户端缓存 SHA；REPLACE 幂等装载（共享实例
     * 重复跑测试不报"库已存在"）。
     * ★清场纪律：函数库全局非键，finally 显式 deleteFunction，
     * 断言删除成功（+OK）——残留会污染云端下一轮测试。
     */
    @Test
    @RequiresRedisVersion("7.0")
    void functionLoadCallDeleteLifecycle() {
        try {
            assertThat(demo.loadFunction()).isEqualTo(Redis70Demo.LIBRARY_NAME);
            // REPLACE 幂等：重复装载不报错
            assertThat(demo.loadFunction()).isEqualTo(Redis70Demo.LIBRARY_NAME);
            assertThat(demo.callFunction("echo-payload")).isEqualTo("echo-payload");
        } finally {
            assertThat(demo.deleteFunction()).isTrue();
        }
    }

    /**
     * 【文章 27-16】类级清场：键 SCAN MATCH 本类 runId 前缀 → UNLINK。
     * 函数库不在键空间（SCAN 扫不到），其清场由
     * functionLoadCallDeleteLifecycle 的 finally deleteFunction 保证
     * ——断言失败也会执行 finally，残留不会发生。
     */
    @AfterAll
    static void cleanupKeys() {
        CLEANUP.cleanup();
    }
}