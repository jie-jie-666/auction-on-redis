package com.example.gavel.ratelimit;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 【文章 27-16】声明式限流注解：方法级固定窗口配额，由 RateLimitAspect 环绕织入。
 *
 * <p>═══ 类头四问 ═══
 *
 * <p><b>① 为什么用它（不用会怎样）</b>：把"入口限流"从业务代码里剥出来——
 * BidService 内部已有<b>用户维度</b>限流（10 次/10 秒，防单账号脚本刷价），
 * 但热门拍品可能被<b>大量不同账号</b>同时围抢：每个账号都合法，合计洪峰
 * 却足以打穿锁竞争与 DB 连接池。拍品维度的入口闸门必须在请求进业务编排
 * 之前就拒绝超额流量。不用注解式声明，每个接口都要手写"拼键→判定→抛 4290"
 * 三件套：规则散落各处、配额调整要改业务代码、新接口必有一处漏写。
 * 注解+AOP 让限流成为可声明的横切关注点——方法签名/URL/请求响应形状
 * 分毫不动（冻结 API 契约不受影响），配额调整只改注解参数。
 *
 * <p><b>② 利用 Redis 的什么性质</b>：本注解只是元数据，不触 Redis——
 * 判定委托 FixedWindowRateLimiter 的共享 Lua（INCR 原子计数+只首设 TTL+
 * 超限拒绝），利用的是 Redis 单线程命令原子性与 TTL 自动关窗
 * （性质细节见 FixedWindowRateLimiter 类注释的逐行讲解）。
 *
 * <p><b>③ 怎么实现</b>：@Target(METHOD)+@Retention(RUNTIME)——AOP 运行期
 * 反射读取的前提；limit/windowSeconds 两个属性声明配额与窗口；
 * RateLimitAspect 的 @Around("@annotation(rateLimit)") 绑定本注解，
 * 取被拦截方法首个 long 参数作拍品 id，拼键 RATE+"lot-entry:"+lotId
 * 后走固定窗口判定，超限抛 BusinessException(4290)。
 *
 * <p><b>④ 同等或更优替代（只列同等或更好，附边界）</b>：
 * <ul>
 *   <li><b>原生 MethodInterceptor+Advisor（同等，工程对照）</b>：不依赖
 *       aspectjweaver 的纯 spring-aop 写法，织入机制等价（同为运行期动态
 *       代理）；注解式可读性更好、声明更紧凑，本工程生产用注解式；</li>
 *   <li><b>滑动窗口/令牌桶路线（精度或突发友好更优）</b>：固定窗口有临界
 *       双倍突发边界（demo.rate.FixedWindowBurstDemo 实证），作入口粗筛
 *       足够（精细防线在 BidService 用户维度）；需要任意连续窗口严格限额
 *       时换 SlidingWindowRateLimiter，需要受控突发时换 TokenBucketRateLimiter
 *       ——切面只依赖判定语义，换路线不动注解；</li>
 *   <li><b>Sentinel/网关集群限流（规则丰富度更优）</b>：平台级治理更完备
 *       （熔断/热点参数/集群配额）；业务细粒度拍品维度用 Redis 注解式更轻，
 *       两者分层组合而非二选一。</li>
 * </ul>
 *
 * <p>语法机制：@Documented 让 javadoc 携带注解信息；属性默认值即生产配额
 * （50 次/10 秒——入口防洪峰闸门，正常竞买人远低于此，冒烟单笔出价绝不
 * 触发）；注解本身无状态，配额语义全部由切面解释执行。
 */
@Documented
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface RateLimit {

    /**
     * 【文章 27-16】窗口内放行配额（次）：默认 50——拍品维度入口闸门，
     * 与 BidService 用户维度 10 次/10 秒分层（闸门挡合计洪峰，用户限流防单账号刷价）。
     */
    long limit() default 50;

    /**
     * 【文章 27-16】窗口时长（秒）：默认 10——固定窗口秒粒度正好
     * （FixedWindowRateLimiter 的 EXPIRE 以秒为单位，亚秒窗口会被取整失真）。
     */
    long windowSeconds() default 10;
}