package com.example.gavel.demo.rate;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 【文章 27-16】演进 Demo：DB CAS 条件更新扣库存——影响行数是唯一裁决，绝不超卖。
 * （对照：AtomicStockService 的 Redis Lua check-and-decr 快路径；DB 是持久正确性兜底）
 *
 * <p>═══ 类头四问 ═══
 *
 * <p><b>① 为什么用它（不用会怎样）</b>：本类是<b>刻意保留的演进对照</b>，
 * 不是生产组件（生产库存走业务表）。它回答一个问题：不用 Redis，
 * 纯 DB 能不能绝不超卖？能——UPDATE ... SET stock=stock-n WHERE id=? AND
 * stock&gt;=n，"比较+扣减"在一条 SQL 内由行锁原子完成，影响行数 1=扣减成功、
 * 0=余量不足。并发 20 线程扣库存 10，恰好 10 个成功、stock 停在 0，
 * 绝不出现负数。对照 Redis Lua 路线：语义等价，但 DB 状态随事务持久落盘，
 * Redis 宕机/重启不丢——<b>钱/货的最终防线必须是 DB CAS</b>，
 * Redis Lua 是高并发快路径（挡掉绝大多数无效请求），两者是分层不是二选一。
 *
 * <p><b>② 利用 Redis 的什么性质</b>：本类<b>不触 Redis</b>——这正是对照的
 * 意义：展示"同一原子语义在 DB 端的实现"。DB 端利用的是<b>行锁+单语句原子性</b>：
 * UPDATE 对命中行加排他锁，WHERE 条件判断与 SET 扣减在同一条语句内完成，
 * 并发 UPDATE 串行排队，与 Redis 单线程 Lua 的"不被插队"性质同构。
 * 差异在持久性与吞吐：DB 落盘不丢状态但每次扣减走磁盘/连接池，
 * Redis 内存级快但故障丢状态（重建必须以 DB 为准，否则已扣份额凭空恢复→超卖）。
 *
 * <p><b>③ 怎么实现</b>：自建演示表 demo_stock（CREATE TABLE IF NOT EXISTS，
 * 纯增量，不碰 schema.sql 与种子数据）；casDecrement 执行条件 UPDATE，
 * 以影响行数裁决成败；readStock 读余量供断言；dropTable 供测试清场。
 * 表名/列名刻意与业务表隔离——演示数据绝不混进 lot/bid_record。
 *
 * <p><b>④ 同等或更优替代（只列同等或更好，附边界）</b>：
 * <ul>
 *   <li><b>Redis Lua check-and-decr（吞吐更优）</b>：AtomicStockService 即此路线，
 *       内存级原子扣减，高并发快路径；边界是故障丢状态，必须以 DB 为准重建——
 *       两者分层组合（Redis 挡洪峰+DB 兜底）才是完整方案；</li>
 *   <li><b>SELECT ... FOR UPDATE 悲观锁（同等偏重）</b>：先锁行再读再改，
 *       语义等价但多一次往返且锁持有时间更长；单语句条件 UPDATE 更短更简，
 *       需要"扣减前后做复杂业务判断"时才值得升级为悲观锁事务；</li>
 *   <li><b>Redisson RSemaphore（同等偏工程化）</b>：PaddleSemaphoreService
 *       即其封装，带等待通知；资格类配额（非钱货）用它更轻。</li>
 * </ul>
 *
 * <p>语法机制：JdbcTemplate.update 返回 int 影响行数——<b>必查</b>，
 * 这是仓储层冻结纪律（rows!=预期即业务异常）；WHERE stock&gt;=? 把"余量足够"
 * 的判断压进 SQL，Java 侧绝不先 SELECT 判断再 UPDATE（两步之间并发插入，
 * 与 Redis GET+DECRBY 超卖时间线同构的事故）。H2 MySQL 模式支持
 * CREATE TABLE IF NOT EXISTS / DROP TABLE IF EXISTS，语法与 MySQL 一致。
 */
@Component
public class DbCasStockDemo {

    /** 演示表名：与业务表物理隔离，测试结束 dropTable 清场，绝不残留 */
    private static final String TABLE = "demo_stock";

    /** 唯一依赖：JdbcTemplate（Boot 自动装配，与仓储层同一数据源） */
    private final JdbcTemplate jdbcTemplate;

    /** 【文章 27-16】构造器注入：final 不可变，显式可测试 */
    public DbCasStockDemo(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * 【文章 27-16】建演示表：IF NOT EXISTS 幂等，纯增量不碰 schema.sql。
     *
     * <p>语法机制：stock 用 INT NOT NULL——库存语义不允许 NULL（NULL 参与
     * 比较结果是 UNKNOWN，WHERE stock&gt;=n 对 NULL 行永远不命中，
     * 静默"扣不动"比报错更隐蔽）；id 主键由调用方指定（测试用唯一 id）。
     */
    public void ensureTable() {
        jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS " + TABLE
                + " (id BIGINT PRIMARY KEY, stock INT NOT NULL)");
    }

    /**
     * 【文章 27-16】灌入初始库存：INSERT 一行（id 冲突会抛异常，测试保证唯一）。
     *
     * @param id    库存记录 id（测试用 nanoTime 派生唯一值）
     * @param stock 初始库存（≥0）
     */
    public void insertStock(long id, int stock) {
        jdbcTemplate.update("INSERT INTO " + TABLE + " (id, stock) VALUES (?, ?)", id, stock);
    }

    /**
     * 【文章 27-16】CAS 条件扣减：比较+扣减一条 SQL 原子完成，影响行数裁决。
     *
     * <p>业务作用（演进对照）：与 AtomicStockService.tryDecrement 语义等价的
     * DB 端实现——余量足够才扣，绝不扣成负数。并发下 UPDATE 行锁串行化，
     * 20 线程扣库存 10 恰好 10 个 true。
     *
     * <p>语法机制：WHERE id=? AND stock&gt;=? 双条件——id 定位行，stock&gt;=n
     * 把"足够"判断压进语句；SET stock=stock-? 是<b>自引用表达式</b>，
     * 在行锁保护下读改写一步完成（对比 Java 先读再算再写回三步的丢失更新）。
     * 影响行数 0 有两种原因：行不存在或余量不足——演示场景 id 必存在，
     * 0 即"售罄拒绝"；生产代码应区分两者（先查存在性或按业务约定）。
     *
     * @param id 库存记录 id
     * @param n  扣减数量（≥1）
     * @return true=扣减成功（影响行数 1）；false=余量不足（影响行数 0）
     */
    public boolean casDecrement(long id, int n) {
        int rows = jdbcTemplate.update(
                "UPDATE " + TABLE + " SET stock = stock - ? WHERE id = ? AND stock >= ?",
                n, id, n);
        return rows == 1;
    }

    /**
     * 【文章 27-16】读当前余量：断言/对账用。
     *
     * @param id 库存记录 id
     * @return 当前库存（行不存在抛 EmptyResultDataAccessException——演示保证行存在）
     */
    public int readStock(long id) {
        Integer stock = jdbcTemplate.queryForObject(
                "SELECT stock FROM " + TABLE + " WHERE id = ?", Integer.class, id);
        return stock == null ? 0 : stock;
    }

    /**
     * 【文章 27-16】清场：DROP 演示表。测试 @AfterAll 调用，
     * H2 命名内存库跨上下文共享，不清场会把演示表留给后续测试上下文。
     */
    public void dropTable() {
        jdbcTemplate.execute("DROP TABLE IF EXISTS " + TABLE);
    }
}