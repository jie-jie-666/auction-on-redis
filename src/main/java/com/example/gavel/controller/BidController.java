package com.example.gavel.controller;

import com.example.gavel.bid.BidReceipt;
import com.example.gavel.bid.BidService;
import com.example.gavel.common.BusinessException;
import com.example.gavel.common.Result;
import com.example.gavel.ratelimit.RateLimit;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;

/**
 * 【文章 27-16】出价接口：POST /api/lots/{lotId}/bids，跨模块冻结 API 契约。
 *
 * <p>═══ 类头四问 ═══
 *
 * <p><b>① 为什么用它（不用会怎样）</b>：出价是竞买人唯一的核心写入口，
 * 契约必须冻结——M4 拦截器校验 token 并注入用户身份、M5 流水线冒烟按
 * 此形状打探针、前端按 Result 外壳解析。接口形状随意变动会让三个消费方
 * 同时断链。本类只做三件事：解析身份、转发服务、包 Result 外壳，
 * 业务规则全部在 BidService（控制器薄、服务厚，规则可单测）。
 *
 * <p><b>② 利用 Redis 的什么性质</b>：本类不直接触 Redis——限流/号牌/
 * 随机码/防重/锁全部由 BidService 编排（Redis 性质利用见其类注释）。
 * 身份解析依赖 M4 拦截器写入的 request attribute（拦截器背后是
 * TOKEN 键的 GET 校验，属 M4 职责）。
 *
 * <p><b>③ 怎么实现</b>：@PostMapping 冻结路径；@Valid 请求体校验
 * （amount 必填且≥0.01，randomCode 可选）；用户身份从
 * request.getAttribute("gavelUserId") 取——属性名是冻结字符串契约，
 * 值兼容 Long 与 String 两种注入形态（见 resolveUserId 注释）。
 *
 * <p><b>④ 同等或更优替代（只列同等或更好，附边界）</b>：
 * <ul>
 *   <li><b>Spring Security 认证主体（工程完备性更优）</b>：SecurityContext
 *       承载认证主体，类型安全、生态完整；本平台刻意只引 spring-security-crypto
 *       （BCrypt）不引整套过滤器链，M4 拦截器+attribute 是更轻的既定契约，
 *       本类严禁 Java 依赖 auth 包/UserContext 类（模块边界冻结）；</li>
 *   <li><b>@RequestAttribute 注解取参（同等偏简）</b>：Spring MVC 原生
 *       @RequestAttribute("gavelUserId") 可直接绑定参数；本类手工解析
 *       是为了兼容 Long/String 双形态并把"未登录"翻译成业务码 401
 *       （注解缺失时抛 ServletRequestBindingException 走兜底 500，语义失真）。</li>
 * </ul>
 *
 * <p>═══ 跨模块契约（冻结，M5 冒烟依赖） ═══
 * <ul>
 *   <li>请求头 "token" 由 M4 拦截器校验——本类不重复校验、不依赖 auth 包；
 *       拦截器通过后注入 gavelUserId attribute，本类只消费该属性；</li>
 *   <li>body {"amount":&lt;数值&gt;,"randomCode":&lt;可选&gt;}：randomCode 缺省时，
 *       RANDOM_CODE 键不存在→降级放行，键存在→严格校验拒绝（BidService 裁定）；</li>
 *   <li>成功 Result.success（code=200），data=BidReceipt——绝不返回 randomCode；</li>
 *   <li>失败由 GlobalExceptionHandler 统一翻译 BusinessException 的业务码。</li>
 * </ul>
 *
 * <p>语法机制：@RestController=@Controller+@ResponseBody，返回值直接
 * 序列化为 JSON；@Valid 触发 Hibernate Validator，失败抛
 * MethodArgumentNotValidException→全局处理器回 400；嵌套静态类
 * BidRequest 作请求体（Jackson 支持静态嵌套类反序列化，字段私有+getter/setter）。
 */
@RestController
public class BidController {

    /** M4 拦截器注入的用户身份属性名：冻结字符串契约，严禁改名 */
    private static final String USER_ID_ATTRIBUTE = "gavelUserId";

    /** 唯一依赖：出价主链路服务（控制器薄、服务厚） */
    private final BidService bidService;

    /** 【文章 27-16】构造器注入：final 不可变，显式可测试 */
    public BidController(BidService bidService) {
        this.bidService = bidService;
    }

    /**
     * 【文章 27-16】出价：POST /api/lots/{lotId}/bids。
     *
     * <p>业务作用：竞买人对指定拍品出价。冒烟契约：bidder_a 登录后对
     * lot 1 出价 currentPrice+1000 必须成功（随机码键不存在降级放行、
     * 号牌未初始化降级放行，两道降级保证预热未跑时链路可通）。
     *
     * <p>语法机制：@PathVariable long 自动转换（非数值抛类型不匹配→
     * 全局兜底）；@Valid 先于方法体执行，amount 非法直接 400 不进服务；
     * HttpServletRequest 由 MVC 按参数类型注入（请求作用域对象）。
     *
     * <p>【文章 27-16】@RateLimit 拍品维度入口闸门（50 次/10 秒，注解默认配额）：
     * RateLimitAspect 在方法执行前判定，超限抛 4290 短路——与 BidService 内部
     * 用户维度限流（10 次/10 秒）分层：闸门挡"大量不同账号围抢同一拍品"的
     * 合计洪峰，用户限流防单账号脚本刷价。注解不改路径/请求体/响应形状
     * （冻结 API 契约不变）；standalone MockMvc 不经 Spring 代理，切面不生效，
     * 既有控制器契约测试不受影响；冒烟单笔出价远低于配额，绝不触发。
     * 首参 lotId 即切面的限流维度 id（约定：被注解方法首参为 long）。
     *
     * @param lotId   拍品 id（路径变量）
     * @param body    请求体（amount 必填，randomCode 可选）
     * @param request 请求对象（取 M4 注入的身份 attribute）
     * @return Result.success(BidReceipt)；失败由全局异常处理器翻译业务码
     */
    @PostMapping("/api/lots/{lotId}/bids")
    @RateLimit
    public Result<BidReceipt> bid(@PathVariable long lotId,
                                  @Valid @RequestBody BidRequest body,
                                  HttpServletRequest request) {
        Long userId = resolveUserId(request);
        BidReceipt receipt = bidService.placeBid(lotId, userId, body.getAmount(), body.getRandomCode());
        return Result.success(receipt);
    }

    /**
     * 【文章 27-16】解析用户身份：gavelUserId attribute，兼容 Long/String 双形态。
     *
     * <p>业务作用：出价归属账号必须来自服务端登录态（M4 拦截器校验 token
     * 后注入），绝不信客户端自报的 userId——否则任何人可冒充他人出价。
     *
     * <p>语法机制：attribute 值形态兼容——M4 契约注入 Long；若上游以
     * String 形态注入（拦截器实现差异），Long.parseLong 兜底转换。
     * 属性缺失/形态非法=未登录或登录态失效，抛 401 业务码（而非 NPE
     * 走兜底 500——认证失败是预期业务分支，必须给用户可读原因）。
     * instanceof 模式匹配（JDK 21）一次完成类型判断+绑定。
     *
     * @param request 请求对象
     * @return 竞买人 id（非 null）
     */
    private Long resolveUserId(HttpServletRequest request) {
        Object attribute = request.getAttribute(USER_ID_ATTRIBUTE);
        if (attribute instanceof Long userId) {
            return userId;
        }
        if (attribute instanceof String text) {
            try {
                return Long.parseLong(text.trim());
            } catch (NumberFormatException e) {
                // 非法形态不透出内部细节，统一按未登录处理
                throw new BusinessException(401, "未登录或登录已过期");
            }
        }
        throw new BusinessException(401, "未登录或登录已过期");
    }

    /**
     * 【文章 27-16】出价请求体：amount 必填，randomCode 可选（契约冻结形状）。
     *
     * <p>语法机制：public static 嵌套类——Jackson 可实例化静态嵌套类
     * （非静态内部类持有外部实例引用，反序列化直接失败）；字段私有+
     * getter/setter 走 JavaBean 规范；@NotNull+@DecimalMin 由 @Valid 触发，
     * 金额下限 0.01（DECIMAL(12,2) 最小正分位）。BigDecimal 承接 JSON 数值：
     * Jackson 默认把浮点字面量读成 double 再转 BigDecimal 会带精度噪声，
     * 前端应传字符串或精确小数——DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS
     * 未开时 Jackson 对 BigDecimal 目标字段直接按十进制文本解析，无 double 中转。
     */
    public static class BidRequest {

        /** 出价金额：必填且≥0.01；"高于当前价"的业务校验在 BidService 锁内 */
        @NotNull(message = "出价金额不能为空")
        @DecimalMin(value = "0.01", message = "出价金额必须大于等于 0.01")
        private BigDecimal amount;

        /** 防遍历短码：可选。RANDOM_CODE 键存在时必填且须匹配（BidService 裁定） */
        private String randomCode;

        /** 【文章 27-16】无参构造：Jackson 反序列化入口 */
        public BidRequest() {
        }

        /** 【文章 27-16】金额访问器 */
        public BigDecimal getAmount() {
            return amount;
        }

        /** 【文章 27-16】金额设置器：Jackson 绑定用 */
        public void setAmount(BigDecimal amount) {
            this.amount = amount;
        }

        /** 【文章 27-16】短码访问器：仅供服务层校验，绝不回写进任何响应 */
        public String getRandomCode() {
            return randomCode;
        }

        /** 【文章 27-16】短码设置器：Jackson 绑定用 */
        public void setRandomCode(String randomCode) {
            this.randomCode = randomCode;
        }
    }
}