package com.example.gavel.repository;

import com.example.gavel.entity.AuctionSession;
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
 * 【文章 27-16】拍卖场次仓储：auction_session 表的唯一数据访问入口。
 *
 * <p>业务作用：按状态捞场次（SCHEDULED 待开拍清单，预留查询能力），
 * 落槌收官用 updateStatus 单点推进状态机（SCHEDULED→ENDED）；M1 场次索引缓存
 * 以场次为键组织拍品集合。状态更新收敛为一个方法，
 * 避免各模块自写 UPDATE 造成状态流转路径失控。
 *
 * <p>语法机制：@Repository 注册 + 异常翻译；构造器注入 final JdbcTemplate；
 * 手写 RowMapper 显式列映射；update 类方法返回 int 影响行数——
 * 0 行意味着目标不存在或状态未变，调用方据此判断操作是否真实生效。
 */
@Repository
public class AuctionSessionRepository {

    /** 查询列清单常量：与 schema.sql 列一一对应，SELECT 共用防漂移 */
    private static final String COLUMNS =
            "id, title, start_time, end_time, status, created_at";

    /**
     * 【文章 27-16】手写行映射器：ResultSet 一行 → AuctionSession。
     * start_time/end_time 可空（schema 未加 NOT NULL），
     * getObject(col, LocalDateTime.class) 对 NULL 返回 null 不 NPE；
     * status 有 DEFAULT 'SCHEDULED'，getString 必非空。
     */
    private static final RowMapper<AuctionSession> ROW_MAPPER = (rs, rowNum) -> {
        AuctionSession session = new AuctionSession();
        session.setId(rs.getLong("id"));
        session.setTitle(rs.getString("title"));
        session.setStartTime(rs.getObject("start_time", LocalDateTime.class));
        session.setEndTime(rs.getObject("end_time", LocalDateTime.class));
        session.setStatus(rs.getString("status"));
        session.setCreatedAt(rs.getObject("created_at", LocalDateTime.class));
        return session;
    };

    /** 唯一依赖：JDBC 门面 */
    private final JdbcTemplate jdbc;

    /** 【文章 27-16】构造器注入：单构造器自动装配，final 不可变 */
    public AuctionSessionRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 【文章 27-16】按主键查场次：落槌前存在性校验、门闩/信号量键后缀校验。
     * Optional 显式表达空分支，查无场次由上层拒绝请求。
     */
    public Optional<AuctionSession> findById(long id) {
        return jdbc.query("SELECT " + COLUMNS + " FROM auction_session WHERE id = ?",
                ROW_MAPPER, id).stream().findFirst();
    }

    /** 【文章 27-16】全量场次：按开拍时间升序——日程表展示的自然顺序 */
    public List<AuctionSession> findAll() {
        return jdbc.query("SELECT " + COLUMNS + " FROM auction_session ORDER BY start_time, id",
                ROW_MAPPER);
    }

    /**
     * 【文章 27-16】按状态捞场次（如 SCHEDULED 待开拍清单）：开拍由门闩倒计时驱动、
     * 落槌由 SESSION_END 延时消息驱动，均不扫状态列；本方法为预留查询能力，
     * 主代码当前无驻留调用方（测试覆盖）。状态列无索引但表规模小（场次是低频少量数据），
     * 全表扫描成本可忽略——不为低频查询盲目加索引也是生产判断。
     */
    public List<AuctionSession> findByStatus(String status) {
        return jdbc.query("SELECT " + COLUMNS
                        + " FROM auction_session WHERE status = ? ORDER BY start_time, id",
                ROW_MAPPER, status);
    }

    /**
     * 【文章 27-16】新建场次，返回生成主键。
     * 生成键列名显式指定 new String[]{"id"}（H2 MySQL 模式 DEFAULT 列
     * 被当生成键返回的既有坑）；created_at/status 交给数据库默认值，
     * 时间窗 start_time/end_time 可空由业务排期后补。
     * setObject 直接绑定 LocalDateTime：JDBC 4.2 原生支持，无需 Timestamp 中转。
     */
    public long insert(AuctionSession session) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            PreparedStatement ps = connection.prepareStatement(
                    "INSERT INTO auction_session (title, start_time, end_time) VALUES (?, ?, ?)",
                    new String[]{"id"});
            ps.setString(1, session.getTitle());
            ps.setObject(2, session.getStartTime());
            ps.setObject(3, session.getEndTime());
            return ps;
        }, keyHolder);
        return keyHolder.getKey().longValue();
    }

    /**
     * 【文章 27-16】推进场次状态，返回影响行数。
     * 单点 UPDATE 而非"读对象→改字段→整行写回"：后者会把并发期间
     * 其他字段的变更覆盖掉（丢失更新），只 SET 目标列最小化写面。
     * 返回 0 说明场次不存在——调用方必须检查，静默忽略等于状态机空转。
     */
    public int updateStatus(long id, String status) {
        return jdbc.update("UPDATE auction_session SET status = ? WHERE id = ?", status, id);
    }
}