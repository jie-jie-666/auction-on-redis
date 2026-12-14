package com.example.gavel.demo.cache;

import com.example.gavel.support.PinnedEmbeddedRedisExtension;
import com.example.gavel.support.EmbeddedRedisServer;
import com.example.gavel.support.TestKeyCleanup;
import com.example.gavel.util.RedisCacheUtil;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.aop.support.AopUtils;
import org.springframework.aop.support.DefaultPointcutAdvisor;
import org.springframework.aop.framework.autoproxy.DefaultAdvisorAutoProxyCreator;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.serializer.GenericJackson2JsonRedisSerializer;
import org.springframework.data.redis.serializer.StringRedisSerializer;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【文章 27-16】【复杂】缓存总开关·原生路线两态测试：MethodInterceptor + Advisor 手工织入。
 *
 * <p>与注解式路线（RedisCacheSwitchAspect + RedisCacheUtilTest/RedisCacheSwitchOffTest）
 * 形成"同一问题两条实现路线"对照。本测试验证原生路线的开关两态语义
 * 与注解式<b>逐条等价</b>：
 * <ul>
 *   <li>enabled=true：set→get 原值、delete true（放行 proceed）；</li>
 *   <li>enabled=false：get/slidingGet→null、set 空操作、delete→false 键保留
 *       （短路不调 proceed）。</li>
 * </ul>
 *
 * <p>为什么用最小装配上下文而非 @SpringBootTest：生产上下文里已有
 * RedisCacheSwitchAspect 拦截 RedisCacheUtil——若在同一上下文叠加原生
 * Advisor，两个拦截器会串成链互相干扰，测不出"纯原生路线"的行为。
 * 本测试用 AnnotationConfigApplicationContext 手工装配三件套
 * （通知 + 切点 Advisor + DefaultAdvisorAutoProxyCreator），零生产切面污染。
 *
 * <p>底层等价性（注释讲透）：@Around 注解方法最终被 AspectJAroundAdvice
 * 适配——它本身 implements MethodInterceptor，invoke() 把 MethodInvocation
 * 包装成 ProceedingJoinPoint 再反射调用注解方法。所以 invocation.proceed()
 * ≡ joinPoint.proceed()，短路不调 proceed ≡ 短路返回。织入差异只在
 * "谁发现通知、谁创建代理"：注解式由 AnnotationAwareAspectJAutoProxyCreator
 * 扫描 @Aspect；原生式由本测试手工注册 Advisor + DefaultAdvisorAutoProxyCreator。
 *
 * <p>语法机制：@ExtendWith(PinnedEmbeddedRedisExtension.class) 起本类专属
 * 内嵌实例（随机端口，坐标写系统属性）——不起 Spring 测试容器，轻量；
 * 扩展的 beforeAll 先于测试类 @BeforeAll 执行，故 @BeforeAll 读端口时坐标已就绪。
 * 强制内嵌（Pinned）：连接工厂硬编码 EmbeddedRedisServer.HOST，装配目标
 * 就是内嵌实例，external 模式下也不随云路由（否则 HOST 与端口分家）。
 *
 * <p>【复杂】复杂点：①最小装配上下文防串扰——生产上下文已有
 * RedisCacheSwitchAspect 拦截 RedisCacheUtil，同上下文叠加原生 Advisor
 * 会两拦截器串链互相干扰，测不出纯原生路线，故用
 * AnnotationConfigApplicationContext 手工三件套零生产切面污染；
 * ②三件套缺一不可——autoProxyCreator 扫 Advisor 给命中切点 Bean 建
 * CGLIB 代理，static @Bean 让 BeanPostProcessor 尽早注册避免配置类提前
 * 实例化，缺它 Advisor 是摆设（AopUtils.isAopProxy 实证）；③底层等价性——
 * @Around 被 AspectJAroundAdvice 适配（它本身 implements MethodInterceptor），
 * invocation.proceed() ≡ joinPoint.proceed()，织入差异只在"谁发现通知谁建
 * 代理"；④Pinned 强制内嵌——专属实例随机端口坐标写系统属性，HOST 硬编码
 * external 不随云路由；⑤两态两上下文——EnabledConfig/DisabledConfig 继承
 * BaseConfig 差异收敛 interceptor 开关值一处，@AfterAll 关上下文释放 Lettuce
 * 连接，内嵌实例由扩展 afterAll 停（扩展回调后于用户 @AfterAll）。
 * 读者需注意：扩展 beforeAll 先于用户 @BeforeAll，故读端口时坐标已就绪。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：缓存总开关原生路线（MethodInterceptor + Advisor）
 *       的两态语义与注解式逐条等价：enabled=true 放行 proceed（set→get
 *       原值、delete true）；enabled=false 短路（get/slidingGet→null、
 *       set 空操作、delete→false 键保留），对应"同一问题两条实现路线"对照。</li>
 *   <li><b>②怎么测</b>：PinnedEmbeddedRedisExtension 专属内嵌实例（不起
 *       Spring 测试容器，轻量）+ 两个最小上下文；手工三件套装配；
 *       isAopProxy 断言代理真建了；关闭态用原生 template 直写键证存在、
 *       util 读仍 null（短路发生在 invoke 不调 proceed）；键全 CLEANUP
 *       前缀，@AfterAll 关上下文 + 定向清场。</li>
 *   <li><b>③为什么可以这样测</b>：最小上下文是隔离必要（排除生产切面
 *       串链干扰才能归因到原生路线本身）；三件套是 Spring AOP 织入机制
 *       事实；底层等价有框架源码依据（AspectJAroundAdvice 适配链）；
 *       Pinned 防 HOST-端口分家（装配目标必须就是本类专属实例）；
 *       扩展回调顺序是 JUnit 机制保证，非碰运气。</li>
 * </ul>
 */
@ExtendWith(PinnedEmbeddedRedisExtension.class)
class CacheSwitchNativeInterceptorDemoTest {

    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    private static AnnotationConfigApplicationContext enabledCtx;
    private static AnnotationConfigApplicationContext disabledCtx;

    /**
     * 【文章 27-16】起两个最小上下文：开关开/关各一个，互不串扰。
     * 端口读系统属性（EmbeddedRedisExtension 已写入）。
     */
    @BeforeAll
    static void bootContexts() {
        enabledCtx = new AnnotationConfigApplicationContext(EnabledConfig.class);
        disabledCtx = new AnnotationConfigApplicationContext(DisabledConfig.class);
    }

    /**
     * 【文章 27-16】共同装配基类：连接工厂/模板/工具/Advisor/自动代理器。
     * 子类只决定 interceptor 的开关值——两态差异收敛到一处。
     */
    abstract static class BaseConfig {

        /** 内嵌坐标：HOST 是 public 常量，端口读系统属性（扩展写入） */
        static int port() {
            return Integer.parseInt(System.getProperty("spring.data.redis.port"));
        }

        /** Lettuce 连接工厂：@Bean 生命周期自动回调 afterPropertiesSet 建连接 */
        @Bean
        LettuceConnectionFactory connectionFactory() {
            return new LettuceConnectionFactory(EmbeddedRedisServer.HOST, port());
        }

        /** JSON 模板：与生产同方案（键字符串、值 JSON 带类型指纹），String 往返可还原 */
        @Bean
        RedisTemplate<String, Object> redisTemplate(LettuceConnectionFactory factory) {
            RedisTemplate<String, Object> template = new RedisTemplate<>();
            template.setConnectionFactory(factory);
            template.setKeySerializer(new StringRedisSerializer());
            template.setValueSerializer(new GenericJackson2JsonRedisSerializer());
            return template;
        }

        /** 被拦截目标：构造器注入模板，与生产同一形态 */
        @Bean
        RedisCacheUtil redisCacheUtil(RedisTemplate<String, Object> template) {
            return new RedisCacheUtil(template);
        }

        /** 切点+通知二合一 Advisor：advisorFor 把拦截器包装成可织入形态 */
        @Bean
        DefaultPointcutAdvisor cacheSwitchAdvisor(CacheSwitchNativeInterceptorDemo interceptor) {
            return CacheSwitchNativeInterceptorDemo.advisorFor(interceptor);
        }

        /**
         * 自动代理器：扫描容器全部 Advisor Bean，给命中切点的 Bean 创建 CGLIB 代理。
         * static @Bean：BeanPostProcessor 应尽早注册，避免配置类被提前实例化。
         * 缺它则 Advisor 只是无人消费的摆设——三件套缺一不可。
         */
        @Bean
        static DefaultAdvisorAutoProxyCreator autoProxyCreator() {
            return new DefaultAdvisorAutoProxyCreator();
        }
    }

    /** 【文章 27-16】开关开启态装配：interceptor(true) */
    @Configuration
    static class EnabledConfig extends BaseConfig {
        @Bean
        CacheSwitchNativeInterceptorDemo interceptor() {
            return new CacheSwitchNativeInterceptorDemo(true);
        }
    }

    /** 【文章 27-16】开关关闭态装配：interceptor(false) */
    @Configuration
    static class DisabledConfig extends BaseConfig {
        @Bean
        CacheSwitchNativeInterceptorDemo interceptor() {
            return new CacheSwitchNativeInterceptorDemo(false);
        }
    }

    /**
     * 【文章 27-16】开启态：代理已织入 + 放行语义（set→get 原值、delete true）。
     *
     * <p>AopUtils.isAopProxy 断言代理真的创建了——若自动代理器缺位，
     * getBean 拿到裸对象，开关形同虚设。这是"三件套齐备"的实证。
     */
    @Test
    void enabledRouteProceedsNormally() {
        RedisCacheUtil util = enabledCtx.getBean(RedisCacheUtil.class);
        assertThat(AopUtils.isAopProxy(util))
                .as("DefaultAdvisorAutoProxyCreator 必须给命中切点的 Bean 创建代理")
                .isTrue();

        String key = CLEANUP.keyPrefix() + "native:enabled";
        util.set(key, "native-value", Duration.ofMinutes(5));
        assertThat(util.get(key)).isEqualTo("native-value");
        assertThat(util.delete(key)).isTrue();
        assertThat(util.get(key)).isNull();
    }

    /**
     * 【文章 27-16】关闭态：短路语义与注解式逐条等价。
     *
     * <p>get/slidingGet→null（键存在也短路）、set 空操作、delete→false 键保留。
     * 用原生 redisTemplate 直接写键证明键真实存在，util 读仍 null——
     * 短路发生在 invoke() 不调 proceed，与 @Around 不调 joinPoint.proceed() 同构。
     */
    @Test
    void disabledRouteShortCircuitsIdenticallyToAnnotation() {
        RedisCacheUtil util = disabledCtx.getBean(RedisCacheUtil.class);
        RedisTemplate<String, Object> template = disabledCtx.getBean("redisTemplate", RedisTemplate.class);
        assertThat(AopUtils.isAopProxy(util)).isTrue();

        String key = CLEANUP.keyPrefix() + "native:disabled";
        template.opsForValue().set(key, "real-value");
        assertThat(template.hasKey(key)).isTrue();

        assertThat(util.get(key))
                .as("原生路线关闭：get 短路 null（≡ 注解式）")
                .isNull();
        assertThat(util.slidingGet(key, Duration.ofMinutes(5))).isNull();

        String setKey = CLEANUP.keyPrefix() + "native:set-noop";
        util.set(setKey, "ignored", Duration.ofMinutes(5));
        assertThat(template.hasKey(setKey)).isFalse();

        assertThat(util.delete(key)).isFalse();
        assertThat(template.hasKey(key))
                .as("delete 空操作，键原样保留（≡ 注解式）")
                .isTrue();
    }

    /**
     * 【文章 27-16】类级清场：关上下文（释放 Lettuce 连接）+ 清 runId 键。
     * 内嵌实例由 EmbeddedRedisExtension 的 afterAll 停止（扩展回调后于用户 @AfterAll）。
     */
    @AfterAll
    static void shutdown() {
        if (enabledCtx != null) {
            enabledCtx.close();
        }
        if (disabledCtx != null) {
            disabledCtx.close();
        }
        CLEANUP.cleanup();
    }
}