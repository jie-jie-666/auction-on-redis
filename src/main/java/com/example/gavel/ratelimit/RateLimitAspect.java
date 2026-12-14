package com.example.gavel.ratelimit;

import com.example.gavel.common.BusinessException;
import com.example.gavel.common.RedisKeyConstants;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * 【文章 27-16】声明式限流切面：@Around 环绕 @RateLimit 方法，先判定后放行。
 * （判定委托 FixedWindowRateLimiter 的共享 Lua，本类不自写脚本；
 * 与 M1 缓存开关切面业务不同——那是读路径缓存治理，这是写路径入口防洪峰）
 *
 * <p>═══ 类头四问 ═══
 *
 * <p><b>① 为什么用它（不用会怎样）</b>：限流是典型横切关注点——出价、
 * 下单、登录都可能要限，规则若手写进每个方法体：拼键/判定/抛异常三件套
 * 散落各处，配额调整要改业务代码，新接口漏写就是裸奔。AOP 把三件套收敛
 * 到一个切面：业务方法只挂 @RateLimit 注解声明配额，方法体零限流代码。
 * 不用它的代价：BidController 这类"薄控制器"被迫掺入基础设施逻辑，
 * 冻结 API 契约的实现类被横切规则污染，可测试性与可读性双降。
 * 本切面守<b>拍品维度入口闸门</b>（合计洪峰），与 BidService 内部
 * <b>用户维度</b>限流（单账号刷价）分层——两道闸门维度不同、互不替代。
 *
 * <p><b>② 利用 Redis 的什么性质</b>：判定走 FixedWindowRateLimiter 的
 * Lua 脚本——INCR 单线程原子计数（并发请求串行判定，放行数精确）、
 * 只首设 TTL（窗口从首个请求起算，到期自动关窗重置配额）、
 * 拒绝也计数（重试风暴挤占窗口，防刷价语义严格）。
 * 本类不直接执行脚本，性质细节见 FixedWindowRateLimiter 逐行讲解。
 *
 * <p><b>③ 怎么实现</b>：@Aspect+@Component 注册为 Spring Bean，Boot 的
 * AopAutoConfiguration 自动代理 creator 扫描 @Aspect 并织入；
 * @Around("@annotation(rateLimit)") 匹配所有挂 @RateLimit 的方法并把
 * 注解实例绑定进参数；取首个 long 参数作拍品 id（约定：被注解方法首参
 * 即限流维度 id），拼键 RATE+"lot-entry:"+lotId 后 tryAcquire 判定；
 * 超限抛 BusinessException(4290)（GlobalExceptionHandler 统一翻译为
 * Result.fail，HTTP 仍 200——冻结契约形状不变），未超限 proceed 放行。
 *
 * <p><b>④ 同等或更优替代（只列同等或更好，附边界）</b>：
 * <ul>
 *   <li><b>原生 MethodInterceptor+Advisor（同等，无 aspectjweaver 依赖）</b>：
 *       纯 spring-aop 的等价织入（同为运行期动态代理），pom 缺 aspectjweaver
 *       时的备选路线；注解式声明更紧凑可读，本工程生产用注解式；</li>
 *   <li><b>网关/Sentinel 集群限流（平台治理更优）</b>：集群配额、熔断降级、
 *       热点参数规则更完备；边界是平台级组件运维更重，业务细粒度拍品维度
 *       用 Redis 注解式更轻——分层组合而非二选一；</li>
 *   <li><b>拦截器 HandlerInterceptor（Web 层同等偏前置）</b>：preHandle 也能
 *       在进控制器前限流，且拿得到完整请求上下文（按 URL/用户多维组合）；
 *       边界是只覆盖 Web 入口——服务层方法被内部调用时限流失效，
 *       AOP 织在方法上无论谁调都生效，本模块选 AOP。</li>
 * </ul>
 *
 * <p>语法机制：@Around 通知包裹整个方法执行——proceed() 之前是"前置判定"，
 * 抛异常即短路（方法体根本不执行，被拒请求零业务代价）；proceed() 的返回值
 * 与异常必须原样透传（吞掉任何一个都破坏业务语义）。@annotation(rateLimit)
 * 绑定形式让切面直接拿到注解实例（免反射查注解）；ProceedingJoinPoint.getArgs()
 * 返回实参数组，首参 instanceof Long 模式匹配（JDK 21）校验约定——
 * 配置错误（首参不是 long）在第一次调用就抛 IllegalStateException 快速暴露，
 * 绝不静默放行（静默放行=限流形同虚设，比报错更隐蔽）。
 * 代理边界：Spring AOP 是运行期代理织入，同类内部 this 调用不走代理、
 * 切面不生效——@RateLimit 必须挂在"会被外部调用的入口方法"上（控制器方法
 * 由 MVC 经代理调用，天然满足）。
 */
@Aspect
@Component
public class RateLimitAspect {

    /** 入口闸门键段：RATE+"lot-entry:"+lotId——与用户维度 RATE+"bid:"+userId 天然隔离 */
    private static final String ENTRY_KEY_SEGMENT = "lot-entry:";

    /** 唯一依赖：固定窗口限流器（共享 Lua 判定，本切面不自写脚本） */
    private final FixedWindowRateLimiter fixedWindowRateLimiter;

    /** 【文章 27-16】构造器注入：final 不可变，显式可测试（直接 new 传实例即可单测） */
    public RateLimitAspect(FixedWindowRateLimiter fixedWindowRateLimiter) {
        this.fixedWindowRateLimiter = fixedWindowRateLimiter;
    }

    /**
     * 【文章 27-16】环绕判定：先限流后放行，超限抛 4290 短路业务方法。
     *
     * <p>业务作用：热门拍品被大量账号围抢时，合计洪峰在进业务编排（号牌/
     * 防重/锁/DB 事务）之前就被挡掉——被拒请求不消耗号牌、不占防重键、
     * 不抢锁、不触 DB，代价最小（与 BidService 把用户限流放最前同一纪律）。
     *
     * <p>语法机制：@annotation(rateLimit) 切点绑定注解实例——limit/windowSeconds
     * 直接读注解属性，配额调整只改注解不动切面；Duration.ofSeconds 把秒属性
     * 转窗口时长（固定窗口 EXPIRE 秒粒度正好）；proceed() 原样透传返回值与
     * 异常（throws Throwable 是 AOP 契约——业务受检异常也必须能穿透）。
     * 拒绝也计数：被拒请求已计入窗口 count（FixedWindowRateLimiter 语义），
     * 重试风暴会挤占窗口配额，这正是防刷价的严格语义。
     *
     * @param joinPoint 连接点：getArgs() 取实参、proceed() 放行原方法
     * @param rateLimit 绑定的注解实例（配额与窗口声明）
     * @return 原方法返回值（未超限放行时原样透传）
     * @throws Throwable 原方法异常原样上抛；超限抛 BusinessException(4290)；
     *                   首参非 long 抛 IllegalStateException（配置错误快速暴露）
     */
    @Around("@annotation(rateLimit)")
    public Object aroundRateLimited(ProceedingJoinPoint joinPoint, RateLimit rateLimit) throws Throwable {
        Object[] args = joinPoint.getArgs();
        if (args.length == 0 || !(args[0] instanceof Long lotId)) {
            // 约定校验：首参必须是 long/Long 拍品 id——配置错误绝不静默放行
            throw new IllegalStateException("@RateLimit 要求方法首个参数为 long 拍品 id，实际："
                    + joinPoint.getSignature().toShortString());
        }
        String key = RedisKeyConstants.RATE + ENTRY_KEY_SEGMENT + lotId;
        if (!fixedWindowRateLimiter.tryAcquire(key, rateLimit.limit(),
                Duration.ofSeconds(rateLimit.windowSeconds()))) {
            // 超限短路：方法体不执行，4290 由 GlobalExceptionHandler 翻译为 Result.fail
            throw new BusinessException(4290, "出价过于频繁，请稍后再试");
        }
        // 未超限：放行原方法，返回值/异常原样透传（吞任何一个都破坏业务语义）
        return joinPoint.proceed();
    }
}