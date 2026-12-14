package com.example.gavel.demo.lock;

import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.TestKeyCleanup;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【文章 27-16】【复杂】SetThenExpireDemo 镜像测试：SETNX 与 EXPIRE 分两步的永久死锁实证。
 *
 * <p>验证什么（与反例主代码注释一一对应）：
 * <ol>
 *   <li>两步写法崩溃终态：SETNX 后跳过 EXPIRE，TTL==-1（键存在但永不过期）
 *       ——持锁者已死锁却永远占着，只能人工删键；</li>
 *   <li>死锁后果量化：永久键上后续 SETNX 永远 false，模拟崩溃后无人能再抢锁；</li>
 *   <li>原子对照：SET NX PX 一条命令占位即带 TTL（毫秒读回正数且≤设定值）；</li>
 *   <li>TTL 自愈：带过期的锁键到期自动删除，后来者重新占位成功——
 *       崩溃后最多等一个 TTL 自动让位，无需人工干预。</li>
 * </ol>
 *
 * <p>隔离纪律：键全部 TestKeyCleanup 前缀；反例键是<b>永久键</b>（无 TTL），
 * @AfterAll 的 SCAN+UNLINK 必须覆盖，否则残留即事故。
 * TTL 命令两种特殊返回必须区分：-1=键存在但永不过期（死锁），-2=键不存在。
 *
 * <p>【复杂】复杂点：①崩溃终态等效模拟——真实事故里"持锁进程已死"用
 * "SETNX 后跳过 EXPIRE、不再有任何释放调用"等效复现（无需真杀进程，
 * 终态一致：永久键挡死所有后来者）；②TTL 自愈需真实等待——睡 1200ms
 * 过 1s 短 TTL 后断言服务端自动删除（时间测量，200ms 余量吸收调度抖动；
 * demo 对照键 10s 是生产量级，测试缩短等待但性质完全相同）；③永久键
 * 清场责任——反例键无 TTL 永不自动消失，@AfterAll 的 SCAN+UNLINK 必须
 * 覆盖，否则残留即事故（共享实例上永久键毒害后续所有运行）；④TTL 两种
 * 特殊返回语义截然不同（-1 死锁 vs -2 不存在），断言必须区分。
 * 读者需注意：SET NX PX 占位即带 TTL，不存在"占位成功但没过期"的
 * 中间态——这正是两步写法无法补救的根源（崩溃可发生在两步之间）。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：SETNX+EXPIRE 分两步的永久死锁缺陷与 SET NX PX
 *       原子写法对照，对应分布式锁的防死锁兜底：两步崩溃终态 TTL=-1、
 *       后续抢锁永远 false；原子写法毫秒 TTL 正数且≤设定值；TTL 到期
 *       自动让位后来者重新占位成功（崩溃后最多等一个 TTL，无需人工）。</li>
 *   <li><b>②怎么测</b>：真实 Redis + 容器 demo；getExpire 秒/毫秒两粒度
 *       读回断言（-1 死锁实证、(0,10000] 原子带过期）；永久键上连续
 *       3 次 setIfAbsent 全 false + TTL 仍 -1；自愈测试 1s 短 TTL +
 *       sleep(1200) 后 hasKey false + 重新占位 true；键全 TestKeyCleanup
 *       前缀，@AfterAll SCAN+UNLINK 覆盖永久键。</li>
 *   <li><b>③为什么可以这样测</b>：崩溃用"不再有释放调用"等效复现是合法
 *       模拟（死锁的本质是键终态而非进程死法）；TTL=-1/-2 是 Redis
 *       确定性命令契约可精确断言；毫秒 TTL 区间 (0,10000] 吸收写入到
 *       读回的耗时（非掩盖：上界就是设定值）；自愈等待留 200ms 余量
 *       吸收调度抖动，过期是服务端必然行为非碰运气。</li>
 * </ul>
 */
class SetThenExpireDemoTest extends AbstractEmbeddedRedisTest {

    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    /** 反例主角：两步写法崩溃终态 vs 原子写法对照 */
    private final SetThenExpireDemo demo;

    /** 字符串模板：直接读 TTL/重放 SETNX，断言 Redis 端事实 */
    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 27-16】构造器注入：显式 @Autowired（测试构造器默认不自动装配） */
    @Autowired
    SetThenExpireDemoTest(SetThenExpireDemo demo, StringRedisTemplate stringRedisTemplate) {
        this.demo = demo;
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 27-16】TTL 终态对照：反例键 -1（永久死锁），对照键毫秒级正数（原子带过期）。
     *
     * <p>语法点：getExpire(key) 返回秒，-1 才是"键在但永不过期"的死锁实证
     * （-2 是键不存在，语义完全不同）；getExpire(key, MILLISECONDS) 毫秒粒度
     * 读回，断言 (0, 10000] ——TTL 随 SET NX PX 同命令落盘，不存在
     * "占位成功但没过期"的中间态。
     */
    @Test
    void brokenKeyIsPermanentWhileAtomicKeyCarriesTtl() {
        String brokenKey = CLEANUP.keyPrefix() + "setexpire:broken";
        String atomicKey = CLEANUP.keyPrefix() + "setexpire:atomic";

        SetThenExpireDemo.Outcome outcome = demo.demonstrate(brokenKey, atomicKey);

        assertThat(outcome.getBrokenTtl())
                .as("SETNX 后跳过 EXPIRE：TTL 必须是 -1（永久键，死锁实证）")
                .isEqualTo(-1L);
        assertThat(outcome.getAtomicTtlMillis())
                .as("SET NX PX 原子带过期：毫秒 TTL 必须是正数且不超过设定的 10s")
                .isBetween(1L, 10_000L);
    }

    /**
     * 【文章 27-16】死锁后果：永久键上后续 SETNX 永远 false——持锁者"崩溃"后
     * 该拍品从此无人能出价，只能人工进 Redis 删键。
     *
     * <p>语法点：setIfAbsent 两参重载底层是 SETNX（不带任何过期参数），
     * 键已存在即 false；反例键无 TTL 永不自动删除，连续重放全部失败。
     * 真实事故里"持锁进程已死"用"不再有任何释放调用"等效复现。
     */
    @Test
    void permanentKeyBlocksEveryLaterAcquire() {
        String brokenKey = CLEANUP.keyPrefix() + "setexpire:deadlock";
        String atomicKey = CLEANUP.keyPrefix() + "setexpire:deadlock-atomic";
        demo.demonstrate(brokenKey, atomicKey);

        // 模拟持锁者崩溃后其他竞买人反复抢锁：永久键挡死所有后来者
        for (int i = 0; i < 3; i++) {
            Boolean later = stringRedisTemplate.opsForValue()
                    .setIfAbsent(brokenKey, "later-bidder-" + i, Duration.ofSeconds(10));
            assertThat(later)
                    .as("永久死锁键上第 %d 次抢锁必须失败（只能人工删键）", i + 1)
                    .isFalse();
        }
        assertThat(stringRedisTemplate.getExpire(brokenKey))
                .as("反复抢锁失败后键依旧永不过期（TTL=-1）").isEqualTo(-1L);
    }

    /**
     * 【文章 27-16】TTL 自愈对照：带过期的锁键到期自动删除，后来者重新占位成功。
     *
     * <p>语法点：用 1s 短 TTL 演示"崩溃后最多等一个 TTL 自动让位"
     * （demo 对照键的 10s 是生产量级，测试缩短等待但性质完全相同）；
     * 睡过 TTL 后 hasKey==false（服务端自动删除，无需任何清理任务），
     * 随后 setIfAbsent 成功——这正是 SET NX PX 原子带过期的防死锁兜底价值。
     */
    @Test
    void atomicKeySelfHealsAfterTtlExpiry() throws InterruptedException {
        String key = CLEANUP.keyPrefix() + "setexpire:selfheal";

        Boolean first = stringRedisTemplate.opsForValue()
                .setIfAbsent(key, "crashed-owner", Duration.ofSeconds(1));
        assertThat(first).as("首次占位必须成功").isTrue();

        Thread.sleep(1200);
        assertThat(stringRedisTemplate.hasKey(key))
                .as("TTL 到期键必须自动删除（防死锁兜底，无需人工干预）").isFalse();

        Boolean later = stringRedisTemplate.opsForValue()
                .setIfAbsent(key, "later-bidder", Duration.ofSeconds(1));
        assertThat(later).as("锁自动让位后，后来者必须能重新占位").isTrue();
    }

    /** 【文章 27-16】类级清场：SCAN 本 runId 前缀 + UNLINK 批删（永久键必须覆盖） */
    @AfterAll
    static void cleanupKeys() {
        CLEANUP.cleanup();
    }
}