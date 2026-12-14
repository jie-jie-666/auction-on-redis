package com.example.gavel.support;

import org.springframework.boot.test.util.TestPropertyValues;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.Profiles;

import java.io.IOException;
import java.io.UncheckedIOException;

/**
 * 【文章 27-16】Spring 测试接入器：把内嵌 Redis 的动态坐标注入测试容器。
 *
 * <p>业务作用：@SpringBootTest 子类不需要各自写 @DynamicPropertySource——
 * 继承 AbstractEmbeddedRedisTest（或 @ContextConfiguration 引用本类）即一行接入。
 * 内嵌实例是 JVM 级共享单例：多个测试类复用同一 Spring 上下文与同一 Redis，
 * 避免每个类都起停进程（Windows 上进程创建昂贵，且端口反复占用易闪断）。
 *
 * <p>语法机制：ApplicationContextInitializer 在容器 refresh 之前回调，
 * 此时 Bean 尚未实例化，TestPropertyValues.applyTo 把属性以最高优先级
 * 插入 Environment——RedisProperties/Redisson 自动装配绑定到的就是内嵌坐标。
 * 同时写入 System property：版本守卫（ExecutionCondition）运行在
 * Spring 容器之外，只能从系统属性/环境变量拿坐标，两处必须一致。
 *
 * <p>隔离纪律：共享实例意味着键空间共享——各测试必须用唯一键名
 * （建议 RedisKeyConstants.TEST_PREFIX + 类名/UUID），禁止 FLUSHDB。
 *
 * <p>external 路由（任务26 修复断链）：旧实现无条件注入内嵌坐标，
 * 即使激活 external profile，云坐标也被最高优先级覆盖——云端实测
 * 永远到不了云。现在按模式分流：默认 profile 走内嵌（行为不变）；
 * external 模式不启动内嵌、不注入 TestPropertyValues，让
 * application-external.yml 的 REDIS_HOST/PORT/PASSWORD（环境变量）
 * 与 database=15 生效，并把同一云坐标同步写系统属性——容器外的
 * 版本守卫/清理工具与容器内客户端必须拿到同一坐标，否则版本探内嵌、
 * 业务写云端，守卫结论与实测对象分家（断链的第二种形态）。
 */
public class EmbeddedRedisContextInitializer
        implements ApplicationContextInitializer<ConfigurableApplicationContext> {

    /** JVM 级共享单例：volatile + synchronized 双检，懒启动、只启动一次 */
    private static volatile EmbeddedRedisServer shared;

    /**
     * 【文章 27-16】取共享实例：首次调用时启动并挂 JVM  shutdown 钩子兜底停止。
     * 钩子保证即使测试异常退出，redis-server 子进程也不残留。
     */
    public static synchronized EmbeddedRedisServer sharedServer() {
        if (shared == null) {
            try {
                EmbeddedRedisServer server = new EmbeddedRedisServer();
                server.start();
                Runtime.getRuntime().addShutdownHook(new Thread(server::stop, "embedded-redis-shutdown"));
                shared = server;
            } catch (IOException e) {
                throw new UncheckedIOException("内嵌 Redis 启动失败", e);
            }
        }
        return shared;
    }

    /**
     * 【文章 27-16】容器 refresh 前按模式注入坐标。
     * 默认 profile：内嵌坐标 + database 显式置 0（内嵌实例用默认库，
     * 防止 external 的 db15 残留串进来）。
     * 注意：绝不向 Environment 注入空字符串 password——Redisson 自动装配只判 null 不判空串，
     * password="" 会触发 AUTH 空密码，无密码服务端直接回
     * "ERR Client sent AUTH, but no password is set"（实测踩坑）。
     * 不设置该属性即保持 null，两端客户端都会自然跳过 AUTH。
     * 这条纪律针对的是 Environment 注入（Redisson/Lettuce 绑定）；
     * Pinned 内嵌设施写的"空串系统属性"是另一回事——它只服务容器外的
     * RespClient/清理工具（对空串跳过 AUTH），用于压住环境变量回退，
     * 见 EmbeddedRedisExtension.startEmbedded 的口令隔离注释。
     */
    @Override
    public void initialize(ConfigurableApplicationContext applicationContext) {
        // external 判定双通道：系统属性/环境变量（mvn -Dspring.profiles.active=external）
        // 或 Environment 已激活的 profile（@ActiveProfiles 场景，initializer 回调时
        // ConfigData 已处理完，acceptsProfiles 可读到）——两通道任一命中即云端路由
        boolean external = ExternalRedisGuard.isExternalMode()
                || applicationContext.getEnvironment().acceptsProfiles(Profiles.of("external"));
        if (external) {
            initializeExternal();
            return;
        }
        EmbeddedRedisServer server = sharedServer();
        String host = EmbeddedRedisServer.HOST;
        String port = String.valueOf(server.getPort());
        // 系统属性：供容器外的版本守卫/清理工具读取同一坐标
        System.setProperty("spring.data.redis.host", host);
        System.setProperty("spring.data.redis.port", port);
        // Environment 属性源：供容器内 RedisProperties/Redisson 自动装配绑定
        TestPropertyValues.of(
                "spring.data.redis.host=" + host,
                "spring.data.redis.port=" + port,
                "spring.data.redis.database=0"
        ).applyTo(applicationContext);
    }

    /**
     * 【文章 27-16】external 分支：只发布云坐标系统属性，不碰 Environment。
     * 坐标解析复用 RedisCoordinates（环境变量 → 缺省 localhost:16379，
     * 与 application-external.yml 的兜底值一致）；库号固定 15（与 yml 的
     * database: 15 同源约定，实测数据独占 15 号库与业务库物理隔离）。
     * 密码未设时清除系统属性而非写空串——不让上一轮测试的属性残留干扰本轮判定。
     * 解析细节（任务28 更正）：RedisCoordinates.password() 对"属性存在（含空串）"
     * 原样返回属性值，只有"属性不存在"才回退 REDIS_PASSWORD 环境变量。
     * 本分支清属性是安全的：external 模式下环境变量正是云口令来源，
     * 回退到它恰好正确；而 Pinned 内嵌设施必须反过来"写空串属性"压住
     * 环境变量回退（内嵌无口令，绝不能拿云口令去 AUTH），
     * 见 EmbeddedRedisExtension.startEmbedded。
     */
    private void initializeExternal() {
        // 同步 profile 标记：@ActiveProfiles 场景下容器外设施（守卫/扩展）也能识别 external
        System.setProperty("spring.profiles.active", "external");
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
}