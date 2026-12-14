package com.example.gavel.support;

import org.junit.jupiter.api.extension.AfterAllCallback;
import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.ExtensionContext;

import java.io.IOException;
import java.io.UncheckedIOException;

/**
 * 【文章 27-16】纯 JUnit 扩展：不起 Spring 容器也能用真实 Redis。
 *
 * <p>业务作用：协议级/工具级测试（如版本守卫、RESP 客户端）只需要一个
 * 真实 Redis，不需要整个应用上下文——Spring 容器启动秒级开销能省则省。
 * 用法：测试类上 {@code @ExtendWith(EmbeddedRedisExtension.class)}。
 *
 * <p>双模式路由（任务26 修复断链）：
 * <ul>
 *   <li>默认 profile：起本类专属内嵌实例（随机端口），类间完全隔离；</li>
 *   <li>external 模式：不起内嵌，改发布云坐标（REDIS_HOST/PORT/PASSWORD
 *       环境变量 + db15）——旧实现无条件起内嵌并覆盖系统属性，把
 *       initializer 发布的云坐标顶掉，M6 等纯 JUnit 测试在 external 下
 *       仍连内嵌 5.0，版本守卫永远跳过（断链的第三种形态）。</li>
 * </ul>
 * 断言绑定内嵌特性的测试（版本必须 5.0 线/验证进程起停/硬编码 HOST）
 * 改用 {@link PinnedEmbeddedRedisExtension} 强制内嵌，不受模式影响。
 *
 * <p>生命周期：BeforeAll 发布坐标（内嵌或云），AfterAll 停实例（若有）
 * 并恢复系统属性原值，避免污染同 JVM 里后续测试类。坐标写入系统属性，
 * 让运行在容器外的版本守卫/清理工具拿到同一坐标。
 *
 * <p>语法机制：实例与旧属性值存进 ExtensionContext.Store（按测试类作用域），
 * 而不是扩展类字段——JUnit 扩展实例的复用策略随注册方式变化，
 * Store 是官方保证"每个测试类一份"的存取点。
 */
public class EmbeddedRedisExtension implements BeforeAllCallback, AfterAllCallback {

    private static final ExtensionContext.Namespace NAMESPACE =
            ExtensionContext.Namespace.create(EmbeddedRedisExtension.class);
    private static final String SERVER_KEY = "server";
    private static final String OLD_HOST_KEY = "oldHost";
    private static final String OLD_PORT_KEY = "oldPort";
    private static final String OLD_PASSWORD_KEY = "oldPassword";
    private static final String OLD_DATABASE_KEY = "oldDatabase";

    /**
     * 【文章 27-16】类级前置：按模式发布坐标。
     * external 分支只发布云坐标（与 initializer 的 external 分支同源：
     * RedisCoordinates 解析环境变量，库号固定 15）；默认分支起专属内嵌。
     */
    @Override
    public void beforeAll(ExtensionContext context) {
        ExtensionContext.Store store = context.getStore(NAMESPACE);
        saveOldCoordinates(store);
        if (routeExternal()) {
            publishExternalCoordinates();
        } else {
            startEmbedded(store);
        }
    }

    /**
     * 【文章 27-16】类级后置：停实例（内嵌分支才有）、恢复系统属性原值。
     * 恢复而不是清空：若本类之前已有别的设施设置过坐标，不能越权抹掉。
     */
    @Override
    public void afterAll(ExtensionContext context) {
        ExtensionContext.Store store = context.getStore(NAMESPACE);
        EmbeddedRedisServer server = store.get(SERVER_KEY, EmbeddedRedisServer.class);
        if (server != null) {
            server.stop();
        }
        restore(store, OLD_HOST_KEY, "spring.data.redis.host");
        restore(store, OLD_PORT_KEY, "spring.data.redis.port");
        restore(store, OLD_PASSWORD_KEY, "spring.data.redis.password");
        restore(store, OLD_DATABASE_KEY, "spring.data.redis.database");
    }

    /**
     * 【文章 27-16】路由钩子：true=external 云坐标，false=专属内嵌。
     * protected 供 PinnedEmbeddedRedisExtension 覆写恒 false——
     * 模板方法模式：起停/保存/恢复的骨架不变，子类只改路由决策。
     */
    protected boolean routeExternal() {
        return ExternalRedisGuard.isExternalMode();
    }

    /**
     * 【文章 27-16】默认分支：起本类专属内嵌实例并发布完整四属性。
     * database 显式置 0、密码显式置空串：external 全量跑时 initializer 可能已写入
     * db15/云密码，本类期间若不清掉，TestKeyCleanup 会向内嵌实例 SELECT 15
     * ——写入落 db0、清理扫 db15，清理落空断言失败（库号必须跟随实例）。
     * 启动失败包装为 UncheckedIOException 直接让测试类报错——
     * 基础设施起不来时静默跳过会掩盖环境问题。
     */
    protected void startEmbedded(ExtensionContext.Store store) {
        try {
            EmbeddedRedisServer server = new EmbeddedRedisServer();
            server.start();
            store.put(SERVER_KEY, server);
            System.setProperty("spring.data.redis.host", EmbeddedRedisServer.HOST);
            System.setProperty("spring.data.redis.port", String.valueOf(server.getPort()));
            System.setProperty("spring.data.redis.database", "0");
            // ★口令隔离（任务28 云侧实测修复）：必须写"空串属性"而非 clearProperty。
            // RedisCoordinates.password() 的解析顺序：系统属性（非 null 即原样返回，
            // 含空串）→ REDIS_PASSWORD 环境变量 → 空。external 全量跑时环境变量里
            // 是云口令，clearProperty 只清掉属性层，解析会回退到环境变量拿云口令
            // ——而本类起的是无口令内嵌实例，RespClient/TestKeyCleanup/版本探针
            // 拿云口令发 AUTH，服务端回 "ERR Client sent AUTH, but no password is set"
            // （VersionGuardTest/EmbeddedRedisStartupTest/CacheSwitch 拦截器演示四类实测报错）。
            // 写空串把属性层钉死：password() 回空串，消费方对空串一律跳过 AUTH，
            // 内嵌实例保持无口令。external 分支的 publishExternalCoordinates 不受影响
            // （云口令照写属性）；afterAll 恢复原值，零残留。默认 profile 下环境变量
            // 本就未设，空串与旧行为（解析回空）完全等价。
            System.setProperty("spring.data.redis.password", "");
        } catch (IOException e) {
            throw new UncheckedIOException("内嵌 Redis 启动失败", e);
        }
    }

    /**
     * 【文章 27-16】external 分支：发布云坐标四属性（host/port/password/database）。
     * 密码未设时清除属性而非写空串——与 initializer 的 external 分支同款纪律，
     * RespClient/RedisCoordinates 对空串跳过 AUTH，清掉杜绝残留干扰。
     */
    protected void publishExternalCoordinates() {
        System.setProperty("spring.data.redis.host", RedisCoordinates.host());
        System.setProperty("spring.data.redis.port", String.valueOf(RedisCoordinates.port()));
        System.setProperty("spring.data.redis.database", "15");
        String password = RedisCoordinates.password();
        if (password.isBlank()) {
            System.clearProperty("spring.data.redis.password");
        } else {
            System.setProperty("spring.data.redis.password", password);
        }
    }

    /**
     * 【文章 27-16】保存四个坐标属性的原值。
     * Store 不接受 null 值：原属性不存在时不存，restore 时按 null 处理（clear）。
     */
    private void saveOldCoordinates(ExtensionContext.Store store) {
        saveIfPresent(store, OLD_HOST_KEY, "spring.data.redis.host");
        saveIfPresent(store, OLD_PORT_KEY, "spring.data.redis.port");
        saveIfPresent(store, OLD_PASSWORD_KEY, "spring.data.redis.password");
        saveIfPresent(store, OLD_DATABASE_KEY, "spring.data.redis.database");
    }

    /** 【文章 27-16】属性存在才入 Store（null 不能存，restore 对缺失键回 clear） */
    private void saveIfPresent(ExtensionContext.Store store, String storeKey, String property) {
        String old = System.getProperty(property);
        if (old != null) {
            store.put(storeKey, old);
        }
    }

    /** 【文章 27-16】恢复单个系统属性：原值为 null 则 clear，否则写回 */
    private void restore(ExtensionContext.Store store, String oldKey, String property) {
        String old = store.get(oldKey, String.class);
        if (old == null) {
            System.clearProperty(property);
        } else {
            System.setProperty(property, old);
        }
    }
}