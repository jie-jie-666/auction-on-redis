package com.example.gavel.demo.cache;

import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.RttProbe;
import com.example.gavel.support.TestKeyCleanup;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.RedisTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【文章 27-10】【复杂】互斥重建防击穿演进链测试：三级正例计数恒 1 + 反例计数 &gt;1。
 *
 * <p>演进链三级（各自一个 Demo 类，生产形态在 HotLotService）：
 * 本地 synchronized（LocalLockRebuildDemo）→ SETNX（SetnxRebuildDemo）→
 * Redisson tryLock（RedissonRebuildDemo）。读路径骨架三级一致：
 * 查缓存→未命中抢锁→锁内二查→重建写回→释放。
 *
 * <p>验证什么（并发计数是击穿防护的唯一硬指标）：
 * <ol>
 *   <li>三级正例：N=8 线程齐发未命中，重建计数恒 = 1——
 *       互斥 + double-check 保证"只重建一次"，DB 只被查一次；</li>
 *   <li>Redisson 反例（rebuildWithoutDoubleCheckDemo）：拿锁后不二查，
 *       8 线程排队各回源一次，计数 = 8 &gt; 1——互斥只保证"串行"
 *       没保证"只重建一次"，一行二查的差距 DB 负载差 N 倍；</li>
 *   <li>SETNX 锁释放：COMPARE_AND_DEL 脚本执行后锁键消失（原子比较删除）。</li>
 * </ol>
 *
 * <p>测试手法：CountDownLatch 齐发闸让 8 线程同一瞬间冲进未命中分支，
 * 重建函数 sleep(100ms) 模拟 DB 耗时把并发窗口撑开——窗口越宽，
 * "是否重复回源"的差异越确定。AtomicInteger 计数线程安全。
 *
 * <p>测试纪律：缓存键/锁键全 TestKeyCleanup 前缀，@AfterAll 定向清场。
 *
 * <p>【复杂】复杂点：①CountDownLatch 齐发闸并发编排——startGate(1) 全线程
 * 阻塞闸口主线程 countDown 齐发，最大化"同时未命中"概率；endGate(N) 等
 * 全部完成；重建函数 sleep(100ms) 模拟 DB 耗时撑开并发窗口（窗口越宽
 * 差异越确定）；AtomicInteger 计数 + synchronizedList 收集；②三级演进链
 * 正例计数恒 1（本地 synchronized→SETNX→Redisson tryLock，互斥+double-check
 * 只重建一次；本地锁边界——锁在 JVM 堆内，多实例各放一线程回源，跨实例
 * 必须升级）；③★反例对照——rebuildWithoutDoubleCheckDemo 与正例唯一差异
 * 是删掉锁内那次 GET，8 线程排队各回源计数=8（互斥只保证串行没保证只
 * 重建一次，DB 负载差 N 倍）；④期限 RTT 自适应（任务30 §8.6）——固定 10s
 * 只按本地预算，云 WAN 反例 8 线程串行排队总耗时随 RTT 线性增长，预算=
 * max(10s, 5s+THREADS×12×实测RTT)，云 RTT≈110ms 代入≈15.6s，本地退化 10s
 * floor；demo 内部 tryLock 等待窗（正例 3s/反例 10s）是冻结契约不改；
 * ⑤SETNX 锁原子释放——COMPARE_AND_DEL 脚本 finally 以持有者 UUID 为期望值
 * 执行，锁键消失绝不误删他人锁；Redisson 等锁线程被解锁通知 Pub/Sub 唤醒
 * 非盲目自旋。读者需注意：反例计数断言 &gt;1 且恰=THREADS，钉死
 * double-check 的价值；期限修的是测试预算不碰冻结契约不碰绿。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：缓存击穿防护的互斥重建演进链——三级正例 8 线程
 *       齐发重建计数恒 1（DB 只查一次）+ 反例计数=8（拿锁不二查串行但
 *       重复回源）+ SETNX 锁原子释放，对应 HotLotService 生产重建锁形态
 *       与分布式锁演进（本地锁→SETNX→Redisson）。</li>
 *   <li><b>②怎么测</b>：真实 Redis + 三 Demo 容器 Bean；齐发闸 + sleep 撑窗；
 *       RttProbe 实测 RTT 代入期限预算；正例断言计数 1/全员 rebuilt-value/
 *       TTL∈[1795,1800]/锁键消失；反例断言计数 &gt;1 且=THREADS；键全
 *       TestKeyCleanup 前缀 @AfterAll 定向 SCAN+UNLINK；超时预算基类继承。</li>
 *   <li><b>③为什么可以这样测</b>：并发计数是击穿防护的唯一硬指标（重建
 *       几次=DB 被查几次）；齐发闸+撑窗是竞态暴露的合法编排（窗口越宽
 *       重复回源与否越确定，非碰运气）；反例单一变量钉死 double-check
 *       价值；期限 RTT 自适应是测量学预算非掩盖（本地仍 10s 强口径，
 *       云预算有保守推导上界）；本地锁单 JVM 边界注释讲透防误用。</li>
 * </ul>
 */
class RebuildEvolutionDemoTest extends AbstractEmbeddedRedisTest {

    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    /** 并发线程数：8 路齐发，足以暴露"重复回源"与"只重建一次"的差异 */
    private static final int THREADS = 8;

    private final LocalLockRebuildDemo localLockDemo;
    private final SetnxRebuildDemo setnxDemo;
    private final RedissonRebuildDemo redissonDemo;
    private final RedisTemplate<String, Object> redisTemplate;

    /** 【文章 27-16】构造器注入：显式 @Autowired，四个依赖一览无余 */
    @Autowired
    RebuildEvolutionDemoTest(LocalLockRebuildDemo localLockDemo,
                             SetnxRebuildDemo setnxDemo,
                             RedissonRebuildDemo redissonDemo,
                             RedisTemplate<String, Object> redisTemplate) {
        this.localLockDemo = localLockDemo;
        this.setnxDemo = setnxDemo;
        this.redissonDemo = redissonDemo;
        this.redisTemplate = redisTemplate;
    }

    /**
     * 【文章 27-10】第一级本地 synchronized：单机互斥，重建计数恒 1。
     *
     * <p>边界（注释讲透）：锁在 JVM 堆内，多实例各放一个线程回源——
     * 本测试单 JVM 内计数=1 成立，跨实例必须升级第二/三级。
     * 缓存键 TTL 30min 兜底（SET EX 原子写值+过期）。
     */
    @Test
    void localLockRebuildsExactlyOnce() throws Exception {
        String cacheKey = CLEANUP.keyPrefix() + "rebuild:local";
        AtomicInteger rebuilds = new AtomicInteger();
        Supplier<Object> rebuilder = countingRebuilder(rebuilds);

        List<Object> results = runConcurrent(() ->
                localLockDemo.rebuildWithLocalLockDemo(cacheKey, rebuilder));

        assertThat(rebuilds.get())
                .as("本地锁 + double-check：8 线程齐发只重建一次")
                .isEqualTo(1);
        assertThat(results).allSatisfy(r -> assertThat(r).isEqualTo("rebuilt-value"));
        assertThat(redisTemplate.getExpire(cacheKey, TimeUnit.SECONDS)).isBetween(1795L, 1800L);
    }

    /**
     * 【文章 27-10】第二级 SETNX：跨实例互斥，重建计数恒 1 + 锁原子释放。
     *
     * <p>锁键释放断言是 COMPARE_AND_DEL_SCRIPT 的实证：finally 里以
     * 持有者 UUID 为期望值执行共享脚本，锁键消失——绝不误删他人锁。
     * 未拿锁线程 sleep(50ms) 重试读缓存，重建者写回后全员命中。
     */
    @Test
    void setnxRebuildsOnceAndReleasesLockAtomically() throws Exception {
        String cacheKey = CLEANUP.keyPrefix() + "rebuild:setnx";
        String lockKey = CLEANUP.keyPrefix() + "lock:setnx";
        AtomicInteger rebuilds = new AtomicInteger();
        Supplier<Object> rebuilder = countingRebuilder(rebuilds);

        List<Object> results = runConcurrent(() ->
                setnxDemo.rebuildWithSetnxDemo(cacheKey, lockKey, rebuilder));

        assertThat(rebuilds.get())
                .as("SETNX 互斥 + double-check：只重建一次")
                .isEqualTo(1);
        assertThat(results).allSatisfy(r -> assertThat(r).isEqualTo("rebuilt-value"));
        assertThat(redisTemplate.hasKey(lockKey))
                .as("COMPARE_AND_DEL 脚本释放后锁键必须消失")
                .isFalse();
    }

    /**
     * 【文章 27-10】第三级 Redisson 正例：tryLock + double-check，重建计数恒 1。
     *
     * <p>等锁线程被解锁通知唤醒（Pub/Sub，非盲目自旋），进锁后二查
     * 命中新缓存零回源——生产 HotLotService 的重建锁正是本形态。
     */
    @Test
    void redissonRebuildsExactlyOnce() throws Exception {
        String cacheKey = CLEANUP.keyPrefix() + "rebuild:redisson";
        String lockKey = CLEANUP.keyPrefix() + "lock:redisson";
        AtomicInteger rebuilds = new AtomicInteger();
        Supplier<Object> rebuilder = countingRebuilder(rebuilds);

        List<Object> results = runConcurrent(() ->
                redissonDemo.rebuildWithRedissonDemo(cacheKey, lockKey, rebuilder));

        assertThat(rebuilds.get())
                .as("Redisson tryLock + double-check：只重建一次")
                .isEqualTo(1);
        assertThat(results).allSatisfy(r -> assertThat(r).isEqualTo("rebuilt-value"));
    }

    /**
     * 【文章 27-10】反例：拿锁后不 double-check——串行但重复重建，计数 = 8。
     *
     * <p>★演进链的关键反例：与正例唯一差异是删掉锁内那次 GET。
     * 8 线程依次拿锁（tryLock 等待 10s 足够排队），每个拿锁者无条件回源
     * （明明前任已写回新缓存）→ DB 被查 8 次。互斥锁只保证"串行"，
     * 没保证"只重建一次"——击穿防护打了 8 折。
     * 断言计数 &gt; 1（实际 = THREADS）钉死此反例，正例恒 = 1 对照。
     */
    @Test
    void withoutDoubleCheckRebuildsRepeatedly() throws Exception {
        String cacheKey = CLEANUP.keyPrefix() + "rebuild:no-double-check";
        String lockKey = CLEANUP.keyPrefix() + "lock:no-double-check";
        AtomicInteger rebuilds = new AtomicInteger();
        Supplier<Object> rebuilder = countingRebuilder(rebuilds);

        runConcurrent(() ->
                redissonDemo.rebuildWithoutDoubleCheckDemo(cacheKey, lockKey, rebuilder));

        assertThat(rebuilds.get())
                .as("反例：拿锁后不二查，每个排队线程各回源一次（计数 > 1）")
                .isGreaterThan(1);
        assertThat(rebuilds.get())
                .as("8 线程排队各重建一次，计数恰为线程数")
                .isEqualTo(THREADS);
    }

    /**
     * 【文章 27-10】计数重建函数：incrementAndGet + sleep(100ms) 模拟 DB 耗时。
     * sleep 把并发窗口撑开——窗口越宽，重复回源与否的差异越确定。
     * 中断恢复标志后仍返回值（测试线程被中断不应吞信号）。
     */
    private Supplier<Object> countingRebuilder(AtomicInteger counter) {
        return () -> {
            counter.incrementAndGet();
            try {
                Thread.sleep(100L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return "rebuilt-value";
        };
    }

    /**
     * 【文章 27-10】并发齐发执行器：N 线程同一瞬间冲进目标方法。
     *
     * <p>CountDownLatch startGate(1) 让所有线程先阻塞在闸口，
     * 主线程 countDown 后齐发——最大化"同时未命中"的概率。
     * endGate(N) 等全部完成；结果按线程收集（synchronizedList 线程安全）。
     *
     * <p>★期限 RTT 自适应（任务30，证据 §8.6 附带建议）：固定 10s 只按
     * 本地预算（反例 8×100ms=800ms）；云 WAN 下反例 8 线程串行排队，
     * 每线程重建 100ms + 锁握手/读写多次往返，总耗时随 RTT 线性增长。
     * 预算 = max(10s, 5s + THREADS×12×实测RTT)：12×RTT/线程是锁握手
     * （tryLock/unlock 订阅通知）+缓存读写的保守上界（约 2 倍余量），
     * 云 RTT≈110ms 代入≈15.6s；本地 RTT≈0 退化为原 10s floor 行为不变。
     * demo 内部 tryLock 等待窗（正例 3s/反例 10s）是冻结契约不改：
     * 反例排队总耗时在云实测 RTT 上限内仍小于 10s 等待窗，计数断言不受影响。
     */
    private List<Object> runConcurrent(Supplier<Object> task) throws Exception {
        long rttMillis = RttProbe.probeMillis(redisTemplate)[0];
        long budgetMillis = Math.max(10_000L, 5_000L + THREADS * 12L * rttMillis);
        ExecutorService pool = Executors.newFixedThreadPool(THREADS);
        CountDownLatch startGate = new CountDownLatch(1);
        CountDownLatch endGate = new CountDownLatch(THREADS);
        List<Object> results = java.util.Collections.synchronizedList(new ArrayList<>());
        try {
            for (int i = 0; i < THREADS; i++) {
                pool.submit(() -> {
                    try {
                        startGate.await();
                        results.add(task.get());
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        endGate.countDown();
                    }
                });
            }
            startGate.countDown();
            assertThat(endGate.await(budgetMillis, TimeUnit.MILLISECONDS))
                    .as("并发任务必须在 RTT 自适应期限内完成（预算 %d ms）", budgetMillis)
                    .isTrue();
            return results;
        } finally {
            pool.shutdownNow();
        }
    }

    /** 【文章 27-10】类级清场：缓存键/锁键全 runId 前缀，定向 SCAN+UNLINK */
    @AfterAll
    static void cleanupKeys() {
        CLEANUP.cleanup();
    }
}