package com.example.gavel.config;

import com.example.gavel.interceptor.TokenInterceptor;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * 【文章 27-16】MVC 拦截器装配：把令牌门禁挂到冻结契约指定的保护路径上。
 *
 * <p>【四问·是什么】WebMvcConfigurer 是 Spring Boot 提供的 MVC 定制回调接口：
 * 实现它并注册为 @Configuration，Boot 的 MVC 自动装配会在构建
 * RequestMappingHandlerMapping 时逐一回调 addInterceptors/addCorsMappings 等方法，
 * 把定制内容合并进自动装配的默认配置。本类只做一件事：注册 TokenInterceptor
 * 并声明它保护哪些路径。
 *
 * <p>【四问·为什么需要它】拦截器写了不注册等于没写——@Component 只让
 * TokenInterceptor 成为 Bean，DispatcherServlet 并不认识它；
 * 必须经 InterceptorRegistry.addInterceptor 挂进拦截器链才生效。
 * 路径声明集中在这一个文件，保护范围可全局审计：
 * 哪些端点要登录、哪些放行，一眼看全，不散落各控制器。
 *
 * <p>【四问·替代方案】只列同等或更优：
 * <ol>
 *   <li><b>继承 WebMvcConfigurationSupport</b>（同等但危险）：也能注册拦截器，
 *       但它是"全面接管 MVC 配置"的开关——Boot 检测到容器里有
 *       WebMvcConfigurationSupport 类型的 Bean 后，WebMvcAutoConfiguration
 *       整体退让，消息转换器/静态资源映射/内容协商等默认装配全部失效，
 *       必须手动补齐。WebMvcConfigurer 是"增量定制"，自动装配保留，
 *       本平台一律用它（这是 Spring Boot MVC 定制的第一纪律）。</li>
 *   <li><b>FilterRegistrationBean 注册 Filter</b>（同等）：见 TokenInterceptor
 *       类头替代方案——Filter 在 MVC 体系外，异常翻译/处理器信息都拿不到，
 *       本平台 REST 场景拦截器更合适。</li>
 * </ol>
 *
 * <p>【四问·边界与代价——保护集与放行集（跨模块冻结契约）】
 * <ul>
 *   <li><b>保护</b>：/api/lots/*&#47;bids（M2 出价，* 匹配单层路径段即 lotId）、
 *       /api/settlement/**（M4 结算页组装与支付，** 匹配任意深度）。</li>
 *   <li><b>放行</b>：/api/auth/login（登录本身不可能要求已登录）、
 *       拍品详情 GET /api/lots/{id}、排行 GET /api/lots/{lotId}/rank
 *       （公开浏览数据，M5 冒烟探针直接访问）。放行路径<b>不在保护集内</b>，
 *       天然不经过拦截器——无需写 excludePathPatterns，保护集精确声明即放行契约。</li>
 *   <li>其余模块端点（如 M3 落槌）不在本拦截器保护集内，
 *       其访问控制由各自模块契约决定——本配置不越权拦截他模块路径。</li>
 *   <li>拦截器只对已映射到控制器的请求生效（无处理器直接 404，见
 *       TokenInterceptor 类头边界第 1 条）；路径匹配用 PathPatternParser
 *       （Boot 3 默认），* 单层、** 多层，与 Ant 风格一致但解析更快。</li>
 * </ul>
 *
 * <p>语法机制：构造器注入 TokenInterceptor（final 字段，单构造器自动装配）；
 * registry.addInterceptor 返回 InterceptorRegistration 流式构建器，
 * addPathPatterns 声明保护集。多个拦截器按注册顺序构成链，
 * preHandle 顺序执行、afterCompletion 逆序执行（栈式回退）——
 * 本模块只有一环，将来加限流/日志拦截器时顺序在此统一编排。
 */
@Configuration
public class WebMvcConfig implements WebMvcConfigurer {

    /** 令牌门禁拦截器：Bean 由 @Component 注册，这里挂进 MVC 拦截器链 */
    private final TokenInterceptor tokenInterceptor;

    /** 【文章 27-16】构造器注入：final 不可变，单构造器自动装配 */
    public WebMvcConfig(TokenInterceptor tokenInterceptor) {
        this.tokenInterceptor = tokenInterceptor;
    }

    /**
     * 【文章 27-16】注册拦截器并声明保护集（冻结契约，改动需跨模块评审）。
     *
     * <p>业务作用：出价与结算/支付必须先登录；登录/详情/排行放行。
     * 语法点：addPathPatterns 是"白名单式保护"——只有列出的路径过闸，
     * 其余路径（含放行集）不经过本拦截器。相比"/** 全拦 + exclude 放行"，
     * 精确保护集不会误伤其他模块将来新增的公开端点。
     */
    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(tokenInterceptor)
                .addPathPatterns(
                        "/api/lots/*/bids",
                        "/api/settlement/**");
    }
}