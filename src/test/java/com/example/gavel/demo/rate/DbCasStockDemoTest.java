package com.example.gavel.demo.rate;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.jdbc.JdbcTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 【文章 27-16】【复杂】DbCasStockDemo 镜像测试：DB CAS 条件更新扣库存——影响行数唯一裁决，绝不超卖。
 *
 * <p>验证什么（与演进主代码注释一一对应）：
 * <ol>
 *   <li>单线程语义：余量足够扣减成功（rows==1→true）、余量不足拒绝（rows==0→false）
 *       且库存分毫不动——WHERE stock&gt;=n 把"足够"判断压进 SQL，绝不先 SELECT 再 UPDATE；</li>
 *   <li>行不存在：casDecrement 返回 false（影响行数 0 的另一种原因）；</li>
 *   <li>并发绝不超卖：20 线程同时扣库存 10，恰好 10 个成功、stock 停在 0，
 *       绝不出现负数——UPDATE 行锁把并发串行化，与 Redis 单线程 Lua 同构；</li>
 *   <li>ensureTable 幂等：IF NOT EXISTS 重复调用不报错、已有数据分毫不动。</li>
 * </ol>
 *
 * <p>测试切片与事务纪律（复用者必读）：
 * <ul>
 *   <li>@JdbcTest 只装配 JDBC 切片（DataSource/JdbcTemplate），不启动 Redis——
 *       本 Demo 不触 Redis，纯 DB 对照无需内嵌 Redis 基类；</li>
 *   <li>@AutoConfigureTestDatabase(replace=NONE)：沿用 application.yml 的
 *       H2 命名内存库（与仓储层同一数据源），不替换成随机嵌入式库；</li>
 *   <li>@Import(DbCasStockDemo.class)：切片不扫 @Component，显式注册被测类；</li>
 *   <li><b>@Transactional(NOT_SUPPORTED) 挂起测试事务</b>：@JdbcTest 默认给每个
 *       测试包回滚事务，但并发工作线程<b>不共享</b>测试线程的事务——若主线程
 *       在事务里插库存，工作线程根本看不见（未提交），全部扣减失败。
 *       挂起后每条语句自动提交，跨线程可见性与生产一致；</li>
 *   <li>清场：演示表与业务表物理隔离，@AfterAll dropTable——H2 命名内存库
 *       跨上下文共享，不清场会把 demo_stock 留给后续测试上下文。
 *       PER_CLASS 生命周期让 @AfterAll 可用非静态方法访问注入字段。</li>
 * </ul>
 *
 * <p>【复杂】复杂点：①CyclicBarrier 20 线程齐发并发编排——同一时刻放行
 * 最大化碰撞，H2 行锁把并发 UPDATE 串行化，恰好 10 成功、stock 停 0 绝不
 * 负数（与 Redis 单线程 Lua check-and-decr 同构，差异在持久性）；
 * ②事务可见性陷阱——@JdbcTest 默认给每个测试包回滚事务，但并发工作
 * 线程不共享测试线程的事务：主线程在事务里插库存工作线程根本看不见
 * （未提交）全部扣减失败，故 @Transactional(NOT_SUPPORTED) 挂起测试事务
 * 让每条语句自动提交，跨线程可见性与生产一致；③H2 命名内存库跨上下文
 * 共享——演示表与业务表物理隔离，@AfterAll dropTable 否则把 demo_stock
 * 留给后续测试上下文；④freshId 唯一化——900000 起步 + nanoTime 派生，
 * 表到 @AfterAll 才 drop，行跨测试共存需避开类内其他测试的行。
 * 读者需注意：影响行数是唯一裁决（1=成功 0=拒绝），绝不先 SELECT 再
 * UPDATE；SET stock=stock-? 自引用表达式在行锁保护下读改写一步完成，
 * 对比 Java 三步读改写的丢失更新。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：DB CAS 条件更新扣库存的裁决语义与并发不超卖性质，
 *       对应 Redis Lua 扣减的 DB 对照路线：余量足够 rows==1→true、不足
 *       rows==0→false 且分毫不动；行不存在 false；20 线程扣库存 10 恰好
 *       10 成功 stock==0；ensureTable 幂等不碰已有数据。</li>
 *   <li><b>②怎么测</b>：@JdbcTest 切片（不启 Redis，纯 DB 对照无需内嵌
 *       基类）+ replace=NONE 沿用 yml 的 H2 命名内存库 + @Import 显式注册
 *       被测类；NOT_SUPPORTED 挂起测试事务；CyclicBarrier 齐发 + Future
 *       限时收集成功数；单线程四段裁决链（扣减/拒绝/恰好扣完/售罄再拒）
 *       每步读回库存断言；@BeforeEach 幂等建表，@AfterAll dropTable。</li>
 *   <li><b>③为什么可以这样测</b>：并发成功数恰=库存是"绝不超卖"的硬
 *       指标（行锁串行化后每个线程重新评估 WHERE stock&gt;=1，裁决在
 *       DB 内部完成非碰运气）；挂起事务是跨线程可见性的必要前提（否则
 *       全部失败是装配缺陷非被测缺陷）；演示表物理隔离 + drop 清场是
 *       H2 共享库纪律（不污染种子行数断言）；限时 await/get 失败即红
 *       而非永久挂起。</li>
 * </ul>
 */
@JdbcTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import(DbCasStockDemo.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DbCasStockDemoTest {

    /** 被测演进对照：DB CAS 条件扣减（不触 Redis） */
    private final DbCasStockDemo demo;

    /** 【文章 27-16】构造器注入：显式 @Autowired（测试构造器默认不自动装配） */
    @Autowired
    DbCasStockDemoTest(DbCasStockDemo demo) {
        this.demo = demo;
    }

    /** 每个测试前置建表：IF NOT EXISTS 幂等，类内多测试共用一张演示表 */
    @BeforeEach
    void ensureTable() {
        demo.ensureTable();
    }

    /**
     * 【文章 27-16】唯一 id：900000 起步 + nanoTime 派生 + 测试内偏移，
     * 避开种子数据与类内其他测试的行（表到 @AfterAll 才 drop，行跨测试共存）。
     */
    private long freshId() {
        return 900_000L + System.nanoTime() % 1_000_000L;
    }

    /**
     * 【文章 27-16】单线程裁决语义：足够→true 且余量正确；不足→false 且分毫不动。
     *
     * <p>语法点：UPDATE ... SET stock=stock-n WHERE id=? AND stock&gt;=n 的
     * 影响行数是唯一裁决（1=成功，0=拒绝）；SET stock=stock-? 是自引用表达式，
     * 行锁保护下读改写一步完成——对比 Java 先读再算再写回三步的丢失更新。
     */
    @Test
    void casDecrementSucceedsWhenEnoughAndRejectsWhenShort() {
        long id = freshId();
        demo.insertStock(id, 5);

        assertThat(demo.casDecrement(id, 3)).as("余量 5 扣 3：必须成功").isTrue();
        assertThat(demo.readStock(id)).as("扣减后余量必须是 2").isEqualTo(2);

        assertThat(demo.casDecrement(id, 3)).as("余量 2 扣 3：必须拒绝").isFalse();
        assertThat(demo.readStock(id)).as("拒绝后库存分毫不动（绝不扣成负数）").isEqualTo(2);

        assertThat(demo.casDecrement(id, 2)).as("余量 2 扣 2：恰好扣完必须成功").isTrue();
        assertThat(demo.readStock(id)).as("售罄后余量必须是 0").isEqualTo(0);

        assertThat(demo.casDecrement(id, 1)).as("售罄后再扣：必须拒绝").isFalse();
        assertThat(demo.readStock(id)).as("售罄拒绝后余量停在 0").isEqualTo(0);
    }

    /**
     * 【文章 27-16】行不存在：影响行数 0 的另一种原因——casDecrement 返回 false。
     * readStock 对不存在的行抛 EmptyResultDataAccessException（queryForObject
     * 要求恰好一行），演示场景保证行存在，这里实证"缺行"的失败形态。
     */
    @Test
    void missingRowRejectedAndReadThrows() {
        long id = freshId();

        assertThat(demo.casDecrement(id, 1))
                .as("行不存在：WHERE 双条件不命中，影响行数 0→false").isFalse();
        assertThatThrownBy(() -> demo.readStock(id))
                .as("读不存在的行必须抛 EmptyResultDataAccessException")
                .isInstanceOf(EmptyResultDataAccessException.class);
    }

    /**
     * 【文章 27-16】并发绝不超卖：20 线程同时扣库存 10，恰好 10 个成功、stock==0。
     *
     * <p>语法点：CyclicBarrier 让 20 线程同一时刻放行（最大化并发碰撞）；
     * H2 对命中行加排他锁，并发 UPDATE 串行排队，每个线程拿到锁后重新评估
     * WHERE stock&gt;=1——前 10 个成功扣到 0，后 10 个条件不命中返回 false。
     * 与 Redis Lua check-and-decr 语义等价（AtomicStockService 并发测试同构），
     * 差异在持久性：DB 状态随事务落盘，Redis 宕机丢状态必须以 DB 为准重建。
     * 测试事务已挂起（NOT_SUPPORTED），工作线程的自动提交对主线程可见。
     */
    @Test
    void concurrentDecrementNeverOversells() throws Exception {
        long id = freshId();
        demo.insertStock(id, 10);

        int threads = 20;
        CyclicBarrier barrier = new CyclicBarrier(threads);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<Boolean>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    return demo.casDecrement(id, 1);
                }));
            }
            int successes = 0;
            for (Future<Boolean> future : futures) {
                if (future.get(10, TimeUnit.SECONDS)) {
                    successes++;
                }
            }
            assertThat(successes)
                    .as("20 线程扣库存 10：成功数必须恰好 10（绝不超卖）").isEqualTo(10);
            assertThat(demo.readStock(id))
                    .as("并发扣减后库存必须停在 0，绝不出现负数").isEqualTo(0);
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * 【文章 27-16】建表幂等：IF NOT EXISTS 重复调用不报错，已有数据分毫不动。
     * 语法点：CREATE TABLE IF NOT EXISTS 是纯增量 DDL——不碰 schema.sql、
     * 不 DROP 已有表，与业务表物理隔离。
     */
    @Test
    void ensureTableIsIdempotentAndPreservesData() {
        long id = freshId();
        demo.insertStock(id, 7);

        demo.ensureTable();
        demo.ensureTable();

        assertThat(demo.readStock(id)).as("重复建表后已有数据必须原样保留").isEqualTo(7);
    }

    /** 【文章 27-16】类级清场：DROP 演示表（H2 命名内存库跨上下文共享，绝不残留） */
    @AfterAll
    void dropDemoTable() {
        demo.dropTable();
    }
}