package com.example.gavel.scenario;

import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.TestKeyCleanup;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【文章 27-2】【复杂】IdService 镜像测试：号段模式主路径 + 两条对照路线。
 *
 * <p>验证什么（发号器的核心承诺是"唯一 + 趋势递增 + 低往返"）：
 * <ol>
 *   <li>号段预取：第一次 nextId 就 INCRBY 1000——Redis 计数器直接跳到
 *       1000，而本地只分发 1；随后 999 次发号零网络往返（计数器不动）；</li>
 *   <li>段耗尽自动续段：第 1001 个号触发第二次 INCRBY，计数器 2000，
 *       本地从 1001 续发——跳段边界不重号不断号；</li>
 *   <li>双实例不相交：两个 IdService（模拟两个应用实例）共享同一
 *       Redis 计数器，各自本地缓存的段天然不重叠（INCRBY 原子性），
 *       无需分布式锁；</li>
 *   <li>并发唯一：多线程同时发号，synchronized 保护本地段游标，
 *       全部 id 无重复；</li>
 *   <li>对照路线：nextIdDirect 每次 INCR 1（计数器逐次 +1）、
 *       nextIdAtomicLong 走 Redisson RAtomicLong（键带 atomic: 前缀），
 *       三条路线键空间互不污染；</li>
 *   <li>订单号形态："GV" + 号段 id（冻结契约 orderNo 来源）。</li>
 * </ol>
 *
 * <p>隔离纪律：全参构造器注入 CLEANUP.keyPrefix() 派生命名空间，
 * 三条路线的键（segment / segment:direct / atomic:segment）都落在
 * 同一测试前缀下，@AfterAll SCAN+UNLINK 一次清干净；严禁 FLUSHDB/KEYS。
 *
 * <p>【复杂】复杂点：①号段预取零往返测量——发 1 个号后计数器
 * 已跳到 1000（INCRBY 1000 预取证据），随后 999 次发号计数器
 * 纹丝不动（零网络往返），第 1001 个触发续段计数器 2000——
 * 直接读 Redis 计数器钉死「一次往返摊薄千次发号」，不只信
 * 本地返回值；②双实例号段不相交——两个 IdService 共享同一
 * 计数器（模拟两台应用服务器），A 取 [1,1000] B 必取
 * [1001,2000]，INCRBY 原子性让段天然不重叠无需分布式锁；
 * synchronized 只保护单实例本地游标，跨实例唯一性完全由
 * 服务端原子自增保证（号段模式精髓）；③并发发号唯一——
 * 4 线程×250 次=1000 个号恰好耗尽一段，CountDownLatch 齐射
 * 放大竞争，Set 去重后仍 1000；④三路线键空间隔离——
 * segment/:direct 后缀/atomic: 中缀互不污染（同类共享服务
 * 实例，biz 用测试专属名防段游标互扰）。读者需注意：
 * orderNo="GV"+id 冻结契约；方法顺序不保证，prefetch 测试
 * biz 用 "prefetch" 而非 "order"（否则与订单号测试互相污染）。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：发号器核心承诺「唯一+趋势递增+低往返」
 *       ——号段预取 INCRBY 1000 段内零往返；段耗尽自动续段不重
 *       号不断号；双实例号段不相交；并发发号无重复；
 *       nextIdDirect 每次 INCR/nextIdAtomicLong RAtomicLong 两条
 *       对照路线；orderNo="GV"+id 形态。</li>
 *   <li><b>②怎么测</b>：真实 Redis+StringRedisTemplate 直读计数器
 *       （预取/零往返/续段证据）；双实例同前缀 new（本地段缓存
 *       独立）；4 线程 CountDownLatch 齐射+synchronizedList+
 *       HashSet 去重+awaitTermination(30s)；三路线键终态分别
 *       读回；CLEANUP 前缀全参构造注入；@AfterAll SCAN+UNLINK。</li>
 *   <li><b>③为什么可以这样测</b>：INCRBY 原子性是服务端单线程
 *       确定性语义——双实例段不相交与并发唯一是调度无关不变量
 *       （性质断言）；计数器读数是「零往返」的直接证据（行为级
 *       证明强于计时）；段边界 1000/1001/2000 精确断言（确定性
 *       整数运算无容差）；biz 名隔离防同类共享实例段游标互扰
 *       （方法顺序不保证）。</li>
 * </ul>
 */
class IdServiceTest extends AbstractEmbeddedRedisTest {

    /** 本类专属清场器：runId 随机，键前缀唯一 */
    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    /** 字符串模板：直接读计数器验证"预取 1000、段内零往返" */
    private final StringRedisTemplate redis;

    /** Redisson 客户端：RAtomicLong 对照路线 + 双实例测试构造第二个 IdService */
    private final RedissonClient redisson;

    /** 号段键前缀：测试命名空间 */
    private final String segmentPrefix;

    /** 被测服务（实例 A）：号段主路径 */
    private final IdService idService;

    /**
     * 【文章 27-2】构造器注入：测试构造器必须显式 @Autowired。
     * RedissonClient 来自容器（RAtomicLong 对照路线需要）。
     */
    @Autowired
    IdServiceTest(StringRedisTemplate redis, RedissonClient redisson) {
        this.redis = redis;
        this.redisson = redisson;
        this.segmentPrefix = CLEANUP.keyPrefix() + "id:";
        this.idService = new IdService(redis, redisson, segmentPrefix);
    }

    /**
     * 【文章 27-2】号段预取与段内分发：一次 INCRBY 摊薄千次发号。
     * 业务：落槌高峰期每秒数百单，若每单一次 INCR 网络往返，
     * Redis 连接池与 RTT 都成瓶颈；号段把往返摊薄到千分之一。
     * 语法点：increment(key, 1000) 返回自增后的值（段尾），
     * 段区间 [end-999, end]；本地 ++cursor 从段首开始分发。
     * 断言钉死"预取"证据：发 1 个号后计数器已是 1000，
     * 再发 999 个号计数器纹丝不动（零网络往返）。
     */
    @Test
    void segmentPrefetchAmortizesNetworkRoundTrips() {
        // biz 用本测试专属的 "prefetch"：同类共享服务实例与键空间，
        // 若用 "order" 会与订单号测试互相污染段游标（方法顺序不保证）
        long first = idService.nextId("prefetch");
        assertThat(first).isEqualTo(1L);
        // 预取证据：只发了 1 个号，Redis 计数器已跳到段尾 1000
        assertThat(redis.opsForValue().get(segmentPrefix + "prefetch")).isEqualTo("1000");

        List<Long> ids = new ArrayList<>();
        ids.add(first);
        for (int i = 0; i < 999; i++) {
            ids.add(idService.nextId("prefetch"));
        }
        // 段内 1000 个号连续递增：1..1000
        assertThat(ids).hasSize(1000);
        for (int i = 0; i < 1000; i++) {
            assertThat(ids.get(i)).isEqualTo(i + 1L);
        }
        // 段内分发零往返：计数器仍是 1000
        assertThat(redis.opsForValue().get(segmentPrefix + "prefetch")).isEqualTo("1000");

        // 第 1001 个号触发续段：计数器 2000，本地从 1001 续发
        assertThat(idService.nextId("prefetch")).isEqualTo(1001L);
        assertThat(redis.opsForValue().get(segmentPrefix + "prefetch")).isEqualTo("2000");
    }

    /**
     * 【文章 27-2】双实例号段不相交：唯一性靠 INCRBY 原子性而非锁。
     * 业务：多实例部署（两台应用服务器）同时发号，绝不能重号。
     * 手法：实例 B 用同一前缀新建（本地段缓存独立），A 先取段
     * [1,1000]，B 再取段必然是 [1001,2000]——两次 INCRBY 1000
     * 在 Redis 单线程里串行，段天然不相交。
     * 语法点：synchronized 只保护单实例本地游标，跨实例唯一性
     * 完全由服务端原子自增保证（这是号段模式的精髓）。
     */
    @Test
    void twoInstancesGetDisjointSegments() {
        // Redisson 对照路线本测试不用，传容器同款客户端即可
        IdService instanceB = new IdService(redis, redisson, segmentPrefix);

        long a1 = idService.nextId("lot");
        long b1 = instanceB.nextId("lot");

        assertThat(a1).isEqualTo(1L);
        assertThat(b1).isEqualTo(1001L);
        // 计数器被两个实例各推 1000：2000
        assertThat(redis.opsForValue().get(segmentPrefix + "lot")).isEqualTo("2000");
        // 各自段内继续分发也不相交
        assertThat(idService.nextId("lot")).isEqualTo(2L);
        assertThat(instanceB.nextId("lot")).isEqualTo(1002L);
    }

    /**
     * 【文章 27-2】并发发号唯一性：多线程抢号无重复。
     * 业务：秒杀式落槌（整场同时成交）瞬间并发建单。
     * 手法：4 线程 × 250 次 = 1000 个号恰好耗尽一段，
     * CountDownLatch 齐射放大竞争；synchronized 保证
     * "判耗尽→取段→++cursor"原子，Set 去重后必须仍是 1000。
     */
    @Test
    void concurrentNextIdNeverDuplicates() throws InterruptedException {
        int threads = 4;
        int perThread = 250;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Long> all = Collections.synchronizedList(new ArrayList<>());
        try {
            for (int t = 0; t < threads; t++) {
                pool.submit(() -> {
                    try {
                        start.await();
                        for (int i = 0; i < perThread; i++) {
                            all.add(idService.nextId("burst"));
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                });
            }
            start.countDown();
            pool.shutdown();
            assertThat(pool.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
        } finally {
            pool.shutdownNow();
        }
        Set<Long> unique = new HashSet<>(all);
        assertThat(all).hasSize(threads * perThread);
        assertThat(unique).hasSize(threads * perThread);
    }

    /**
     * 【文章 27-2】订单号形态与两条对照路线。
     * 业务：orderNo="GV"+id 是冻结契约（DealOrder.orderNo 唯一来源）；
     * 低频业务可用每次 INCR（省本地缓存复杂度），Redisson 用户可用
     * RAtomicLong 对象 API——三条路线服务端都是原子自增。
     * 语法点：direct 键带 ":direct" 后缀、atomic 键带 "atomic:" 中缀，
     * 与号段键隔离互不污染；RAtomicLong.incrementAndGet 底层即 INCR。
     */
    @Test
    void orderNoShapeAndAlternativeRoutes() {
        String orderNo = idService.nextOrderNo();
        assertThat(orderNo).startsWith("GV");
        assertThat(orderNo.substring(2)).isEqualTo("1");

        // 对照一：每次 INCR 1，计数器逐次 +1（与号段的"跳 1000"形成对照）
        assertThat(idService.nextIdDirect("slow")).isEqualTo(1L);
        assertThat(idService.nextIdDirect("slow")).isEqualTo(2L);
        assertThat(redis.opsForValue().get(segmentPrefix + "slow:direct")).isEqualTo("2");

        // 对照二：Redisson RAtomicLong，键 = 前缀 + "atomic:" + biz
        assertThat(idService.nextIdAtomicLong("slow")).isEqualTo(1L);
        assertThat(idService.nextIdAtomicLong("slow")).isEqualTo(2L);
        assertThat(redis.opsForValue().get(segmentPrefix + "atomic:slow")).isEqualTo("2");

        // 三条路线键空间隔离：号段键未被对照路线碰过
        assertThat(redis.opsForValue().get(segmentPrefix + "slow")).isNull();
    }

    /** 【文章 27-16】类级清场：SCAN MATCH 本类 runId 前缀 → UNLINK，只删自己 */
    @AfterAll
    static void cleanupKeys() {
        CLEANUP.cleanup();
    }
}