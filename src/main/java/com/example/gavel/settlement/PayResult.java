package com.example.gavel.settlement;

/**
 * 【文章 27-16】支付结果载荷：payOrder 的返回 DTO，显式区分"本次支付"与"幂等命中"。
 *
 * <p>【四问·是什么】支付接口的 Result.data 内容，四个字段：
 * orderId（付的哪单）、status（支付后订单状态，成功路径恒 PAID）、
 * alreadyProcessed（true=本次请求没有推进状态，订单此前已是 PAID——幂等命中；
 * false=本次请求真正完成了 UNPAID→PAID 的状态推进）、message（前端提示文案）。
 *
 * <p>【四问·为什么需要它】支付是资金敏感操作，网络重试/用户双击/回调重发
 * 都会产生重复请求。重复请求不能报错（用户看到"支付失败"会恐慌性重试），
 * 也不能静默当成新支付（对账会多出流水）。幂等语义必须显式出网：
 * alreadyProcessed 让前端区分"支付成功"与"已支付过，无需重复操作"两种提示，
 * 对账系统也能据此区分真实支付流水与幂等命中。只回一个"成功"布尔并非不能工作，
 * 而是把"是否真的扣了款"的信息丢掉了——资金场景信息缺失即事故隐患。
 *
 * <p>【四问·替代方案】只列同等或更优：
 * <ol>
 *   <li><b>HTTP 状态码区分</b>（同等但不合平台契约）：200=新支付、
 *       208 Already Reported=幂等命中，语义也清晰；但本平台 HTTP 恒 200、
 *       成败由 Result.code 表达（冻结契约），业务细分只能进 data 字段。</li>
 *   <li><b>支付流水表 + 唯一请求号</b>（生产更优的演进方向）：每次支付
 *       请求带全局唯一 requestId，流水表 UNIQUE(requestId) 让幂等判定
 *       持久化且可审计（重启不丢）；本 DTO 的 alreadyProcessed 是该体系里
 *       "命中已有流水"的出网表达，两者不冲突，规模扩大后叠加。</li>
 * </ol>
 *
 * <p>【四问·边界与代价】alreadyProcessed=true 的两条来路（见 SettlementService.payOrder）：
 * ①状态门禁发现订单已 PAID（新令牌重复支付）；②updateStatus 影响行数 0
 * （读-比-写窗口内订单被并发处理/删除）。两条路都回"已处理"而非报错——
 * 幂等的定义就是"重复执行与执行一次效果相同"。status 字段回 PAID 是
 * 服务端状态机推进后的权威值，客户端提交的任何状态字段都不被采信
 * （PayRequest 白名单里根本没有 status）。
 *
 * <p>语法机制：boolean 基本类型的 getter 按 JavaBean 规范是 isXxx()，
 * Jackson 据此推导出 JSON 字段名 alreadyProcessed（不是 isAlreadyProcessed）；
 * 这里该字段本来就要出网，与 Result 外壳里必须 @JsonIgnore 屏蔽的
 * isSuccess() 情形不同——那边是便捷方法冒充属性，这边是真实契约字段。
 * 包装类型 Long 允许 null（装配前语义），无参构造 + getter/setter 是
 * Jackson 标准绑定形态，测试读回响应体反序列化需要。
 */
public class PayResult {

    /** 订单主键：与请求回传的 orderId 一致，前端据此定位订单刷新状态 */
    private Long orderId;

    /** 支付后订单状态：成功路径恒 PAID（服务端状态机权威值，客户端说了不算） */
    private String status;

    /** 幂等命中标记：true=订单此前已支付/已处理，本次请求未推进状态；false=本次真正完成支付 */
    private boolean alreadyProcessed;

    /** 前端提示文案："支付成功" / "订单已支付，无需重复操作"——两种成功语义不同提示 */
    private String message;

    /** 【文章 27-16】无参构造：Jackson 反序列化入口（测试读回响应体需要） */
    public PayResult() {
    }

    /** 【文章 27-16】全参构造：Service 支付成功后一次装配四个字段 */
    public PayResult(Long orderId, String status, boolean alreadyProcessed, String message) {
        this.orderId = orderId;
        this.status = status;
        this.alreadyProcessed = alreadyProcessed;
        this.message = message;
    }

    /** 【文章 27-16】订单主键访问器 */
    public Long getOrderId() {
        return orderId;
    }

    /** 【文章 27-16】订单主键设置器：装配用 */
    public void setOrderId(Long orderId) {
        this.orderId = orderId;
    }

    /** 【文章 27-16】状态访问器：PAID 权威值 */
    public String getStatus() {
        return status;
    }

    /** 【文章 27-16】状态设置器：装配用 */
    public void setStatus(String status) {
        this.status = status;
    }

    /**
     * 【文章 27-16】幂等标记访问器：boolean 的 JavaBean getter 是 isXxx()，
     * Jackson 出网字段名推导为 alreadyProcessed（契约字段，无需 @JsonIgnore）。
     */
    public boolean isAlreadyProcessed() {
        return alreadyProcessed;
    }

    /** 【文章 27-16】幂等标记设置器：装配用 */
    public void setAlreadyProcessed(boolean alreadyProcessed) {
        this.alreadyProcessed = alreadyProcessed;
    }

    /** 【文章 27-16】提示文案访问器 */
    public String getMessage() {
        return message;
    }

    /** 【文章 27-16】提示文案设置器：装配用 */
    public void setMessage(String message) {
        this.message = message;
    }
}