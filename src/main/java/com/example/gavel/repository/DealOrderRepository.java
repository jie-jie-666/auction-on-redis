package com.example.gavel.repository;

import com.example.gavel.entity.DealOrder;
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
 * 【文章 27-16】成交订单仓储：deal_order 表的唯一数据访问入口。
 *
 * <p>业务作用：M3 落槌生成订单、支付/关单推进状态、超时单兜底扫描（预留）；
 * M4 "我的订单"列表。orderNo 唯一约束是防重的最后防线——
 * 即使令牌校验被绕过，重复订单号也会被数据库拒绝。
 *
 * <p>语法机制：@Repository 注册 + 异常翻译；构造器注入 final JdbcTemplate；
 * 手写 RowMapper；findByStatusAndPayDeadlineBefore 用"状态+时间"复合条件
 * 精准捞出"该关而未关"的订单——延时消息丢失时的第二道保险
 * （预留能力，主代码当前无驻留定时调用方，仅测试覆盖）。
 */
@Repository
public class DealOrderRepository {

    /** 查询列清单常量：与 schema.sql 列一一对应，SELECT 共用防漂移 */
    private static final String COLUMNS =
            "id, order_no, lot_id, user_id, amount, status, pay_deadline, created_at";

    /**
     * 【文章 27-16】手写行映射器：ResultSet 一行 → DealOrder。
     * amount getBigDecimal 精确读取；pay_deadline 可空，
     * getObject(col, LocalDateTime.class) 对 NULL 返回 null 不 NPE。
     */
    private static final RowMapper<DealOrder> ROW_MAPPER = (rs, rowNum) -> {
        DealOrder order = new DealOrder();
        order.setId(rs.getLong("id"));
        order.setOrderNo(rs.getString("order_no"));
        order.setLotId(rs.getLong("lot_id"));
        order.setUserId(rs.getLong("user_id"));
        order.setAmount(rs.getBigDecimal("amount"));
        order.setStatus(rs.getString("status"));
        order.setPayDeadline(rs.getObject("pay_deadline", LocalDateTime.class));
        order.setCreatedAt(rs.getObject("created_at", LocalDateTime.class));
        return order;
    };

    /** 唯一依赖：JDBC 门面 */
    private final JdbcTemplate jdbc;

    /** 【文章 27-16】构造器注入：单构造器自动装配，final 不可变 */
    public DealOrderRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 【文章 27-16】落槌生成订单，返回生成主键。
     * 生成键列名显式指定 new String[]{"id"}（H2 MySQL 模式 DEFAULT 列
     * 被当生成键返回的既有坑）；status/created_at 交给数据库默认值
     * （UNPAID/CURRENT_TIMESTAMP），pay_deadline 由调用方按支付窗口计算传入。
     * 与拍品置 DEAL 同事务（M3 编排），保证"一槌一单"不出现半成交态。
     */
    public long insert(DealOrder order) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            PreparedStatement ps = connection.prepareStatement(
                    "INSERT INTO deal_order (order_no, lot_id, user_id, amount, pay_deadline) "
                            + "VALUES (?, ?, ?, ?, ?)",
                    new String[]{"id"});
            ps.setString(1, order.getOrderNo());
            ps.setLong(2, order.getLotId());
            ps.setLong(3, order.getUserId());
            ps.setBigDecimal(4, order.getAmount());
            ps.setObject(5, order.getPayDeadline());
            return ps;
        }, keyHolder);
        return keyHolder.getKey().longValue();
    }

    /** 【文章 27-16】按主键查订单：内部关联/延时消息体回查；Optional 显式空分支 */
    public Optional<DealOrder> findById(long id) {
        return jdbc.query("SELECT " + COLUMNS + " FROM deal_order WHERE id = ?",
                ROW_MAPPER, id).stream().findFirst();
    }

    /**
     * 【文章 27-16】按对外订单号查订单：客服/对账的预留检索路径（支付/关单主链路走 findById(orderId)，本方法当前仅测试覆盖）。
     * UNIQUE 约束保证至多一行；查无返回 empty 由上层翻译为"订单不存在"。
     */
    public Optional<DealOrder> findByOrderNo(String orderNo) {
        return jdbc.query("SELECT " + COLUMNS + " FROM deal_order WHERE order_no = ?",
                ROW_MAPPER, orderNo).stream().findFirst();
    }

    /**
     * 【文章 27-16】按竞得人查订单："我的订单"列表，走 idx_deal_order_user 索引。
     * 按 id 降序=最新成交在前，符合用户查看习惯。
     */
    public List<DealOrder> findByUserId(long userId) {
        return jdbc.query("SELECT " + COLUMNS + " FROM deal_order WHERE user_id = ? ORDER BY id DESC",
                ROW_MAPPER, userId);
    }

    /**
     * 【文章 27-16】推进订单状态（UNPAID→PAID/CLOSED），返回影响行数。
     * 只 SET status 单列最小化写面；返回 0 说明订单不存在，调用方必须检查。
     * 幂等提示：重复关单/重复支付回调场景，上层应先查状态再更新，
     * 或接受"影响行数 0/1"作为幂等判定依据。
     */
    public int updateStatus(long id, String status) {
        return jdbc.update("UPDATE deal_order SET status = ? WHERE id = ?", status, id);
    }

    /**
     * 【文章 27-16】捞"指定状态且支付截止已过"的订单：超时关单兜底扫描。
     * 主路径是延时队列 ORDER_CLOSE 到点消费；消息丢失/消费失败时，用本方法
     * 扫 UNPAID 且 pay_deadline < now 的漏网订单补关——双保险设计
     * （预留能力，主代码当前无 @Scheduled 驻留调用方，仅测试覆盖）。
     * 时间参数 LocalDateTime 直接 setObject 绑定，严格小于（<）不含临界点，
     * 截止当秒的订单留给下一轮，避免与正在支付的请求竞态。
     */
    public List<DealOrder> findByStatusAndPayDeadlineBefore(String status, LocalDateTime deadline) {
        return jdbc.query("SELECT " + COLUMNS + " FROM deal_order "
                + "WHERE status = ? AND pay_deadline < ? ORDER BY id",
                ROW_MAPPER, status, deadline);
    }
}