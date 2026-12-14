package com.example.gavel.demo.lock;

import com.example.gavel.lock.SimpleRedisLock;
import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.TestKeyCleanup;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【文章 27-16】【复杂】SpinNoBackoffDemo 镜像测试：无退避递归自旋的 QPS 风暴量化实证。
 *
 * <p>验证什么（与反例主代码注释一一对应）：
 * <ol>
 *   <li>锁被他人持有时，无退避自旋在自适应预算内打出风暴级尝试次数
 *       （预算=40×实测 RTT，任何环境都≈40 次；固定 100ms 在云
 *       40ms RTT 下只装得下 2 次——风暴性质没变，是预算被 RTT 吃掉）；</li>
 *   <li>同键对照：SimpleRedisLock.lockWithBackoff 上限 5 次尝试全部失败返回 null
 *       ——指数退避把 Redis 命令量压到个位数，风暴与纪律的差距一目了然；</li>
 *   <li>空闲锁一次命中：attempts==1，值与 TTL 随 SET NX PX 原子写入
 *       （反例的问题不在命令本身，而在失败后的重试纪律）。</li>
 * </ol>
 *
 * <p>隔离纪律：键全部 TestKeyCleanup 前缀；预占锁 TTL 10s 覆盖整个测试时长，
 * 结束显式 unlock，残留由 @AfterAll SCAN+UNLINK 兜底。
 *
 * <p>【复杂】复杂点：①测量学/RTT 自适应预算（修复类，云首跑 2 not&gt;20
 * 的根因与修法见方法注释★段，保留）——固定 100ms 预算隐含亚毫秒 RTT
 * 假设，云 RTT≈40ms 下只装得下 2 次尝试（纯延迟 flaky 非生产缺陷）；
 * 用 budget=0 的 spinRecursive 做 RTT 探针（attempts 先自增再判 deadline，
 * budget 0 恰发 1 次 SETNX），3 次取均值；预算=40×RTT 钳 [100,5000]ms，
 * 任何环境都≈40 次尝试，断言 &gt;20 保住量级差距性质；②递归无尾调用
 * 优化——栈深=尝试次数，上界 5000ms 防极慢环境栈深爆炸，生产无限递归
 * 必然 StackOverflowError；③预占锁 TTL 10s 覆盖探针+风暴+退避全程
 * （云 elapsed 数倍于本地，5s 不再安全）。读者需注意：风暴性质没变，
 * 是预算被 RTT 吃掉——修的是测量预算不是反例行为；空闲锁一次命中
 * 证明问题不在 SET NX PX 命令本身而在失败后的重试纪律。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：无退避递归自旋的 QPS 风暴量化与指数退避对照，
 *       对应分布式锁重试纪律：锁被持有时风暴级尝试次数（≈40）远超
 *       退避版上限 5 次；退避版 5 次耗尽返回 null（命令量个位数）；
 *       空闲锁 attempts==1、值与 TTL 随 SET NX PX 原子写入。</li>
 *   <li><b>②怎么测</b>：真实 Redis + 容器 demo/SimpleRedisLock；正例
 *       tryLock 预占锁（TTL 10s）；budget=0 探针 3 次均值实测 RTT 代入
 *       自适应预算；断言 spinAttempts&gt;20 + 退避版 null + 结束显式
 *       unlock；空闲锁断言 attempts==1/持有者标识/毫秒 TTL∈(0,5000]；
 *       键全 TestKeyCleanup 前缀 @AfterAll SCAN+UNLINK 兜底。</li>
 *   <li><b>③为什么可以这样测</b>：断言的是量级差距性质（风暴级 vs
 *       个位数）而非精确次数——尝试次数只受单次往返耗时限制，预算
 *       随 RTT 自适应后任何环境都≈40 次，&gt;20 下界留足余量；云首跑
 *       假红属 flaky D 类（云延迟）非生产缺陷，修测量不修绿；探针用
 *       被测方法自身（budget=0 恰发 1 次）是同链路同命令的真实 RTT，
 *       比 PING 更贴近 SETNX 实际耗时；预占锁 TTL 覆盖全程保证风暴/
 *       退避期间锁不会中途过期（否则断言前提崩塌）。</li>
 * </ul>
 */
class SpinNoBackoffDemoTest extends AbstractEmbeddedRedisTest {

    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    /** 反例主角：无退避递归自旋 */
    private final SpinNoBackoffDemo demo;

    /** 正例对照：指数退避+抖动+上限次数的演进版 */
    private final SimpleRedisLock simpleRedisLock;

    /** 字符串模板：读回锁值/TTL，断言 Redis 端事实而非仅返回值 */
    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 27-16】构造器注入：显式 @Autowired（测试构造器默认不自动装配） */
    @Autowired
    SpinNoBackoffDemoTest(SpinNoBackoffDemo demo, SimpleRedisLock simpleRedisLock,
                          StringRedisTemplate stringRedisTemplate) {
        this.demo = demo;
        this.simpleRedisLock = simpleRedisLock;
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 27-16】风暴量化：锁被持有期间，自适应预算内无退避自旋的
     * 尝试次数必须远超退避版的尝试上限（5 次）。
     *
     * <p>语法点：递归体每层=一次 SETNX+一个栈帧，零 sleep——尝试次数
     * 只受单次 Redis 往返耗时限制。★云延迟校正（云 8.2.13 首跑
     * 2 not>20 的根因）：固定 100ms 预算隐含"亚毫秒 RTT"假设（本地
     * Windows 内嵌实测 ~3ms → ~34 次）；云 RTT≈40ms 下 100ms 只装得下
     * 2 次——纯延迟 flaky，非生产缺陷。修法：先用 budget=0 的
     * spinRecursive 做 RTT 探针（attempts 先自增再判 deadline，budget 0
     * 恰发 1 次 SETNX），3 次取均值；预算=40×RTT（钳 [100,5000]ms）
     * ——任何环境都≈40 次尝试，断言 >20 保住"量级差距"性质。
     * 生产无限递归没有预算兜底，栈深=尝试次数，必然 StackOverflowError。
     */
    @Test
    void spinStormOrdersOfMagnitudeAboveBackoff() {
        String key = CLEANUP.keyPrefix() + "spin:storm";
        // 正例预占锁：TTL 10s 覆盖 RTT 探针+自适应预算 spin（≤5s）+退避（≈1s）
        // 全程，锁不会中途过期（云 elapsed 数倍于本地，5s 不再安全）
        String owner = simpleRedisLock.tryLock(key, Duration.ofSeconds(10));
        assertThat(owner).as("预占锁必须成功（后续风暴/退避都抢不到才成立）").isNotNull();

        // RTT 探针：budget=0 恰发 1 次 SETNX（attempts 先自增再判 deadline），
        // 耗时≈单次往返；3 次取均值滤掉偶发抖动
        long probeNanos = 0;
        for (int i = 0; i < 3; i++) {
            long start = System.nanoTime();
            demo.spinRecursive(key, Duration.ofSeconds(5), 0);
            probeNanos += System.nanoTime() - start;
        }
        long rttMillis = probeNanos / 3 / 1_000_000;
        // 自适应预算：目标≈40 次尝试，钳 [100,5000]ms（本地下界保原口径，
        // 上界防极慢环境栈深爆炸——递归无尾调用优化）
        long budget = Math.min(5000, Math.max(100, 40 * rttMillis));

        long spinAttempts = demo.spinRecursive(key, Duration.ofSeconds(5), budget);
        assertThat(spinAttempts)
                .as("无退避自旋自适应预算内尝试次数必须是风暴级（>20，期望≈40）")
                .isGreaterThan(20);

        // 同键对照：退避版上限 5 次（间隔 50→100→200→400ms 封顶+抖动），
        // 锁仍被预占，5 次全失败返回 null——命令量个位数 vs 风暴级
        String backoffOwner = simpleRedisLock.lockWithBackoff(key, Duration.ofSeconds(5), 5);
        assertThat(backoffOwner).as("锁被他人持有：退避版 5 次尝试耗尽必须返回 null").isNull();

        assertThat(simpleRedisLock.unlock(key, owner)).as("预占锁必须能正常释放").isTrue();
    }

    /**
     * 【文章 27-16】空闲锁一次命中：attempts==1，值与 TTL 随命令原子写入。
     * 反例与正例用的是同一条 SET NX PX——问题不在命令而在重试纪律，
     * 空闲场景两者行为完全一致（都是一次成功）。
     */
    @Test
    void idleLockAcquiredOnFirstAttempt() {
        String key = CLEANUP.keyPrefix() + "spin:idle";

        long attempts = demo.spinRecursive(key, Duration.ofSeconds(5), 100);

        assertThat(attempts).as("空闲锁首次尝试即成功，绝不重试").isEqualTo(1);
        assertThat(stringRedisTemplate.opsForValue().get(key))
                .as("抢到锁后值必须是反例持有者标识").isEqualTo("spin-demo-owner");
        Long ttlMillis = stringRedisTemplate.getExpire(key, TimeUnit.MILLISECONDS);
        assertThat(ttlMillis).isNotNull().isBetween(1L, 5000L);
    }

    /** 【文章 27-16】类级清场：SCAN 本 runId 前缀 + UNLINK 批删 */
    @AfterAll
    static void cleanupKeys() {
        CLEANUP.cleanup();
    }
}