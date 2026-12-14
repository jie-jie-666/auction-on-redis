package com.example.gavel.controller;

import com.example.gavel.common.Result;
import com.example.gavel.settlement.PayRequest;
import com.example.gavel.settlement.PayResult;
import com.example.gavel.settlement.SettlementService;
import com.example.gavel.settlement.SettlementVO;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 【文章 27-16】结算控制器：结算页组装与支付两个受保护端点。
 *
 * <p>【四问·是什么】/api/settlement 前缀下的 HTTP 入口：
 * GET /confirm/{orderId} 组装结算页（SettlementVO 含一次性支付令牌），
 * POST /pay 提交支付（PayRequest 回传 orderId+orderToken）。
 * 两个端点都在 TokenInterceptor 保护集内（WebMvcConfig 的
 * /api/settlement/**）——请求到达控制器前身份已确认，
 * UserContext 已存好当前用户，控制器与服务层零认证代码。
 *
 * <p>【四问·为什么需要它】结算/支付是资金敏感操作，必须登录且只能
 * 操作本人订单。认证收敛在拦截器（横切关注点单点），归属校验收敛在
 * 服务层（业务规则单点），控制器只做参数绑定与 Result 包装——
 * 三层各管一段，任何一层都不重复另一层的职责。没有控制器，
 * 服务层的编排与幂等能力无从被 HTTP 客户端触达。
 *
 * <p>【四问·替代方案】只列同等或更优：
 * <ol>
 *   <li><b>RESTful 资源化路径</b>（同等）：POST /api/orders/{id}/payment
 *       把支付建模为订单的子资源，语义同样清晰；本平台按"结算"业务域
 *       聚合路径（/api/settlement/**），保护集一条通配即可覆盖，
 *       拦截器配置更简单。两种风格都正确。</li>
 *   <li><b>GraphQL mutation</b>（更优的演进方向）：payOrder(input) 与
 *       结算页查询同栈声明，前端按需取字段；代价是引入新查询栈，
 *       本平台 REST 契约下控制器是最直接形态。</li>
 * </ol>
 *
 * <p>【四问·边界与代价】
 * <ol>
 *   <li>控制器不读 token 头：身份校验是拦截器职责，这里再读一次
 *       就是重复防线（且两处提取逻辑必然漂移）。服务层经 UserContext
 *       取身份——拦截器 set、afterCompletion remove，闭环在 MVC 链上。</li>
 *   <li>★不暴露建单端点：落槌建单归 M3，本控制器只消费已存在订单
 *       （模块边界冻结）。订单不存在回 404 而非顺手创建。</li>
 *   <li>pay 的格式校验（@Valid）与业务校验（令牌消费/归属/状态门禁）
 *       分属两层：前者 400 参数错误，后者 401/403/404/409 业务码——
 *       前端按码差异化交互，混在一层就分不清"填错了"与"被拒了"。</li>
 * </ol>
 *
 * <p>语法机制：@PathVariable long orderId——路径段字符串自动转基本类型，
 * 非数字抛 MethodArgumentTypeMismatchException（全局兜底 500；本平台
 * 前端契约保证数字 id，无需额外细分）。@Valid @RequestBody PayRequest
 * 触发 @NotNull/@NotBlank，失败经 GlobalExceptionHandler 回 400。
 * 构造器注入 SettlementService（final，单构造器自动装配）。
 */
@RestController
@RequestMapping("/api/settlement")
public class SettlementController {

    /** 结算服务：异步编排组装 + 令牌支付闭环（业务规则全在它） */
    private final SettlementService settlementService;

    /** 【文章 27-16】构造器注入：final 不可变，单构造器自动装配 */
    public SettlementController(SettlementService settlementService) {
        this.settlementService = settlementService;
    }

    /**
     * 【文章 27-16】结算页组装：并行查三源 + 签发一次性支付令牌。
     *
     * <p>业务作用：GET /api/settlement/confirm/{orderId}。拦截器已验明
     * 身份（UserContext 就绪），服务层并行查订单/拍品/买家、校验归属、
     * 签发 ORDER_TOKEN（TTL 30 分钟）随 VO 返回。前端拿 orderToken
     * 在支付时回传——令牌是结算页与支付请求之间的唯一凭证纽带。
     *
     * <p>语法点：返回 Result&lt;SettlementVO&gt;，Jackson 按 getter 序列化
     * 白名单字段；randomCode/passwordHash 从结构上不在 VO 里（防泄露）。
     */
    @GetMapping("/confirm/{orderId}")
    public Result<SettlementVO> confirm(@PathVariable long orderId) {
        return Result.success(settlementService.confirmSettlement(orderId));
    }

    /**
     * 【文章 27-16】支付提交：令牌校验即消费 → 状态门禁 → 幂等推进 PAID。
     *
     * <p>业务作用：POST /api/settlement/pay，body {"orderId","orderToken"}。
     * 成功回 PayResult：alreadyProcessed=false 本次支付成功；
     * true=幂等命中（订单此前已 PAID），前端提示"无需重复操作"。
     * 令牌无效/已用回 409，订单已关闭回 409，越权 403，不存在 404。
     *
     * <p>语法点：@Valid 触发 PayRequest 非空约束（格式层 400）；
     * 令牌真伪与一次性消费是服务层 COMPARE_AND_DEL 的职责（业务层），
     * 两层校验各管一段不重复。
     */
    @PostMapping("/pay")
    public Result<PayResult> pay(@Valid @RequestBody PayRequest request) {
        return Result.success(settlementService.payOrder(request.getOrderId(), request.getOrderToken()));
    }
}