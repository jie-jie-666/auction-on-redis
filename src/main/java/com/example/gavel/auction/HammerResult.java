package com.example.gavel.auction;

import java.math.BigDecimal;

/**
 * 【文章 27-16】落槌结果：单件拍品落槌后的最小事实投影。
 *
 * <p>业务作用：hammerLot 的返回值——成交（DEAL，带订单信息）、
 * 流拍（PASSED，无订单）、跳过（SKIPPED，已落槌过的幂等命中）。
 * 控制器把它组装进 Result.data，延时消费侧据此计数成交件数。
 *
 * <p>形态决策：非 final POJO（无参构造 + getter/setter），与全平台
 * 实体形态纪律一致（NON_FINAL 类型指纹兼容，将来可作缓存载荷）。
 *
 * <p>语法机制：outcome 用字符串枚举而非 enum——与 Lot.status 的
 * VARCHAR 状态机口径一致（DEAL/PASSED），跨服务 JSON 传输无枚举
 * 版本兼容问题；orderId/orderNo/amount/userId 仅 DEAL 分支非空，
 * 调用方按 outcome 判分支后再取值（PASSED 时取订单字段是逻辑错误）。
 */
public class HammerResult {

    /** 拍品主键：本次落槌的对象 */
    private Long lotId;

    /** 落槌结局：DEAL 成交 / PASSED 流拍 / SKIPPED 幂等跳过（已 DEAL/PASSED） */
    private String outcome;

    /** 订单主键：仅 DEAL 分支非空（deal_order 生成键） */
    private Long orderId;

    /** 对外订单号：仅 DEAL 分支非空（IdService 号段生成，GV 前缀短号） */
    private String orderNo;

    /** 成交价：仅 DEAL 分支非空（最高出价流水的 amount，BigDecimal 精确） */
    private BigDecimal amount;

    /** 竞得人 id：仅 DEAL 分支非空（最高出价流水的 userId） */
    private Long userId;

    /** 【文章 27-16】无参构造：Jackson 反序列化入口（形态纪律统一保留） */
    public HammerResult() {
    }

    /** 【文章 27-16】装配构造器：落槌分支确定后一次给齐 */
    public HammerResult(Long lotId, String outcome, Long orderId, String orderNo,
                        BigDecimal amount, Long userId) {
        this.lotId = lotId;
        this.outcome = outcome;
        this.orderId = orderId;
        this.orderNo = orderNo;
        this.amount = amount;
        this.userId = userId;
    }

    /** 【文章 27-16】拍品主键访问器 */
    public Long getLotId() {
        return lotId;
    }

    /** 【文章 27-16】拍品主键设置器 */
    public void setLotId(Long lotId) {
        this.lotId = lotId;
    }

    /** 【文章 27-16】落槌结局访问器 */
    public String getOutcome() {
        return outcome;
    }

    /** 【文章 27-16】落槌结局设置器 */
    public void setOutcome(String outcome) {
        this.outcome = outcome;
    }

    /** 【文章 27-16】订单主键访问器（仅 DEAL 非空） */
    public Long getOrderId() {
        return orderId;
    }

    /** 【文章 27-16】订单主键设置器 */
    public void setOrderId(Long orderId) {
        this.orderId = orderId;
    }

    /** 【文章 27-16】订单号访问器（仅 DEAL 非空） */
    public String getOrderNo() {
        return orderNo;
    }

    /** 【文章 27-16】订单号设置器 */
    public void setOrderNo(String orderNo) {
        this.orderNo = orderNo;
    }

    /** 【文章 27-16】成交价访问器（仅 DEAL 非空） */
    public BigDecimal getAmount() {
        return amount;
    }

    /** 【文章 27-16】成交价设置器 */
    public void setAmount(BigDecimal amount) {
        this.amount = amount;
    }

    /** 【文章 27-16】竞得人访问器（仅 DEAL 非空） */
    public Long getUserId() {
        return userId;
    }

    /** 【文章 27-16】竞得人设置器 */
    public void setUserId(Long userId) {
        this.userId = userId;
    }
}