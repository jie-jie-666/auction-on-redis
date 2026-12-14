package com.example.gavel.repository;

import com.example.gavel.entity.Lot;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.sql.PreparedStatement;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/**
 * 【文章 27-16】拍品仓储：lot 表的唯一数据访问入口，全平台读写最热的表。
 *
 * <p>业务作用：M1 详情缓存回源、M2 出价推进当前价、M3 落槌置成交状态，
 * 全部经由本仓储。三个 update 方法各自只 SET 一列——把写面收窄到单列，
 * 是并发场景防"丢失更新"的第一道纪律（第二道是 M2 的分布式锁）。
 *
 * <p>语法机制：@Repository 注册 + 异常翻译；构造器注入 final JdbcTemplate；
 * 手写 RowMapper 显式映射 11 列；DECIMAL 列用 getBigDecimal 精确读取，
 * 绝不经过 double 中转（浮点会丢分位）。
 */
@Repository
public class LotRepository {

    /** 查询列清单常量：与 schema.sql 的 11 列一一对应，SELECT 共用防漂移 */
    private static final String COLUMNS =
            "id, session_id, category_id, title, description, start_price, "
                    + "current_price, status, random_code, created_at, updated_at";

    /**
     * 【文章 27-16】手写行映射器：ResultSet 一行 → Lot。
     * 金额 getBigDecimal：DECIMAL(12,2) 精确十进制直达 BigDecimal，零精度损失；
     * description 可空 getString 天然返回 null；时间列 getObject(col, LocalDateTime.class)
     * 走 JDBC 4.2 原生 java.time 映射。static final 无状态线程安全。
     */
    private static final RowMapper<Lot> ROW_MAPPER = (rs, rowNum) -> {
        Lot lot = new Lot();
        lot.setId(rs.getLong("id"));
        lot.setSessionId(rs.getLong("session_id"));
        lot.setCategoryId(rs.getLong("category_id"));
        lot.setTitle(rs.getString("title"));
        lot.setDescription(rs.getString("description"));
        lot.setStartPrice(rs.getBigDecimal("start_price"));
        lot.setCurrentPrice(rs.getBigDecimal("current_price"));
        lot.setStatus(rs.getString("status"));
        lot.setRandomCode(rs.getString("random_code"));
        lot.setCreatedAt(rs.getObject("created_at", LocalDateTime.class));
        lot.setUpdatedAt(rs.getObject("updated_at", LocalDateTime.class));
        return lot;
    };

    /** 唯一依赖：JDBC 门面 */
    private final JdbcTemplate jdbc;

    /** 【文章 27-16】构造器注入：单构造器自动装配，final 不可变 */
    public LotRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 【文章 27-16】按主键查拍品：M1 缓存未命中时的回源主路径。
     * Optional 表达"拍品可能不存在"——布隆过滤器放行后仍可能查空
     * （布隆有误判率），空分支必须写空值缓存防穿透。
     */
    public Optional<Lot> findById(long id) {
        return jdbc.query("SELECT " + COLUMNS + " FROM lot WHERE id = ?",
                ROW_MAPPER, id).stream().findFirst();
    }

    /** 【文章 27-16】全量拍品：按 id 升序保证确定性；管理/预热场景用 */
    public List<Lot> findAll() {
        return jdbc.query("SELECT " + COLUMNS + " FROM lot ORDER BY id", ROW_MAPPER);
    }

    /**
     * 【文章 27-16】按场次查拍品：走 idx_lot_session 索引。
     * M1 场次索引（SESSION_INDEX）缓存回源、场次详情页列表的数据源。
     */
    public List<Lot> findBySessionId(long sessionId) {
        return jdbc.query("SELECT " + COLUMNS + " FROM lot WHERE session_id = ? ORDER BY id",
                ROW_MAPPER, sessionId);
    }

    /** 【文章 27-16】按分类查拍品：按类浏览页数据源；分类维度无索引，表规模内可接受 */
    public List<Lot> findByCategoryId(long categoryId) {
        return jdbc.query("SELECT " + COLUMNS + " FROM lot WHERE category_id = ? ORDER BY id",
                ROW_MAPPER, categoryId);
    }

    /**
     * 【文章 27-16】新建拍品，返回生成主键。
     * 生成键列名显式指定 new String[]{"id"}——H2 MySQL 模式会把
     * created_at/updated_at 等 DEFAULT 列当生成键返回（既有坑），
     * 泛化写法取键即错。两个时间列与 status 交给数据库默认值；
     * current_price 初始等于 start_price 由调用方装配（业务约定）；
     * random_code 建拍品时生成（UUID 去横线），M1 预热 RANDOM_CODE+lotId→randomCode
     * 映射键（lotId→码，绝非码→lotId 反查；预热优先用 DB 现值，
     * DB 为 null 才生成并 updateRandomCode 回写），详情接口绝不返回该码。
     */
    public long insert(Lot lot) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            PreparedStatement ps = connection.prepareStatement(
                    "INSERT INTO lot (session_id, category_id, title, description, "
                            + "start_price, current_price, random_code) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?)",
                    new String[]{"id"});
            ps.setLong(1, lot.getSessionId());
            ps.setLong(2, lot.getCategoryId());
            ps.setString(3, lot.getTitle());
            ps.setString(4, lot.getDescription());
            ps.setBigDecimal(5, lot.getStartPrice());
            ps.setBigDecimal(6, lot.getCurrentPrice());
            ps.setString(7, lot.getRandomCode());
            return ps;
        }, keyHolder);
        return keyHolder.getKey().longValue();
    }

    /**
     * 【文章 27-16】推进当前最高价，返回影响行数。
     * 只 SET current_price 与 updated_at 两列：出价是最高频写操作，
     * 写面越窄并发覆盖风险越小。调用方（M2）必须在分布式锁内
     * 完成"读-比-写"，本方法不做金额比较——数据访问层不掺业务规则，
     * 职责分离让锁边界清晰可审计。updated_at 用 CURRENT_TIMESTAMP
     * 由数据库打时间戳，供 M1 判断缓存陈旧度。
     */
    public int updateCurrentPrice(long id, BigDecimal currentPrice) {
        return jdbc.update("UPDATE lot SET current_price = ?, updated_at = CURRENT_TIMESTAMP "
                + "WHERE id = ?", currentPrice, id);
    }

    /**
     * 【文章 27-16】推进拍品状态（ON_VIEW→BIDDING→DEAL/PASSED），返回影响行数。
     * 落槌置 DEAL 与生成订单必须在同一事务（M3 编排），
     * 本方法只负责单列更新，事务边界由上层 @Transactional 声明。
     */
    public int updateStatus(long id, String status) {
        return jdbc.update("UPDATE lot SET status = ?, updated_at = CURRENT_TIMESTAMP "
                + "WHERE id = ?", status, id);
    }

    /**
     * 【文章 27-16】更新对外随机短码，返回影响行数。
     * 短码轮换（疑似被爬时换码）场景：键名由 lotId 拼成、不随换码变化，
     * 本方法回写 DB 后由 M1 用新码 SET 覆盖 RANDOM_CODE+lotId 键的值
     * （同事务编排，M1 职责），防止换码窗口内出价校验断链。
     */
    public int updateRandomCode(long id, String randomCode) {
        return jdbc.update("UPDATE lot SET random_code = ?, updated_at = CURRENT_TIMESTAMP "
                + "WHERE id = ?", randomCode, id);
    }
}