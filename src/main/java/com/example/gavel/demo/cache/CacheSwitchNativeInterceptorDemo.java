package com.example.gavel.demo.cache;

import com.example.gavel.util.RedisCacheUtil;
import org.aopalliance.intercept.MethodInterceptor;
import org.aopalliance.intercept.MethodInvocation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.aop.Pointcut;
import org.springframework.aop.support.DefaultPointcutAdvisor;
import org.springframework.aop.support.StaticMethodMatcherPointcut;

import java.lang.reflect.Method;

/**
 * 【文章 27-16】缓存总开关·原生路线对照：MethodInterceptor + Advisor 手工织入。
 *
 * <p>同一问题两条实现路线（本类是路线二，路线一在生产 RedisCacheSwitchAspect）：
 * <ul>
 *   <li><b>路线一（注解式，生产主流）</b>：@Aspect + @Around 标注切面类，
 *       spring-boot-starter-aop 引入 aspectjweaver 后，Boot 的 AopAutoConfiguration
 *       注册 AnnotationAwareAspectJAutoProxyCreator——它扫描容器里所有 @Aspect Bean，
 *       把 @Around 方法适配成 Advice 织入匹配 Bean 的代理。</li>
 *   <li><b>路线二（原生式，本类）</b>：直接实现 AOP Alliance 的 MethodInterceptor
 *       接口，配 DefaultPointcutAdvisor（切点+通知二合一）注册为 Bean，
 *       由 DefaultAdvisorAutoProxyCreator（或基础设施角色顾问机制）织入。
 *       全程零 aspectjweaver 依赖——只用 spring-aop 自带的原生 API。</li>
 * </ul>
 *
 * <p>四问框架：
 * <ul>
 *   <li><b>为什么需要开关（两条路线共同的业务动机）</b>：Redis 故障时
 *       缓存读写异常若直接上抛，详情接口全员 500——缓存故障被放大成全站故障。
 *       总开关一键让读返回 null（调用方自然降级查库）、写/删空操作，
 *       系统退回"无缓存但可用"形态（renren/cube 系脚手架的 Redis 开关模式）。</li>
 *   <li><b>利用 Redis 的什么性质</b>：利用的是缓存的<b>可选性</b>——
 *       Cache-Aside 架构下 DB 才是事实源，缓存只是加速层，摘掉功能依然正确。
 *       若架构是 Write-Behind（缓存是唯一写入点），此开关会丢数据，绝不可用。</li>
 *   <li><b>怎么实现（本路线的织入三件套）</b>：① 通知——本类 invoke()，
 *       不调 invocation.proceed() 即短路返回；② 切点——advisorFor() 里的
 *       StaticMethodMatcherPointcut 按目标类精确匹配 RedisCacheUtil；
 *       ③ 自动代理器——测试装配注册 DefaultAdvisorAutoProxyCreator，
 *       它扫描容器全部 Advisor Bean，给命中切点的 Bean 创建 CGLIB 代理。
 *       三件套齐备开关才生效，缺自动代理器时 Advisor 只是无人消费的摆设。</li>
 *   <li><b>同等或更优替代（何时选哪条路线）</b>：业务层主流选注解式——
 *       切点表达式（execution/within/@annotation）表达力强、代码集中、
 *       读者工作中可直接模仿；原生式适用于两类场景：a) 依赖约束——
 *       类路径没有 aspectjweaver 且不允许加依赖时，原生 API 是唯一可行路线
 *       （本项目的冻结 pom 曾正是此约束）；b) 基础设施层——Spring 自身的
 *       事务/缓存注解底层就是原生 Advisor（BeanFactoryTransactionAttributeSourceAdvisor
 *       等，标 @Role(ROLE_INFRASTRUCTURE) 由 InfrastructureAdvisorAutoProxyCreator
 *       织入），框架代码不依赖 AspectJ 注解扫描。两条路线效果完全同等。</li>
 * </ul>
 *
 * <p>底层等价性讲透（为什么两条路线语义逐条一致）：@Around 注解方法
 * 最终被 AspectJAroundAdvice 适配——它本身就 implements MethodInterceptor，
 * 其 invoke() 内部把 MethodInvocation 包装成 ProceedingJoinPoint 再反射调用
 * 注解方法。也就是说注解式绕了一圈，落点正是本类直接实现的接口：
 * invocation.proceed() ≡ joinPoint.proceed()，短路不调 proceed ≡ 短路返回。
 * 织入差异只在"谁发现通知、谁创建代理"：注解式由
 * AnnotationAwareAspectJAutoProxyCreator 扫描 @Aspect 自动装配 Advisor；
 * 原生式由开发者手工注册 Advisor + 自动代理器。代理创建后两者的调用链
 * 完全同构（ReflectiveMethodInvocation 逐拦截器推进）。
 *
 * <p>静默降级风险（两条路线共同，必须讲透）：开关关闭后系统"看起来完全正常"
 * ——不报错、功能正确，但每个请求都打到 DB，洪峰下连接池耗尽才暴露。
 * 降级必须配套命中率/DB QPS 监控告警 + 开关变更审计（本类 warn 留痕），
 * 且只能是应急态。没有监控的静默降级比直接报错更危险。
 *
 * <p>语法机制：本类不加 @Component——它是演示组件，由测试的最小装配上下文
 * 显式注册（避免与生产注解切面在同一上下文叠加拦截同一批方法）；
 * enabled 经构造器传入而非 @Value，装配方决定开关值，两态测试各建一个上下文。
 */
public class CacheSwitchNativeInterceptorDemo implements MethodInterceptor {

    private static final Logger log = LoggerFactory.getLogger(CacheSwitchNativeInterceptorDemo.class);

    /**
     * 缓存总开关：true 放行，false 短路降级。
     * 非 final 为测试拨动/配置中心刷新预留可重绑定空间（与生产切面同纪律）。
     */
    private boolean enabled;

    /**
     * 【文章 27-16】构造器传入开关值：演示组件不绑定 @Value 属性源，
     * 由装配方（测试上下文）显式给定——两态测试各装配一个实例，互不串扰。
     */
    public CacheSwitchNativeInterceptorDemo(boolean enabled) {
        this.enabled = enabled;
    }

    /**
     * 【文章 27-16】环绕通知本体：与生产 @Around 版逐条等价的短路分流。
     *
     * <p>MethodInvocation 就是 @Around 的 ProceedingJoinPoint 的底层形态：
     * getMethod() 取被拦截方法（对应 joinPoint.getSignature()），
     * proceed() 执行目标方法（不调它 = 短路，这正是环绕通知独有的能力——
     * 前置/后置通知都阻止不了方法执行）。
     *
     * <p>分流语义：get/slidingGet → null（"缓存未命中"语义，调用方自然回源）；
     * set → 空操作；delete → false（"没删掉"的真实语义）；
     * 未知方法保守放行，不臆断短路语义。每次短路 warn 留痕——
     * 静默降级的最大风险是无人知晓，日志是最低成本的可观测性。
     */
    @Override
    public Object invoke(MethodInvocation invocation) throws Throwable {
        if (enabled) {
            return invocation.proceed();
        }
        String method = invocation.getMethod().getName();
        log.warn("缓存总开关已关闭（原生路线），降级直查数据库: method={}", method);
        return switch (method) {
            case "get", "slidingGet" -> null;
            case "delete" -> Boolean.FALSE;
            case "set" -> null;
            default -> invocation.proceed();
        };
    }

    /**
     * 【文章 27-16】装配助手：把本通知包装成"切点+通知"二合一的 Advisor。
     *
     * <p>StaticMethodMatcherPointcut：静态方法匹配器——matches(method, targetClass)
     * 只按目标类判定（RedisCacheUtil 及其子类），不做运行期参数匹配，
     * 判定结果可被代理框架缓存，零每次调用开销。对比注解式的
     * execution(* com.example.gavel.util.RedisCacheUtil.*(..)) 表达式：
     * 表达力等价（本场景只按类匹配），原生写法免 AspectJ 表达式解析依赖。
     *
     * <p>DefaultPointcutAdvisor 是 Spring AOP 最朴素的 Advisor 实现：
     * 一个切点 + 一个通知。注册为 Bean 后，DefaultAdvisorAutoProxyCreator
     * （测试装配提供）会扫描到它并给命中 Bean 创建代理。
     * 生产注解路线里这一步由 AnnotationAwareAspectJAutoProxyCreator
     * 扫描 @Aspect 自动完成——这就是两条路线"织入差异"的具体所在。
     */
    public static DefaultPointcutAdvisor advisorFor(CacheSwitchNativeInterceptorDemo interceptor) {
        Pointcut pointcut = new StaticMethodMatcherPointcut() {
            @Override
            public boolean matches(Method method, Class<?> targetClass) {
                // 只拦截缓存工具类：切点收窄到最小面，其余 Bean 零代理开销
                return RedisCacheUtil.class.isAssignableFrom(targetClass);
            }
        };
        return new DefaultPointcutAdvisor(pointcut, interceptor);
    }
}