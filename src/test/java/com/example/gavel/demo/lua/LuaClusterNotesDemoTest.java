package com.example.gavel.demo.lua;

import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.TestKeyCleanup;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【文章 29-6】【文章 27-12】【复杂】LuaClusterNotesDemo 的实测：把集群同槽多键转账与效果
 * 复制下"写后非确定性命令"两条约束钉死成可回归的断言。
 *
 * <p>验证什么：同槽转账成功（源扣目标加、返回新余额）、余额不足整体不动（返回 -1）、
 * 写后取随机再写不报错且两键都落值。
 *
 * <p>为什么这样测：集群约束在内嵌单机上无法触发真正的 CROSSSLOT，但"多键经 KEYS 声明 +
 * hash tag 同槽"的脚本形态与"效果复制允许写后随机"的行为都能真实跑通并断言。键名带
 * {gavel} hash tag（集群同槽）且以测试前缀开头（清场可扫到）。
 *
 * <p>接入方式：继承 AbstractEmbeddedRedisTest；构造器显式 @Autowired 注入被测 Demo 与
 * 字符串模板（后者用于预置余额与读回验证）。
 *
 * <p>【复杂】复杂点：①跨部署形态语义边界——集群下多键脚本必须经 KEYS
 * 声明 + hash tag 同槽（{gavel}），否则 CROSSSLOT 拒绝；内嵌单机无法触发
 * 真正的 CROSSSLOT（诚实边界：测的是"多键经 KEYS 声明 + hash tag 同槽"
 * 的脚本形态真实跑通，非集群路由本身）；②效果复制语义——Redis 3.2 起
 * 默认效果复制（复制写命令效果而非脚本本身），写后取随机再写被允许
 * （旧版脚本复制下非确定性命令会报错，跨版本语义差异）；③失败判断
 * 前置——余额不足返回 -1 且一个写命令都没执行（check-before-write
 * 结构，与 AtomicStockService 同构）。读者需注意：键名带 {gavel} hash tag
 * 且以测试前缀开头——集群同槽与清场可扫两个约束同时满足，缺一不可。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：集群同槽多键转账与效果复制下"写后非确定性命令"
 *       两条约束，对应 Lua 脚本的集群部署形态与复制语义：同槽转账成功
 *       （源 100 扣 30 剩 70、目标 0 加 30、返回新余额 70）；余额不足整体
 *       不动（返回 -1）；写后取随机再写不报错且两键都落值。</li>
 *   <li><b>②怎么测</b>：真实 Redis + 容器 demo；预置余额后读回双键断言
 *       （转账守恒/失败零写）；随机返回值区间断言 [1,1000] + 第二键值
 *       等于返回整数的字符串形式（随机性不影响可断言性）；键带 {gavel}
 *       hash tag + 测试前缀，@AfterAll 定向清场。</li>
 *   <li><b>③为什么可以这样测</b>：单机上脚本形态与行为能真实跑通并
 *       断言（KEYS 声明/hash tag 同槽是集群兼容的必要条件，单机验证
 *       形态正确性合法）；CROSSSLOT 无法触发是诚实边界不假装测了集群
 *       路由；效果复制允许写后随机是 Redis 3.2+ 官方语义（内嵌 5.0.14
 *       与云 8.2.13 都满足）；随机值用区间+一致性断言而非精确值，
 *       是性质断言的合法姿势。</li>
 * </ul>
 */
class LuaClusterNotesDemoTest extends AbstractEmbeddedRedisTest {

    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    private final LuaClusterNotesDemo demo;
    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 29-6】【文章 27-12】构造器注入被测 Demo 与字符串模板，@Autowired 必须显式标注。 */
    @Autowired
    LuaClusterNotesDemoTest(LuaClusterNotesDemo demo, StringRedisTemplate stringRedisTemplate) {
        this.demo = demo;
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 29-6】【文章 27-12】同槽转账成功：源 100 扣 30 剩 70、目标 0 加 30 变 30，
     * 返回新余额 70。两键带相同 {gavel} hash tag，集群下会落同一槽。
     */
    @Test
    void moveBetweenSameSlotKeysSucceeds() {
        String from = CLEANUP.keyPrefix() + "{gavel}from";
        String to = CLEANUP.keyPrefix() + "{gavel}to";
        stringRedisTemplate.opsForValue().set(from, "100");
        stringRedisTemplate.opsForValue().set(to, "0");

        assertThat(demo.moveBetweenSameSlotKeys(from, to, 30L)).isEqualTo(70L);
        assertThat(stringRedisTemplate.opsForValue().get(from)).isEqualTo("70");
        assertThat(stringRedisTemplate.opsForValue().get(to)).isEqualTo("30");
    }

    /**
     * 【文章 29-6】【文章 27-12】余额不足整体不动：源 100 转 200 返回 -1，源仍 100、
     * 目标仍 0——失败判断前置，一个写命令都没执行。
     */
    @Test
    void moveInsufficientBalanceChangesNothing() {
        String from = CLEANUP.keyPrefix() + "{gavel}poor-from";
        String to = CLEANUP.keyPrefix() + "{gavel}poor-to";
        stringRedisTemplate.opsForValue().set(from, "100");
        stringRedisTemplate.opsForValue().set(to, "0");

        assertThat(demo.moveBetweenSameSlotKeys(from, to, 200L)).isEqualTo(-1L);
        assertThat(stringRedisTemplate.opsForValue().get(from)).isEqualTo("100");
        assertThat(stringRedisTemplate.opsForValue().get(to)).isEqualTo("0");
    }

    /**
     * 【文章 29-6】【文章 27-12】写后非确定性命令被允许：先写再随机再写不抛异常，
     * 返回 [1,1000] 的整数，第一键为 first、第二键为该整数的字符串形式。
     */
    @Test
    void nonDeterministicAfterWriteIsAllowed() {
        String first = CLEANUP.keyPrefix() + "{gavel}rnd-first";
        String second = CLEANUP.keyPrefix() + "{gavel}rnd-second";

        Long r = demo.nonDeterministicAfterWrite(first, second);
        assertThat(r).isBetween(1L, 1000L);
        assertThat(stringRedisTemplate.opsForValue().get(first)).isEqualTo("first");
        assertThat(stringRedisTemplate.opsForValue().get(second)).isEqualTo(String.valueOf(r));
    }

    /** 【文章 29-6】【文章 27-12】类级清场：只删本类 runId 前缀键，共享内嵌实例零污染。 */
    @AfterAll
    static void cleanupKeys() {
        CLEANUP.cleanup();
    }
}