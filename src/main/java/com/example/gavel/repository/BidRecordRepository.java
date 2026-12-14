package com.example.gavel.repository;

import com.example.gavel.entity.BidRecord;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

import java.sql.PreparedStatement;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/**
 * 【文章 27-16】出价流水仓储：bid_record 表的唯一数据访问入口。
 *
 * <p>业务作用：M2 出价落库、排行榜/历史缓存回源，M3 落槌取最高出价。
 * 本仓储刻意不提供 update/delete——流水只增不改不删，
 * API 面直接封死篡改路径，拍卖证据链的完整性由接口设计保证。
 *
 * <p>语法机制：@Repository 注册 + 异常翻译；构造器注入 final JdbcTemplate；
 * 手写 RowMapper；排序查询一律"金额 DESC + id ASC"双键——
 * 同额出价先出价者优先（id 小者在前），单键排序在同额时顺序不确定，
 * 会导致"谁领先"的判定随执行计划漂移。
 */
@Repository
public class BidRecordRepository {

    /** 查询列清单常量：与 schema.sql 列一一对应，SELECT 共用防漂移 */
    private static final String COLUMNS = "id, lot_id, user_id, amount, created_at";

    /**
     * 【文章 27-16】手写行映射器：ResultSet 一行 → BidRecord。
     * amount 用 getBigDecimal 精确读取 DECIMAL(12,2)；
     * created_at 走 getObject(col, LocalDateTime.class) 原生 java.time 映射。
     */
    private static final RowMapper<BidRecord> ROW_MAPPER = (rs, rowNum) -> {
        BidRecord record = new BidRecord();
        record.setId(rs.getLong("id"));
        record.setLotId(rs.getLong("lot_id"));
        record.setUserId(rs.getLong("user_id"));
        record.setAmount(rs.getBigDecimal("amount"));
        record.setCreatedAt(rs.getObject("created_at", LocalDateTime.class));
        return record;
    };

    /** 唯一依赖：JDBC 门面 */
    private final JdbcTemplate jdbc;

    /** 【文章 27-16】构造器注入：单构造器自动装配，final 不可变 */
    public BidRecordRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 【文章 27-16】出价落库，返回生成主键。
     * 生成键列名显式指定 new String[]{"id"}（H2 MySQL 模式 DEFAULT 列
     * 被当生成键返回的既有坑）；created_at 交给数据库默认值——
     * 出价时间以服务端为准，客户端时间可伪造。
     * 调用方（M2）保证落库前已通过锁内校验与去重，本层不做业务判断。
     */
    public long insert(BidRecord record) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            PreparedStatement ps = connection.prepareStatement(
                    "INSERT INTO bid_record (lot_id, user_id, amount) VALUES (?, ?, ?)",
                    new String[]{"id"});
            ps.setLong(1, record.getLotId());
            ps.setLong(2, record.getUserId());
            ps.setBigDecimal(3, record.getAmount());
            return ps;
        }, keyHolder);
        return keyHolder.getKey().longValue();
    }

    /**
     * 【文章 27-16】按拍品查全部流水：走 idx_bid_record_lot 索引。
     * 按 id 升序=时间序（自增主键与落库顺序一致），出价历史展示用。
     */
    public List<BidRecord> findByLotId(long lotId) {
        return jdbc.query("SELECT " + COLUMNS + " FROM bid_record WHERE lot_id = ? ORDER BY id",
                ROW_MAPPER, lotId);
    }

    /**
     * 【文章 27-16】按拍品查金额最高的前 N 条：排行榜回源/领先者展示。
     * ORDER BY amount DESC, id ASC：同额先出价者优先（拍卖惯例）。
     * LIMIT ? 参数化绑定（H2 MySQL 模式与 MySQL 都支持占位符 LIMIT），
     * limit 由调用方控制页大小——绝不拼字符串，防注入也防执行计划缓存失效。
     */
    public List<BidRecord> findByLotIdOrderByAmountDesc(long lotId, int limit) {
        return jdbc.query("SELECT " + COLUMNS + " FROM bid_record WHERE lot_id = ? "
                + "ORDER BY amount DESC, id ASC LIMIT ?", ROW_MAPPER, lotId, limit);
    }

    /**
     * 【文章 27-16】取拍品当前最高出价：M3 落槌生成订单的直接输入。
     * LIMIT 1 + Optional：无人出价（流拍）返回 empty，
     * 上层据此走 PASSED 分支而非 NPE。排序双键保证同额判定确定。
     */
    public Optional<BidRecord> findTopByLotId(long lotId) {
        return jdbc.query("SELECT " + COLUMNS + " FROM bid_record WHERE lot_id = ? "
                + "ORDER BY amount DESC, id ASC LIMIT 1", ROW_MAPPER, lotId)
                .stream().findFirst();
    }

    /**
     * 【文章 27-16】统计某用户对某拍品的出价次数：M2 出价频率风控的库侧兜底
     * （Redis 限流是快路径，本计数是慢路径审计）。
     * queryForObject 取单值 COUNT(*)：聚合必返回一行，无需 Optional；
     * COUNT 返回类型声明 Long.class 与 H2/MySQL 的 BIGINT 计数一致。
     */
    public int countByLotIdAndUserId(long lotId, long userId) {
        Long count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM bid_record WHERE lot_id = ? AND user_id = ?",
                Long.class, lotId, userId);
        return count == null ? 0 : count.intValue();
    }
}