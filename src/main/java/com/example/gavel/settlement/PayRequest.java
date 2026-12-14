package com.example.gavel.settlement;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

/**
 * 【文章 27-16】支付请求体：POST /api/settlement/pay 的 JSON 绑定目标。
 *
 * <p>【四问·是什么】支付入参 DTO，两个字段：orderId（付哪单）+
 * orderToken（结算页下发的一次性凭证）。前端从 SettlementVO 取这两个值回传。
 *
 * <p>【四问·为什么需要它】支付是资金敏感写操作，入参必须白名单收窄：
 * 若直接收 DealOrder 实体，调用方可提交 amount/status 等字段——
 * 恶意改价/改状态就是资金事故（批量赋值漏洞）。DTO 只允许"哪单+凭证"，
 * 金额以数据库订单为准、状态由服务端状态机推进，客户端说了不算。
 *
 * <p>【四问·替代方案】只列同等或更优：
 * <ol>
 *   <li><b>路径变量 orderId + 头携带令牌</b>（同等）：REST 风格也常见；
 *       本平台写操作统一 JSON 请求体契约（与登录同构），前端一套提交逻辑。</li>
 *   <li><b>服务端会话存令牌</b>（同等）：令牌不下发、支付时服务端自取，
 *       少一个字段；但无状态 API 轨不依赖会话，显式回传让"校验即消费"
 *       的凭证流可见可审计，且多标签页各自令牌互不干扰。</li>
 * </ol>
 *
 * <p>【四问·边界与代价】格式校验（非空）由 @Valid 触发，失败经
 * GlobalExceptionHandler 回 code=400；令牌真伪/一次性消费是 SettlementService
 * 经 COMPARE_AND_DEL 的职责，DTO 不碰业务正确性。
 *
 * <p>语法机制：@NotNull 用于 Long（拒 null；数字 0 是合法值但订单 id 从 1 起，
 * 不存在性由仓储 Optional 空分支翻译 404）；@NotBlank 用于 String
 * （null/空串/纯空白全拒）。注解需配合 Controller 参数上的 @Valid 才执行。
 */
public class PayRequest {

    /** 订单主键：必填。付哪单——服务端还会校验归属（只能付本人订单） */
    @NotNull(message = "订单 id 不能为空")
    private Long orderId;

    /** 一次性支付令牌：必填非空白。结算页下发，COMPARE_AND_DEL 校验即消费 */
    @NotBlank(message = "支付令牌不能为空")
    private String orderToken;

    /** 【文章 27-16】无参构造：Jackson 反序列化入口 */
    public PayRequest() {
    }

    /** 【文章 27-16】订单 id 访问器 */
    public Long getOrderId() {
        return orderId;
    }

    /** 【文章 27-16】订单 id 设置器：Jackson 绑定用 */
    public void setOrderId(Long orderId) {
        this.orderId = orderId;
    }

    /** 【文章 27-16】支付令牌访问器 */
    public String getOrderToken() {
        return orderToken;
    }

    /** 【文章 27-16】支付令牌设置器：Jackson 绑定用 */
    public void setOrderToken(String orderToken) {
        this.orderToken = orderToken;
    }
}