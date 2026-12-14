package com.example.gavel.settlement;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 【文章 27-16】结算页视图对象：confirmSettlement 异步编排组装的最终载荷。
 *
 * <p>【四问·是什么】结算确认页一次性展示所需的全部字段：订单标识/拍品信息/
 * 买家信息/金额/状态/支付截止/一次性支付令牌。由 SettlementService 并行查
 * DealOrder、Lot、GavelUser 三源后组装，经 Result.data 返回前端。
 *
 * <p>【四问·为什么需要它】三个实体各有十几个字段，直接回实体列表会让前端
 * 自己拼装、且暴露内部字段（Lot.randomCode 是防遍历短码，冻结契约严禁出网；
 * GavelUser.passwordHash 是摘要）。VO 按页面需要裁剪白名单字段，
 * 敏感字段从结构上不存在。不用 VO 并非不能渲染，而是契约失控+泄露面扩大。
 *
 * <p>【四问·替代方案】只列同等或更优：
 * <ol>
 *   <li><b>Map 拼装</b>（同等但不推荐）：运行期等价，键名无编译期检查；
 *       VO 的 getter 让字段契约显式可审计，前端联调按类型对齐。</li>
 *   <li><b>GraphQL 按需查询</b>（更优的演进方向）：前端声明字段集，
 *       服务端按需组装，彻底消灭"多接口拼页面"；代价是引入新查询栈，
 *       本平台 REST 契约下 VO 是最直接形态。</li>
 * </ol>
 *
 * <p>【四问·边界与代价】orderToken 是一次性支付凭证（TTL 30 分钟），
 * 随结算页下发、支付时经 COMPARE_AND_DEL 校验即消费——VO 是它的唯一出口。
 * 令牌泄露即可替本人支付（支付是"给拍卖行送钱"，冒用动机弱，但仍是凭证），
 * HTTPS 与 30 分钟短时效是边界防线。VO 不进 Redis 缓存（页面数据实时组装），
 * 但保持非 final POJO 形态与全平台载荷一致，随时可缓存。
 *
 * <p>语法机制：金额 BigDecimal（DECIMAL(12,2) 精确对应，浮点会丢分位）；
 * 时间 LocalDateTime（全平台统一服务端时区）；包装类型 Long 允许 null
 * （装配前/缺省语义），基本类型做不到。无参构造 + getter/setter 是
 * Jackson 标准绑定形态，MVC 出网序列化按 getter 推导字段名。
 */
public class SettlementVO {

    /** 订单主键：支付请求回传它定位订单（内部 id 经结算页已授权暴露给本人） */
    private Long orderId;

    /** 对外订单号：客服/对账凭证，页面展示用 */
    private String orderNo;

    /** 成交拍品 id：页面跳转拍品详情用 */
    private Long lotId;

    /** 拍品标题：结算页主展示文本（如"青釉缠枝莲纹瓶"） */
    private String lotTitle;

    /** 拍品描述：品相/年代说明，可空——前端判 null 渲染 */
    private String lotDescription;

    /** 应付金额：落槌瞬间的最高出价，生成后不可变；BigDecimal 精确到分 */
    private BigDecimal amount;

    /** 订单状态：UNPAID 待支付 / PAID 已支付 / CLOSED 超时关闭；页面按状态渲染按钮 */
    private String status;

    /** 支付截止时间：超时未付订单将被延时队列关闭（M3），页面倒计时依据 */
    private LocalDateTime payDeadline;

    /** 竞得人 id：归属校验已通过（只能结算本人订单），页面展示买家信息用 */
    private Long buyerId;

    /** 竞得人昵称：结算页"买家"栏展示 */
    private String buyerNickname;

    /** 一次性支付令牌（UUID，TTL 30 分钟）：支付请求必须携带，COMPARE_AND_DEL 校验即消费防重放 */
    private String orderToken;

    /** 【文章 27-16】无参构造：Jackson 反序列化入口（测试读回响应体需要） */
    public SettlementVO() {
    }

    /** 【文章 27-16】订单主键访问器 */
    public Long getOrderId() {
        return orderId;
    }

    /** 【文章 27-16】订单主键设置器：装配用 */
    public void setOrderId(Long orderId) {
        this.orderId = orderId;
    }

    /** 【文章 27-16】订单号访问器 */
    public String getOrderNo() {
        return orderNo;
    }

    /** 【文章 27-16】订单号设置器：装配用 */
    public void setOrderNo(String orderNo) {
        this.orderNo = orderNo;
    }

    /** 【文章 27-16】拍品 id 访问器 */
    public Long getLotId() {
        return lotId;
    }

    /** 【文章 27-16】拍品 id 设置器：装配用 */
    public void setLotId(Long lotId) {
        this.lotId = lotId;
    }

    /** 【文章 27-16】拍品标题访问器 */
    public String getLotTitle() {
        return lotTitle;
    }

    /** 【文章 27-16】拍品标题设置器：装配用 */
    public void setLotTitle(String lotTitle) {
        this.lotTitle = lotTitle;
    }

    /** 【文章 27-16】拍品描述访问器：可空 */
    public String getLotDescription() {
        return lotDescription;
    }

    /** 【文章 27-16】拍品描述设置器：装配用 */
    public void setLotDescription(String lotDescription) {
        this.lotDescription = lotDescription;
    }

    /** 【文章 27-16】金额访问器：BigDecimal 精确值 */
    public BigDecimal getAmount() {
        return amount;
    }

    /** 【文章 27-16】金额设置器：装配用 */
    public void setAmount(BigDecimal amount) {
        this.amount = amount;
    }

    /** 【文章 27-16】状态访问器 */
    public String getStatus() {
        return status;
    }

    /** 【文章 27-16】状态设置器：装配用 */
    public void setStatus(String status) {
        this.status = status;
    }

    /** 【文章 27-16】支付截止访问器 */
    public LocalDateTime getPayDeadline() {
        return payDeadline;
    }

    /** 【文章 27-16】支付截止设置器：装配用 */
    public void setPayDeadline(LocalDateTime payDeadline) {
        this.payDeadline = payDeadline;
    }

    /** 【文章 27-16】买家 id 访问器 */
    public Long getBuyerId() {
        return buyerId;
    }

    /** 【文章 27-16】买家 id 设置器：装配用 */
    public void setBuyerId(Long buyerId) {
        this.buyerId = buyerId;
    }

    /** 【文章 27-16】买家昵称访问器 */
    public String getBuyerNickname() {
        return buyerNickname;
    }

    /** 【文章 27-16】买家昵称设置器：装配用 */
    public void setBuyerNickname(String buyerNickname) {
        this.buyerNickname = buyerNickname;
    }

    /** 【文章 27-16】支付令牌访问器：前端支付请求回传的契约字段 */
    public String getOrderToken() {
        return orderToken;
    }

    /** 【文章 27-16】支付令牌设置器：装配用 */
    public void setOrderToken(String orderToken) {
        this.orderToken = orderToken;
    }
}