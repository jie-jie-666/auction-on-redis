package com.example.gavel.entity;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 【文章 27-16】成交订单实体：与 schema.sql 的 deal_order 表逐列对应。
 *
 * <p>业务作用：落槌后竞得人与拍卖行之间的成交凭证。M3 的核心产物——
 * 落槌时取最高出价生成订单，发成交事件（STREAM_DEAL），并把订单投入
 * 延时队列（DELAY_QUEUE）：payDeadline 到点未支付则自动关单释放拍品。
 * M4 的下单防重令牌（ORDER_TOKEN）保证同一竞买人不会重复生成订单。
 *
 * <p>形态决策（实测记录）：record 隐式 final 与 NON_FINAL 类型指纹不兼容
 * （详见 GavelUser 类注释与 EntityJacksonRoundTripTest 实测），故采用非 final POJO。
 *
 * <p>语法机制：orderNo 唯一约束是幂等的最后防线——即使防重令牌失效，
 * 数据库唯一键也能拦住重复订单号。金额 BigDecimal 对应 DECIMAL(12,2)；
 * 时间全部 LocalDateTime（无时区语义，全平台统一服务端时区，
 * 避免跨时区换算引入的边界错误）。
 */
public class DealOrder {

    /** 订单主键（BIGINT AUTO_INCREMENT）：内部关联用，不对外暴露 */
    private Long id;

    /** 对外订单号（VARCHAR(32) UNIQUE）：M2 号段发号器（ID_SEGMENT）生成的全局唯一短号，客服/对账凭它检索，不暴露自增 id（防遍历推算成交量） */
    private String orderNo;

    /** 成交拍品 id（BIGINT）：一槌一单，落槌后拍品状态置 DEAL */
    private Long lotId;

    /** 竞得人 id（BIGINT）：最高出价的竞买人，idx_deal_order_user 索引支撑"我的订单"列表 */
    private Long userId;

    /** 成交价（DECIMAL(12,2)）：落槌瞬间的最高出价，生成后不可变——改价必须走退款/补差流程而非改订单 */
    private BigDecimal amount;

    /** 订单状态（VARCHAR(16) DEFAULT 'UNPAID'）：UNPAID 待支付 → PAID 已支付 / CLOSED 超时关闭；流转由 M3 消费延时消息驱动 */
    private String status;

    /** 支付截止时间（TIMESTAMP）：落槌时间+支付窗口，延时队列的到期依据；findByStatusAndPayDeadlineBefore 供兜底扫描漏关的超时单（消息丢失时的第二道保险；扫描为预留能力，主代码当前无驻留定时调用方） */
    private LocalDateTime payDeadline;

    /** 下单时间（TIMESTAMP DEFAULT CURRENT_TIMESTAMP）：数据库默认值生成，插入时不赋值 */
    private LocalDateTime createdAt;

    /** 【文章 27-16】无参构造：Jackson 反序列化入口（订单缓存/Stream 消息体读回需要） */
    public DealOrder() {
    }

    /** 【文章 27-16】主键访问器：内部关联与延时队列消息体标识 */
    public Long getId() {
        return id;
    }

    /** 【文章 27-16】主键设置器：RowMapper 回填生成键用 */
    public void setId(Long id) {
        this.id = id;
    }

    /** 【文章 27-16】订单号访问器：对外检索/对账的唯一凭证 */
    public String getOrderNo() {
        return orderNo;
    }

    /** 【文章 27-16】订单号设置器：落槌生成订单时由号段发号器赋值 */
    public void setOrderNo(String orderNo) {
        this.orderNo = orderNo;
    }

    /** 【文章 27-16】拍品外键访问器：关单时回查拍品、释放状态用 */
    public Long getLotId() {
        return lotId;
    }

    /** 【文章 27-16】拍品外键设置器：落槌生成订单时指定成交拍品 */
    public void setLotId(Long lotId) {
        this.lotId = lotId;
    }

    /** 【文章 27-16】竞得人外键访问器："我的订单"查询与支付通知对象 */
    public Long getUserId() {
        return userId;
    }

    /** 【文章 27-16】竞得人外键设置器：落槌时取最高出价流水的 userId */
    public void setUserId(Long userId) {
        this.userId = userId;
    }

    /** 【文章 27-16】成交价访问器：支付金额校验基准 */
    public BigDecimal getAmount() {
        return amount;
    }

    /** 【文章 27-16】成交价设置器：仅落槌生成时赋值，此后不可变 */
    public void setAmount(BigDecimal amount) {
        this.amount = amount;
    }

    /** 【文章 27-16】状态访问器：支付/关单前的状态门禁（非 UNPAID 拒绝重复操作） */
    public String getStatus() {
        return status;
    }

    /** 【文章 27-16】状态设置器：装配用；业务流转走仓储 updateStatus 单点更新 */
    public void setStatus(String status) {
        this.status = status;
    }

    /** 【文章 27-16】支付截止访问器：延时队列投递时计算延迟时长 */
    public LocalDateTime getPayDeadline() {
        return payDeadline;
    }

    /** 【文章 27-16】支付截止设置器：落槌时按支付窗口计算写入 */
    public void setPayDeadline(LocalDateTime payDeadline) {
        this.payDeadline = payDeadline;
    }

    /** 【文章 27-16】下单时间访问器：订单档案/对账时间 */
    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    /** 【文章 27-16】下单时间设置器：RowMapper 从数据库默认值列读回 */
    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }
}