package com.example.gavel.interceptor;

import com.example.gavel.auth.LoginVO;
import com.example.gavel.auth.TokenAuthService;
import com.example.gavel.auth.UserContext;
import com.example.gavel.common.RedisKeyConstants;
import com.example.gavel.config.WebMvcConfig;
import com.example.gavel.entity.GavelUser;
import com.example.gavel.repository.UserRepository;
import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.TestKeyCleanup;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.handler.MappedInterceptor;
import org.springframework.web.util.ServletRequestPathUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 【文章 27-16】【复杂】TokenInterceptor 镜像测试：门禁/双通道身份/清理/路径契约实证。
 *
 * <p>验证什么：①受保护端点无 token→Result.code=401（HTTP 恒 200，
 * 拦截器抛 BusinessException 经全局异常翻译的完整链路）；②有效 token
 * 过闸（订单不存在回 404 证明已进控制器）且请求属性 gavelUserId=Long
 * userId（跨模块字符串契约）；③perform 后 UserContext 已清（afterCompletion
 * 在 MockMvc 同线程执行，直接断言）；④登录端点放行；⑤Bearer 前缀兼容；
 * ⑥伪造令牌 401；⑦OPTIONS 预检放行；⑧logout 后旧令牌过闸失败（闭环）；
 * ⑨保护集/放行集路径契约——InterceptorRegistry 子类暴露注册结果，
 * MappedInterceptor.matches 逐路径断言。
 *
 * <p>为什么路径契约用注册表断言而非 HTTP 探测：拦截器只对<b>已映射到
 * 处理器</b>的请求生效——/api/lots/*&#47;bids 是 M2 的端点，本模块副本里
 * 没有对应控制器，HTTP 探测会得 404 而非 401，无法区分"没保护"与
 * "没处理器"。直接检查 WebMvcConfig 注册进 InterceptorRegistry 的
 * MappedInterceptor 路径匹配，才是对契约本身的验证（M2 控制器并入后
 * 同一保护集即生效）。
 *
 * <p>语法机制：@AutoConfigureMockMvc 叠加在继承的 @SpringBootTest 上，
 * 装配 MockMvc（MOCK 环境不起真实端口，请求在测试线程同步执行——
 * 所以 UserContext 清理可同线程断言）。jsonPath 断言 Result 外壳字段；
 * MvcResult.getRequest() 取回 MockHttpServletRequest 观察请求属性。
 * 测试构造器显式 @Autowired（平台纪律）。
 *
 * <p>【复杂】复杂点：①ThreadLocal 清理时序——MockMvc MOCK 环境请求
 * 在测试线程同步执行，afterCompletion 与 perform 同线程，才能直接
 * 断言 UserContext.get()==null（真实异步容器里该断言不成立）；
 * ②注册表级路径契约——拦截器只对已映射到处理器的请求生效，
 * 本模块副本无 M2 控制器，HTTP 探测得 404 无法区分「没保护」与
 * 「没处理器」，故用子类暴露 protected 注册表直接断言
 * MappedInterceptor.matches；③Spring 6 的 matches 要求预解析
 * RequestPath，裸 MockHttpServletRequest 需 parseAndCache 补前置
 * （实测踩坑）。读者需注意：路径契约断言的是冻结保护集本身，
 * M2 控制器并入后同一保护集即生效，无需改测试。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：门禁全链路——无 token 401（HTTP 恒 200 经全局
 *       异常翻译）、有效 token 过闸+gavelUserId 请求属性（跨模块
 *       字符串契约）、UserContext 清理、登录/OPTIONS 放行、Bearer
 *       兼容、伪造 401、logout 后旧令牌过闸失败、保护集/放行集
 *       路径契约。</li>
 *   <li><b>②怎么测</b>：@AutoConfigureMockMvc 叠加继承的 @SpringBootTest
 *       （完整容器+真实内嵌 Redis，timeout=30s 基类继承）；jsonPath
 *       断言 Result 外壳；confirm/999999 回 404 证明已进控制器（非门禁
 *       拦下）；路径契约用 ExposedInterceptorRegistry 子类+逐路径
 *       matches 断言；令牌自追踪 ISSUED_TOKENS，@AfterAll 显式 DEL+
 *       CLEANUP 兜底。</li>
 *   <li><b>③为什么可以这样测</b>：404 而非 401 是「穿过门禁」的确定性
 *       证据——订单不存在是业务层结果，只有请求真进了控制器才会
 *       出现；同线程断言 ThreadLocal 清理合法的前提是 MOCK 环境同步
 *       执行（非异步编排）；注册表断言测的是契约本身而非环境副产物，
 *       不依赖他模块控制器存在；精确保护集（白名单式）让放行路径
 *       天然不经拦截器，无需 excludePathPatterns。</li>
 * </ul>
 */
@AutoConfigureMockMvc
class TokenInterceptorTest extends AbstractEmbeddedRedisTest {

    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    /** 自追踪令牌：服务层发证与 HTTP 登录发的都登记，@AfterAll 显式删 */
    private static final List<String> ISSUED_TOKENS = new ArrayList<>();

    /** @AfterAll 静态清理的模板桥接（构造器赋值） */
    private static StringRedisTemplate cleanupTemplate;

    private final MockMvc mockMvc;
    private final TokenAuthService tokenAuthService;
    private final UserRepository userRepository;
    private final StringRedisTemplate stringRedisTemplate;
    private final WebMvcConfig webMvcConfig;

    /** 【文章 27-16】构造器注入：@Autowired 显式标注，@Qualifier 消歧字符串模板 */
    @Autowired
    TokenInterceptorTest(MockMvc mockMvc,
                         TokenAuthService tokenAuthService,
                         UserRepository userRepository,
                         @Qualifier("stringRedisTemplate") StringRedisTemplate stringRedisTemplate,
                         WebMvcConfig webMvcConfig) {
        this.mockMvc = mockMvc;
        this.tokenAuthService = tokenAuthService;
        this.userRepository = userRepository;
        this.stringRedisTemplate = stringRedisTemplate;
        this.webMvcConfig = webMvcConfig;
        cleanupTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 27-16】无 token 访问受保护端点：401 经全局异常翻译，HTTP 恒 200。
     *
     * <p>业务作用：拦截器 preHandle 抛 BusinessException 的完整链路实证——
     * DispatcherServlet 捕获→HandlerExceptionResolver→@RestControllerAdvice
     * 翻译 Result.fail(401,...)。若拦截器自己写 response 就不会有这个外壳。
     */
    @Test
    void protectedEndpointRejectsMissingToken() throws Exception {
        mockMvc.perform(get("/api/settlement/confirm/1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(401))
                .andExpect(jsonPath("$.message").value("未登录或令牌缺失"))
                .andExpect(jsonPath("$.data").doesNotExist());
    }

    /**
     * 【文章 27-16】有效 token 过闸 + gavelUserId 请求属性（跨模块冻结契约）。
     *
     * <p>业务作用：confirm/999999 订单不存在回 404——证明请求穿过拦截器
     * 进了控制器与服务层（若被门禁拦下会是 401）。请求属性断言：
     * M2 出价控制器经 request.getAttribute("gavelUserId") 取 Long userId，
     * 字符串契约替代 Java 依赖。perform 后 UserContext 必 null
     * （afterCompletion 清理，MockMvc 同线程可直接观察）。
     */
    @Test
    void validTokenPassesGateAndSetsUserIdAttribute() throws Exception {
        GavelUser seed = userRepository.findByUsername("bidder_a").orElseThrow();
        LoginVO vo = tokenAuthService.login("bidder_a", "123456");
        ISSUED_TOKENS.add(vo.getToken());

        MvcResult result = mockMvc.perform(get("/api/settlement/confirm/999999")
                        .header("token", vo.getToken()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(404))
                .andExpect(jsonPath("$.message").value("订单不存在"))
                .andReturn();

        // ★跨模块字符串契约：属性名 gavelUserId，值 Long 型 userId
        Object attribute = result.getRequest().getAttribute("gavelUserId");
        assertThat(attribute).isInstanceOf(Long.class).isEqualTo(seed.getId());
        // afterCompletion 已清 ThreadLocal（同线程断言）
        assertThat(UserContext.get()).isNull();
    }

    /**
     * 【文章 27-16】登录端点放行：不在保护集，无 token 也能登录拿凭证。
     *
     * <p>业务作用：冻结契约 POST /api/auth/login body {"username","password"}
     * → code=200、data.token 非空（M5 冒烟的取值路径）。HTTP 登录发的
     * 令牌同样登记清理。
     */
    @Test
    void loginEndpointIsOpen() throws Exception {
        MvcResult result = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"bidder_a\",\"password\":\"123456\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.token").isNotEmpty())
                .andReturn();
        String token = JsonPath.read(result.getResponse().getContentAsString(), "$.data.token");
        ISSUED_TOKENS.add(token);
    }

    /**
     * 【文章 27-16】Bearer 前缀兼容：extractToken 剥壳后过闸。
     *
     * <p>业务作用：部分 HTTP 客户端习惯 RFC 6750 的 Bearer 写法，
     * 拦截器与 Controller 共用同一提取逻辑，两种形态都认。
     */
    @Test
    void bearerPrefixAccepted() throws Exception {
        LoginVO vo = tokenAuthService.login("bidder_b", "123456");
        ISSUED_TOKENS.add(vo.getToken());
        mockMvc.perform(get("/api/settlement/confirm/999999")
                        .header("token", "Bearer " + vo.getToken()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(404));
    }

    /**
     * 【文章 27-16】伪造令牌：Redis 查空统一 401"登录已过期"。
     */
    @Test
    void forgedTokenRejected() throws Exception {
        mockMvc.perform(get("/api/settlement/confirm/1")
                        .header("token", UUID.randomUUID().toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(401))
                .andExpect(jsonPath("$.message").value("登录已过期，请重新登录"));
    }

    /**
     * 【文章 27-16】OPTIONS 预检放行：CORS 预检不带业务头，不能被 401 拦死。
     *
     * <p>业务作用：预检被拦则浏览器跨域请求永远发不出去。
     * MVC 对已映射路径的 OPTIONS 回 200+Allow 头（内置处理），
     * 拦截器 OPTIONS 分支 return true 让它到达处理器。
     */
    @Test
    void optionsPreflightPasses() throws Exception {
        mockMvc.perform(options("/api/settlement/pay"))
                .andExpect(status().isOk());
    }

    /**
     * 【文章 27-16】logout 闭环（HTTP 全链路）：退出后旧令牌过闸失败。
     *
     * <p>业务作用：冻结契约 POST /api/auth/logout 头 token→DEL 销证。
     * 退出前 confirm 过闸（404 订单不存在），退出后同一令牌 401——
     * 撤销立即生效，不是等 TTL。
     */
    @Test
    void logoutInvalidatesTokenForProtectedEndpoints() throws Exception {
        LoginVO vo = tokenAuthService.login("bidder_c", "123456");
        ISSUED_TOKENS.add(vo.getToken());

        mockMvc.perform(get("/api/settlement/confirm/999999").header("token", vo.getToken()))
                .andExpect(jsonPath("$.code").value(404));
        mockMvc.perform(post("/api/auth/logout").header("token", vo.getToken()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));
        assertThat(stringRedisTemplate.hasKey(RedisKeyConstants.TOKEN + vo.getToken())).isFalse();
        mockMvc.perform(get("/api/settlement/confirm/999999").header("token", vo.getToken()))
                .andExpect(jsonPath("$.code").value(401));
    }

    /**
     * 【文章 27-16】保护集/放行集路径契约：注册表级断言（类头已讲为何不用 HTTP 探测）。
     *
     * <p>业务作用：跨模块冻结契约的最后一块——保护 /api/lots/*&#47;bids 与
     * /api/settlement/**，放行 /api/auth/login、GET /api/lots/{id}、
     * GET /api/lots/{lotId}/rank。精确保护集（白名单式）让放行路径
     * 天然不经过拦截器，无需 excludePathPatterns。
     *
     * <p>语法机制：InterceptorRegistry.getInterceptors() 是 protected——
     * 测试内子类暴露它（不动主代码）；注册结果里是 MappedInterceptor
     * 包装（路径模式+拦截器本体），matches(request) 按 PathPatternParser
     * 判定路径是否命中保护集。Spring 6 的 matches 要求请求已带
     * 预解析 RequestPath（真实链路由 DispatcherServlet 先解析缓存），
     * 裸 MockHttpServletRequest 需 ServletRequestPathUtils.parseAndCache
     * 补上同一前置条件（见 matchesPath 辅助，实测踩坑）。
     */
    @Test
    void pathContractProtectsExactlyTheFrozenSet() {
        ExposedInterceptorRegistry registry = new ExposedInterceptorRegistry();
        webMvcConfig.addInterceptors(registry);
        List<MappedInterceptor> mapped = registry.exposeInterceptors().stream()
                .filter(MappedInterceptor.class::isInstance)
                .map(MappedInterceptor.class::cast)
                .toList();
        assertThat(mapped).hasSize(1);
        MappedInterceptor interceptor = mapped.get(0);

        // 保护集：出价（M2 端点，* 单层匹配 lotId）与结算/支付（** 任意深度）
        assertThat(matchesPath(interceptor, "POST", "/api/lots/1/bids")).isTrue();
        assertThat(matchesPath(interceptor, "GET", "/api/settlement/confirm/1")).isTrue();
        assertThat(matchesPath(interceptor, "POST", "/api/settlement/pay")).isTrue();
        // 放行集：登录/拍品详情/排行（公开浏览数据，M5 冒烟探针直接访问）
        assertThat(matchesPath(interceptor, "POST", "/api/auth/login")).isFalse();
        assertThat(matchesPath(interceptor, "GET", "/api/lots/1")).isFalse();
        assertThat(matchesPath(interceptor, "GET", "/api/lots/1/rank")).isFalse();
        // 他模块路径不越权拦截（如 M3 落槌）
        assertThat(matchesPath(interceptor, "POST", "/api/lots/1/deal")).isFalse();
    }

    /**
     * 【文章 27-16】路径匹配辅助：Spring 6 的 MappedInterceptor.matches(request)
     * 要求请求已带预解析 RequestPath（MVC 链上 DispatcherServlet 会先
     * 解析缓存）——裸 MockHttpServletRequest 没有该属性直接抛
     * IllegalArgumentException。parseAndCache 预解析并缓存，
     * 补上与真实链路相同的前置条件。
     */
    private static boolean matchesPath(MappedInterceptor interceptor, String method, String path) {
        MockHttpServletRequest request = new MockHttpServletRequest(method, path);
        ServletRequestPathUtils.parseAndCache(request);
        return interceptor.matches(request);
    }

    /**
     * 【文章 27-16】暴露 protected getInterceptors() 的测试子类：
     * 注册表本身无公开读取口，子类桥接是验证注册结果的最小侵入形态。
     */
    private static final class ExposedInterceptorRegistry extends InterceptorRegistry {
        List<Object> exposeInterceptors() {
            return getInterceptors();
        }
    }

    /** 【文章 27-16】类级清场：显式删自追踪令牌键 + CLEANUP 兜底测试前缀 */
    @AfterAll
    static void cleanupKeys() {
        for (String token : ISSUED_TOKENS) {
            cleanupTemplate.delete(RedisKeyConstants.TOKEN + token);
        }
        ISSUED_TOKENS.clear();
        CLEANUP.cleanup();
    }
}