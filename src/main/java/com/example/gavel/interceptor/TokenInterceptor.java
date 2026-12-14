package com.example.gavel.interceptor;

import com.example.gavel.auth.TokenAuthService;
import com.example.gavel.auth.UserContext;
import com.example.gavel.entity.GavelUser;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * 【文章 27-16】令牌校验拦截器：受保护端点的统一身份门禁。
 *
 * <p>【四问·是什么】Spring MVC 拦截器链（HandlerInterceptor）上的一环。
 * 拦截器是 DispatcherServlet 在"找到处理器之后、调用控制器之前/之后"
 * 插入的回调点：preHandle（前置校验，返回 false 或抛异常即中断）→
 * 控制器方法 → postHandle（正常返回后）→ afterCompletion（请求收尾，必执行）。
 * 本拦截器在 preHandle 里完成"取 token 头 → Redis 查身份 → 存上下文"，
 * 在 afterCompletion 里清理 ThreadLocal。
 *
 * <p>【四问·为什么需要它】出价、结算、支付都必须先登录。若每个 Controller
 * 自己写"取头→校验→判空"，十几处重复代码，漏一处就是未授权访问漏洞。
 * 拦截器把横切关注点（认证）收敛到一处：受保护路径统一过闸，
 * 控制器拿到的请求保证已登录，业务代码零认证逻辑。
 * 不用它并非不能工作，而是认证逻辑散落、无法统一审计。
 *
 * <p>【四问·替代方案】只列同等或更优：
 * <ol>
 *   <li><b>Servlet Filter</b>（同等）：同样能在请求入口统一校验，
 *       且执行时机更早（进 DispatcherServlet 之前）。但 Filter 在 MVC 体系外：
 *       拿不到 HandlerMethod（不知道将命中哪个控制器方法），
 *       抛异常也不会被 @RestControllerAdvice 翻译，必须自己往 response 写 JSON；
 *       拦截器天然融入 MVC 异常体系（见下"语法机制"），代码更省。
 *       需要拦截静态资源/非 MVC 请求时 Filter 更优，本平台全是 REST 端点，拦截器够用。</li>
 *   <li><b>Spring Security 过滤器链</b>（生产更优的演进方向）：
 *       认证/授权/CSRF/会话固定防护全家桶，声明式配置。代价是整套框架的学习与
 *       装配复杂度；本平台只引入 spring-security-crypto 拿 BCrypt，
 *       认证链手写以保持每一步可见可讲。规模扩大后应迁移。</li>
 * </ol>
 *
 * <p>【四问·边界与代价】
 * <ol>
 *   <li>拦截器只对<b>已映射到处理器</b>的请求生效：路径没有对应控制器时
 *       DispatcherServlet 直接 404，拦截器根本不会执行。保护集配置见 WebMvcConfig。</li>
 *   <li>每请求一次 Redis GET（内存速度）；Redis 故障则受保护端点全员不可用，
 *       与 TokenAuthService 同一依赖边界。</li>
 *   <li>跨模块契约（冻结）：校验通过后除 ThreadLocal 外，必须
 *       request.setAttribute("gavelUserId", Long userId)——M2 出价控制器
 *       经该<b>字符串键</b>取用户 id，两模块间只有字符串契约、无 Java 依赖。
 *       请求属性与 ThreadLocal 的分工：属性绑定在 request 对象上，
 *       forward/include 转发后仍在（request 不变）；ThreadLocal 绑定在线程上，
 *       供 Service 层免传参取用。两者同源同值，afterCompletion 只需清 ThreadLocal
 *       （request 对象随请求结束被容器回收，属性自然消亡）。</li>
 * </ol>
 *
 * <p>语法机制（拦截器链与异常路径，讲透）：
 * <ol>
 *   <li>preHandle 抛出的异常会被 DispatcherServlet 捕获并交给
 *       HandlerExceptionResolver 链处理——@RestControllerAdvice 的
 *       GlobalExceptionHandler 正好在链上，所以这里直接抛 BusinessException(401)，
 *       响应自动变成 Result.fail(401, message)（HTTP 恒 200，平台契约），
 *       无需手写 response.getWriter().write(...)。</li>
 *   <li>afterCompletion 的触发条件是"本拦截器 preHandle 返回过 true"，
 *       此后无论控制器正常返回还是抛异常都<b>必然执行</b>（相当于 finally）；
 *       postHandle 则只在正常返回时执行。清理 ThreadLocal 必须放 afterCompletion——
 *       放 postHandle 会在控制器抛异常时漏清，线程回池后残留上一用户身份。</li>
 *   <li>preHandle 抛异常时本拦截器的 afterCompletion 不会执行
 *       （它没返回过 true）——但此时 UserContext.set 尚未发生，无残留可清，
 *       代码顺序"先校验后 set"保证这一点。</li>
 *   <li>OPTIONS 预检放行：CORS 预检请求不带业务头，若被 401 拦截，
 *       浏览器跨域请求永远发不出去。预检的权限判断交给 CORS 配置本身。</li>
 * </ol>
 */
@Component
public class TokenInterceptor implements HandlerInterceptor {

    /**
     * 【文章 27-16】认证头名称（跨模块冻结契约）：统一 "token"。
     * M5 冒烟与 M2 出价客户端都按这个名字携带凭证，绝不各写各的。
     */
    private static final String TOKEN_HEADER = "token";

    /**
     * 【文章 27-16】跨模块用户 id 请求属性键（冻结契约）：M2 经
     * request.getAttribute("gavelUserId") 取 Long 型用户 id，
     * 字符串契约替代 Java 依赖，模块间编译期零耦合。
     */
    private static final String USER_ID_ATTRIBUTE = "gavelUserId";

    /** 令牌服务：getUserByToken 查空即抛 401，拦截器不重复写判空逻辑 */
    private final TokenAuthService tokenAuthService;

    /** 【文章 27-16】构造器注入：单构造器自动装配，final 不可变 */
    public TokenInterceptor(TokenAuthService tokenAuthService) {
        this.tokenAuthService = tokenAuthService;
    }

    /**
     * 【文章 27-16】前置门禁：取头 → 验令牌 → 双通道存身份 → 放行。
     *
     * <p>业务作用：受保护端点（出价/结算/支付）的统一入口校验。
     * 返回 true 表示"身份已确认，继续调用控制器"；
     * 校验失败由 getUserByToken 抛 BusinessException，链在此中断。
     *
     * <p>语法点：@Override 注解让编译器核对接口签名（写错方法名/参数即报错，
     * 而不是静默变成一个永远不被调用的新方法）；HandlerInterceptor 的方法
     * 都是 default 方法（Java 8+ 接口默认实现），只需覆写关心的两个。
     * 先 setAttribute 还是先 UserContext.set 无顺序要求——两者都在
     * "校验已通过"之后、return true 之前完成，控制器看到的一定是齐备状态。
     */
    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        if ("OPTIONS".equalsIgnoreCase(request.getMethod())) {
            return true;
        }
        String token = TokenAuthService.extractToken(request.getHeader(TOKEN_HEADER));
        // 查空/空白/过期/伪造统一在这里抛 401，经全局异常处理器翻译成 Result
        GavelUser user = tokenAuthService.getUserByToken(token);
        UserContext.set(user);
        // ★跨模块字符串契约：M2 出价控制器经请求属性取用户，禁跨模块 Java 依赖
        request.setAttribute(USER_ID_ATTRIBUTE, user.getId());
        return true;
    }

    /**
     * 【文章 27-16】请求收尾清理：无条件 remove ThreadLocal，防线程池身份串号。
     *
     * <p>业务作用：Tomcat 线程回池复用前必须抹掉本请求的用户残留，
     * 否则下一个请求（可能未登录）在同一线程上会读到上一个用户的身份——
     * 越权事故；同时解除对象引用防内存泄漏（UserContext 类头"边界"第 1 条）。
     *
     * <p>语法点：参数 ex 是控制器抛出的异常（正常返回时为 null），
     * 本方法不关心它——清理是无条件的，这正是 afterCompletion 与 postHandle
     * 的本质区别。方法签名 throws Exception 是接口声明，实现不抛即无需处理。
     */
    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response,
                                Object handler, Exception ex) {
        UserContext.remove();
    }
}