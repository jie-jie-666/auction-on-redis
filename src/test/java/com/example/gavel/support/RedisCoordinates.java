package com.example.gavel.support;

/**
 * 【文章 27-16】Redis 坐标解析：容器外工具（守卫/清理）的统一取址入口。
 *
 * <p>业务作用：版本守卫与键清理运行在 Spring 容器之外，拿不到
 * @ConfigurationProperties 绑定结果，必须自行解析坐标。
 * 解析顺序固定：系统属性（内嵌设施写入）→ 环境变量（external 实测注入）
 * → 本地缺省。顺序即优先级，保证内嵌场景与云端场景互不串线。
 *
 * <p>语法机制：final 类 + 私有构造的纯静态工具；所有方法无副作用，
 * 可被任意测试设施重复调用。
 *
 * <p>可见性（任务26 开放）：原为包级私有，但各模块测试的 @AfterAll
 * 清理点需要跨包取同一坐标——旧写法硬编码 EmbeddedRedisServer.HOST +
 * null 密码 + db0，external 模式下会连错实例/错库（清理落空，残留污染
 * 下一轮）。开放为 public 后清理点统一经本工具取址：默认模式解析结果
 * 与内嵌坐标一致（行为不变），external 模式自动跟随云坐标 + db15。
 */
public final class RedisCoordinates {

    /** 【文章 27-16】工具类禁实例化 */
    private RedisCoordinates() {
    }

    /** 【文章 27-16】主机：系统属性 → REDIS_HOST → localhost */
    public static String host() {
        String fromProperty = System.getProperty("spring.data.redis.host");
        if (fromProperty != null && !fromProperty.isBlank()) {
            return fromProperty;
        }
        String fromEnv = System.getenv("REDIS_HOST");
        return fromEnv != null && !fromEnv.isBlank() ? fromEnv : "localhost";
    }

    /** 【文章 27-16】端口：系统属性 → REDIS_PORT → 6379 */
    public static int port() {
        String fromProperty = System.getProperty("spring.data.redis.port");
        if (fromProperty != null && !fromProperty.isBlank()) {
            return Integer.parseInt(fromProperty.trim());
        }
        String fromEnv = System.getenv("REDIS_PORT");
        return fromEnv != null && !fromEnv.isBlank() ? Integer.parseInt(fromEnv.trim()) : 6379;
    }

    /** 【文章 27-16】密码：系统属性 → REDIS_PASSWORD → 空（内嵌无密码） */
    public static String password() {
        String fromProperty = System.getProperty("spring.data.redis.password");
        if (fromProperty != null) {
            return fromProperty;
        }
        String fromEnv = System.getenv("REDIS_PASSWORD");
        return fromEnv != null ? fromEnv : "";
    }

    /** 【文章 27-16】库号：系统属性 → REDIS_DATABASE → 0（external 由 initializer 写入 15） */
    public static int database() {
        String fromProperty = System.getProperty("spring.data.redis.database");
        if (fromProperty != null && !fromProperty.isBlank()) {
            return Integer.parseInt(fromProperty.trim());
        }
        String fromEnv = System.getenv("REDIS_DATABASE");
        return fromEnv != null && !fromEnv.isBlank() ? Integer.parseInt(fromEnv.trim()) : 0;
    }
}