package com.example.gavel.controller;

import com.example.gavel.auth.LoginRequest;
import com.example.gavel.auth.LoginVO;
import com.example.gavel.auth.SocialLoginService;
import com.example.gavel.auth.TokenAuthService;
import com.example.gavel.common.BusinessException;
import com.example.gavel.common.Result;
import com.example.gavel.entity.GavelUser;
import com.example.gavel.session.SessionUserService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 【文章 27-16】认证控制器：token 轨 / 模拟第三方 / 会话轨三组登录端点。
 *
 * <p>【四问·是什么】/api/auth 前缀下的 HTTP 入口层，把三种登录方式
 * 暴露为 REST 端点：①账号密码登录（token 轨主入口，跨模块冻结契约
 * POST /api/auth/login → Result.data 含非空 token）；②模拟第三方登录
 * （授权码流程演示端点）；③会话轨登录（Spring Session Cookie 演示端点）。
 * 控制器只做"参数绑定→调服务→包 Result"，业务规则全在服务层——
 * 薄控制器是分层纪律，认证逻辑散落控制器即无法统一审计。
 *
 * <p>【四问·为什么需要它】服务层方法（login/handleCallback/会话三操作）
 * 需要 HTTP 语义包装：请求体 JSON 绑定、请求头取凭证、路径变量取平台名、
 * Cookie 会话载体 HttpServletRequest。没有控制器，服务只能被进程内调用，
 * 前端/其他模块无从接入。本路径全部<b>不在 TokenInterceptor 保护集内</b>
 * （WebMvcConfig 精确保护集）：登录本身不可能要求已登录；/me 与 /logout
 * 自带凭证校验（服务层 getUserByToken 查空即 401），无需拦截器代劳。
 *
 * <p>【四问·替代方案】只列同等或更优：
 * <ol>
 *   <li><b>Spring Security 的表单登录/OAuth2 登录端点</b>（生产更优的演进方向）：
 *       框架自带 /login、/oauth2/authorization/{id} 端点与过滤器链，
 *       声明式配置省去手写；代价是整套框架接管请求链，与本平台
 *       "每一步可见可讲"的手写认证链讲解目标冲突，规模扩大后迁移。</li>
 *   <li><b>把会话端点拆成独立 SessionController</b>（同等）：按轨分文件
 *       也清晰；本类按"认证"业务域聚合三轨，路径前缀 /api/auth 统一，
 *       前端只认一个认证域。两种组织都正确，聚合让放行契约更简单
 *       （/api/auth/** 整体不在保护集）。</li>
 * </ol>
 *
 * <p>【四问·边界与代价】
 * <ol>
 *   <li>双轨身份互不通用（SessionConfig 类头冻结边界）：token 登录不产生
 *       会话，会话登录不发 token。/session/* 端点专走会话轨演示，
 *       与 token 轨端点并存互不干扰。</li>
 *   <li>logout 的幂等边界：头缺失/空白回 401（无凭证可销，调用方契约错误）；
 *       凭证存在但已过期/已销则安静成功（DEL 不存在键返回 0 不报错）——
 *       "确保不存在"是退出语义，重复退出是正常分支。</li>
 *   <li>演示端点 /session/login 免密码（按 username 直登）：仅为演示
 *       会话机制，真实会话登录必须走完整认证（类内注释标注）。</li>
 * </ol>
 *
 * <p>语法机制：@RestController = @Controller + @ResponseBody，返回值经
 * Jackson 序列化为 JSON 响应体；@RequestMapping("/api/auth") 类级前缀 +
 * 方法级子路径拼接。@Valid 触发 LoginRequest 的 jakarta.validation 约束，
 * 失败抛 MethodArgumentNotValidException 由全局处理器翻译 400。
 * @RequestHeader(required=false) 允许头缺失（绑定 null 而非直接 400），
 * 把"凭证缺失"的业务判定留给服务层统一文案。@PathVariable/{provider}
 * 取平台名，@RequestParam 取查询参数——三种入参形态各对应 HTTP 语义位置。
 * 构造器注入三服务（final 字段，单构造器自动装配）。
 */
@RestController
@RequestMapping("/api/auth")
public class AuthController {

    /** token 轨服务：登录发证/退出销证/凭证查人（闭环核心） */
    private final TokenAuthService tokenAuthService;

    /** 模拟第三方登录：虚构平台授权码流程，复用 issueToken 单点发证 */
    private final SocialLoginService socialLoginService;

    /** 会话轨服务：HttpSession 写读销三操作（Spring Session 落 Redis） */
    private final SessionUserService sessionUserService;

    /** 【文章 27-16】构造器注入：final 不可变，单构造器自动装配 */
    public AuthController(TokenAuthService tokenAuthService,
                          SocialLoginService socialLoginService,
                          SessionUserService sessionUserService) {
        this.tokenAuthService = tokenAuthService;
        this.socialLoginService = socialLoginService;
        this.sessionUserService = sessionUserService;
    }

    /**
     * 【文章 27-16】账号密码登录（跨模块冻结契约端点）。
     *
     * <p>业务作用：POST /api/auth/login，body {"username","password"}。
     * 成功回 Result code=200，data 含非空 token/userId/nickname——
     * M5 冒烟取 $.data.token 放进名为 token 的请求头继续出价/结算。
     * 失败（账号不存在/密码错）统一 401 同文案，防账号枚举（服务层实现）。
     *
     * <p>语法点：@RequestBody 把 JSON 流绑定到 LoginRequest（Jackson 按
     * setter 推导字段）；@Valid 紧邻参数触发约束校验，漏写则 @NotBlank
     * 形同虚设——校验注解必须配合触发点才执行。
     */
    @PostMapping("/login")
    public Result<LoginVO> login(@Valid @RequestBody LoginRequest request) {
        return Result.success(tokenAuthService.login(request.getUsername(), request.getPassword()));
    }

    /**
     * 【文章 27-16】退出登录（冻结契约：头 token，DEL 销证闭环）。
     *
     * <p>业务作用：POST /api/auth/logout，凭证在名为 token 的请求头。
     * 服务层 DEL 令牌键立即撤销——只靠 TTL 自然过期是缺陷
     * （TokenNoLogoutDemo 反例有测试实证）。
     *
     * <p>语法点：required=false 让头缺失绑定 null 而非框架直接 400，
     * extractToken 归一化（剥 Bearer 前缀/去空白）后判 null 抛 401，
     * 与拦截器同一套提取逻辑（单一来源防漂移）。
     */
    @PostMapping("/logout")
    public Result<Void> logout(@RequestHeader(value = "token", required = false) String tokenHeader) {
        String token = TokenAuthService.extractToken(tokenHeader);
        if (token == null) {
            throw new BusinessException(401, "未登录或令牌缺失");
        }
        tokenAuthService.logout(token);
        return Result.success();
    }

    /**
     * 【文章 27-16】当前用户回显：凭 token 头查回登录身份。
     *
     * <p>业务作用：GET /api/auth/me，前端刷新页面后恢复登录态展示。
     * 返回的 GavelUser 来自 Redis 脱敏副本（passwordHash 恒 null），
     * 摘要从结构上不出网。凭证缺失/过期由 getUserByToken 统一 401。
     */
    @GetMapping("/me")
    public Result<GavelUser> me(@RequestHeader(value = "token", required = false) String tokenHeader) {
        return Result.success(tokenAuthService.getUserByToken(TokenAuthService.extractToken(tokenHeader)));
    }

    /**
     * 【文章 27-16】模拟第三方授权端点：虚构平台签发一次性授权码。
     *
     * <p>业务作用：POST /api/auth/social/{provider}/authorize?username=xxx。
     * 真实世界这一步发生在第三方域名的授权页（302 跳转+用户同意），
     * 本演示压缩为一次调用直接发码（SocialLoginService 类头模拟边界）。
     * data 即授权码字符串，前端拿它调 callback 完成登录。
     *
     * <p>语法点：@PathVariable 取平台名（白名单校验在服务层，未知平台 400）；
     * @RequestParam 取预绑定账号名（演示简化：真实流程码由第三方签发，
     * 不由本站指定账号）。
     */
    @PostMapping("/social/{provider}/authorize")
    public Result<String> socialAuthorize(@PathVariable String provider,
                                          @RequestParam String username) {
        return Result.success(socialLoginService.simulateAuthorize(provider, username));
    }

    /**
     * 【文章 27-16】模拟第三方回调：一次性消费授权码换本站 token。
     *
     * <p>业务作用：POST /api/auth/social/{provider}/callback?code=xxx。
     * 返回 LoginVO 与账号密码登录完全同构——前端拿 token 后走同一套
     * token 头契约，后续出价/结算无感知登录方式差异。
     * 码重放/平台不匹配/未绑定等分支由服务层翻译对应业务码。
     */
    @PostMapping("/social/{provider}/callback")
    public Result<LoginVO> socialCallback(@PathVariable String provider,
                                          @RequestParam String code) {
        return Result.success(socialLoginService.handleCallback(provider, code));
    }

    /**
     * 【文章 27-16】会话轨登录（演示端点）：写 loginUser 进 Redis 会话。
     *
     * <p>业务作用：POST /api/auth/session/login?username=xxx。
     * 响应 Set-Cookie 携带 GAVELSESSION（HttpOnly/SameSite=Lax），
     * 会话 Hash 落 gavel:session:sessions:{id}。登录必换会话 id
     * （会话固定攻击防护，SessionUserService 实现）。
     * ★免密码仅为演示会话机制：真实会话登录必须走完整认证。
     *
     * <p>语法点：HttpServletRequest 由 MVC 参数解析器注入（请求线程绑定），
     * Spring Session 的 SessionRepositoryFilter 已把它包装成会话改道
     * Redis 的 wrapper——控制器拿到的 request 调 getSession 即读写 Redis。
     */
    @PostMapping("/session/login")
    public Result<GavelUser> sessionLogin(@RequestParam String username, HttpServletRequest request) {
        return Result.success(sessionUserService.login(request, username));
    }

    /**
     * 【文章 27-16】会话轨当前用户：读 loginUser 属性回显登录态。
     *
     * <p>业务作用：GET /api/auth/session/me，Cookie 自动携带会话 id。
     * 无会话/无属性统一 401"会话未登录"（服务层判定）。
     */
    @GetMapping("/session/me")
    public Result<GavelUser> sessionMe(HttpServletRequest request) {
        return Result.success(sessionUserService.currentUser(request));
    }

    /**
     * 【文章 27-16】会话轨退出：invalidate 销毁会话（框架 DEL 三键），幂等。
     *
     * <p>业务作用：POST /api/auth/session/logout。会话本体 Hash、
     * expires 哨兵、分钟桶成员一并清理，旧 Cookie 查无会话即未登录。
     * 无会话时安静成功——重复退出是正常分支。
     */
    @PostMapping("/session/logout")
    public Result<Void> sessionLogout(HttpServletRequest request) {
        sessionUserService.logout(request);
        return Result.success();
    }
}