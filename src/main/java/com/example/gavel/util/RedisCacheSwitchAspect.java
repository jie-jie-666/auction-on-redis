package com.example.gavel.util;

import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.annotation.Pointcut;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 【文章 27-16】缓存 AOP 总开关：gavel.cache.enabled=false 时全封装路径静默降级。
 *
 * <p>四问框架：
 * <ul>
 *   <li><b>为什么需要这个开关（为什么绕着 Redis 做文章）</b>：Redis 故障
 *       （宕机/网络分区/慢查询拖垮连接池）时，若缓存读写异常直接上抛，
 *       详情接口全员 500——缓存故障被放大成全站故障。总开关提供应急降级：
 *       一键让所有经 RedisCacheUtil 的读返回 null（调用方自然回源查库）、
 *       写/删空操作，系统退回"无缓存但可用"形态。这是 renren 系脚手架
 *       "Redis 开关 + 工具类"模式的生产化：开关切在工具类方法上，
 *       业务代码零侵入。</li>
 *   <li><b>利用 Redis 的什么性质</b>：本切面恰恰是在"Redis 不可用"时
 *       保护系统——利用的是缓存的<b>可选性</b>：Cache-Aside 架构下
 *       DB 才是事实源，缓存只是加速层，摘掉加速层功能依然正确。
 *       若架构是 Write-Behind（缓存是唯一写入点），此开关会丢数据，绝不可用。</li>
 *   <li><b>怎么实现</b>：@Aspect + @Around 拦截 RedisCacheUtil 全部方法；
 *       开关关闭时按方法名分流——get/slidingGet 返回 null（未命中语义，
 *       调用方降级查库），set/delete 直接返回不执行（写缓存无意义）。
 *       开关值 @Value 注入，支持配置中心动态刷新（配合 @RefreshScope 演进）。</li>
 *   <li><b>同等或更优替代</b>：熔断器（Resilience4j/Sentinel）按异常率自动
 *       熔断更智能——无需人工拨开关，故障自愈后自动恢复，是更优演进方向
 *       （pom 冻结不引新依赖，手动开关是当前边界内的等效方案）。
 *       ★静默降级风险必须讲透：开关关闭后系统"看起来完全正常"——
 *       不报错、不告警、功能正确，但每个请求都打到 DB。洪峰下 DB 连接池
 *       耗尽才暴露，届时故障已从"缓存不可用"演变成"全站不可用"。
 *       所以降级必须配套：① 命中率/DB QPS 监控告警；② 开关变更审计日志
 *       （本切面 warn 级留痕）；③ 降级只能是应急态，恢复后第一时间拨回。
 *       没有监控的静默降级比直接报错更危险——报错至少让人知道出事了。</li>
 * </ul>
 *
 * <p>语法机制：@Around 是唯一能"短路返回"的通知类型——@Before 只能前置增强
 * 无法阻止方法执行，@After 更不行；ProceedingJoinPoint.proceed() 才真正
 * 执行目标方法，不调它就是短路。@Pointcut 集中定义切点表达式，
 * execution(* com.example.gavel.util.RedisCacheUtil.*(..)) 匹配该类
 * 任意返回值/任意参数的全部方法；Spring AOP 基于代理，只拦截跨 Bean 调用。
 */
@Aspect
@Component
public class RedisCacheSwitchAspect {

    private static final Logger log = LoggerFactory.getLogger(RedisCacheSwitchAspect.class);

    /**
     * 缓存总开关：默认 true。经构造器注入（@Value 标在构造参数上，
     * 与依赖注入同一纪律，禁字段注入）；非 final 为配置中心动态刷新/
     * 测试拨动预留可重绑定空间。@Value 冒号后是缺省值——yml 未配置不报错。
     */
    private boolean enabled;

    /** 【文章 27-16】构造器注入开关值：配置绑定也走构造器，依赖/配置一览无余 */
    public RedisCacheSwitchAspect(@Value("${gavel.cache.enabled:true}") boolean enabled) {
        this.enabled = enabled;
    }

    /**
     * 【文章 27-16】切点定义：RedisCacheUtil 全部方法。
     * execution 表达式五段：返回值 * / 类全名.方法 * / 参数 (..)——
     * 两个星号一个通配任意方法名，一个通配任意返回值；(..) 通配任意参数列表。
     */
    @Pointcut("execution(* com.example.gavel.util.RedisCacheUtil.*(..))")
    public void cacheUtilMethods() {
    }

    /**
     * 【文章 27-16】环绕通知：开关关闭时按方法语义短路，开启时原样放行。
     *
     * <p>分流逻辑逐条讲：
     * <ul>
     *   <li>get/slidingGet → 返回 null：这正是"缓存未命中"的语义，
     *       调用方（LotCacheService）的 miss 分支自然回源查库——
     *       降级不需要调用方写一行 if，这是切在工具类上的精妙之处；</li>
     *   <li>set/delete → 空操作：缓存都不可用了，写/删没有意义；
     *       delete 返回 false（键"没删掉"的真实语义），set 无返回值直接 return null；</li>
     *   <li>其他方法（未来扩展）→ 保守放行 proceed，不臆断短路语义。</li>
     * </ul>
     *
     * <p>为什么每次短路都 warn 日志：静默降级的最大风险是"无人知晓"，
     * 日志是最低成本的可观测性——生产日志采集按 warn 聚合即可告警。
     * 高频降级时日志量大，可演进为采样/首次告警（当前规模全量可接受）。
     */
    @Around("cacheUtilMethods()")
    public Object aroundCacheUtil(ProceedingJoinPoint joinPoint) throws Throwable {
        if (enabled) {
            return joinPoint.proceed();
        }
        String method = joinPoint.getSignature().getName();
        log.warn("缓存总开关已关闭，降级直查数据库: method={}", method);
        return switch (method) {
            case "get", "slidingGet" -> null;
            case "delete" -> Boolean.FALSE;
            case "set" -> null;
            default -> joinPoint.proceed();
        };
    }
}