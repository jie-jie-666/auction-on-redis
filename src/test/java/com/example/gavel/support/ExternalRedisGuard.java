package com.example.gavel.support;

import org.junit.jupiter.api.Assumptions;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 【文章 27-16】external 实测守卫：云端 Redis 不可达时整类跳过而非红掉。
 *
 * <p>业务作用：external profile 的测试依赖真实云端实例（REDIS_HOST 等
 * 环境变量注入）。本地没配环境变量、或云端实例暂不可达时，
 * 这些测试应当"体面跳过"（Assumptions 失败 = skipped），
 * 而不是连接超时红一片——红掉会掩盖真正的代码问题。
 *
 * <p>用法（三个入口，按场景选）：
 * <ol>
 *   <li>Spring 测试基类经 ExternalProfileCondition 自动接线（类级闸门，
 *       先于容器加载评估——不可达时容器根本不启动）；</li>
 *   <li>纯 JUnit 测试类 @BeforeAll 首行调用
 *       {@code assumeExternalRedisAvailable()}——非 external 模式零操作，
 *       external 不可达则整类 skipped；</li>
 *   <li>设施内部用 {@code isExternalMode()} / {@code externalReachable()}
 *       做路由分支（initializer/扩展据此决定注入内嵌还是云坐标）。</li>
 * </ol>
 *
 * <p>语法机制：Assumptions.assumeTrue 不满足时抛 TestAbortedException，
 * JUnit 将其记为 skipped；2s 连接超时快速失败，不让 CI 干等。
 * 注意与版本守卫的分工：本守卫管"可达性"，@RequiresRedisVersion 管"版本能力"。
 *
 * <p>版本标注（实测证据纪律）：external 可达时探一次 INFO server，
 * 把实际 redis_version 与平台（os 行）输出到测试日志——云侧跑的证据链
 * 必须能回答"到底连的哪个版本"，本地内嵌与云端的守卫结果按版本区分标注。
 */
public final class ExternalRedisGuard {

    /** 从 INFO server 输出提取版本号：redis_version:8.2.13 */
    private static final Pattern VERSION_PATTERN =
            Pattern.compile("redis_version:([0-9]+(?:\\.[0-9]+)*)");

    /** 从 INFO server 输出提取平台行：os:Linux 6.8.0 x86_64（平台差异如实标注） */
    private static final Pattern OS_PATTERN = Pattern.compile("(?m)^os:(.*)$");

    /** 可达性 JVM 级缓存：几十个测试类共享一次探测结论，不反复连 2s */
    private static volatile Boolean reachableCache;

    /** 版本横幅只输出一次：证据日志里一行定版，不随测试类刷屏 */
    private static final AtomicBoolean VERSION_PRINTED = new AtomicBoolean();

    /** 【文章 27-16】工具类禁实例化 */
    private ExternalRedisGuard() {
    }

    /**
     * 【文章 27-16】是否 external 模式：系统属性 spring.profiles.active
     * （mvn -Dspring.profiles.active=external 或 initializer 同步写入）
     * → 环境变量 SPRING_PROFILES_ACTIVE，按逗号分词精确匹配 external。
     * 分词而非 contains：避免 "external-foo" 这类 profile 名误命中。
     */
    public static boolean isExternalMode() {
        return hasExternalProfile(System.getProperty("spring.profiles.active"))
                || hasExternalProfile(System.getenv("SPRING_PROFILES_ACTIVE"));
    }

    /** 【文章 27-16】逗号分隔的 profile 列表里是否含 external（ trim 后精确比对） */
    private static boolean hasExternalProfile(String profiles) {
        if (profiles == null || profiles.isBlank()) {
            return false;
        }
        for (String profile : profiles.split(",")) {
            if ("external".equals(profile.trim())) {
                return true;
            }
        }
        return false;
    }

    /**
     * 【文章 27-16】可达性假设（external 感知版）：非 external 模式直接返回
     * （默认内嵌跑零影响）；external 模式下未设 REDIS_HOST 或 2s 内连不上
     * 都跳过，原因写明坐标，报告里可追溯。可达则输出实际版本横幅。
     */
    public static void assumeExternalRedisAvailable() {
        if (!isExternalMode()) {
            return;
        }
        String host = redisHost();
        Assumptions.assumeTrue(host != null && !host.isBlank(),
                "未设置 REDIS_HOST 环境变量，跳过 external 实测");
        int port = redisPort();
        Assumptions.assumeTrue(canConnect(host, port, 2000),
                "Redis " + host + ":" + port + " 在 2s 内不可达，跳过 external 实测");
        announceVersionOnce(host, port);
    }

    /**
     * 【文章 27-16】可达性探测（供类级闸门用，不抛异常只回布尔）：
     * 结论 JVM 级缓存——首个测试类探一次，后续类直接复用，
     * 全量 external 跑不会每类都等 2s 超时。
     */
    public static boolean externalReachable() {
        Boolean cached = reachableCache;
        if (cached != null) {
            return cached;
        }
        synchronized (ExternalRedisGuard.class) {
            if (reachableCache == null) {
                String host = redisHost();
                reachableCache = host != null && !host.isBlank()
                        && canConnect(host, redisPort(), 2000);
            }
            return reachableCache;
        }
    }

    /**
     * 【文章 27-16】版本标注横幅：INFO server 取 redis_version + os，
     * 整个 JVM 只输出一次（AtomicBoolean CAS 抢占）。探测失败不拦测试
     * ——版本标注是证据增强，守卫职责到"能连上"为止，认证/命令问题
     * 留给后续设施暴露。
     */
    public static void announceVersionOnce(String host, int port) {
        if (!VERSION_PRINTED.compareAndSet(false, true)) {
            return;
        }
        try (RespClient client = new RespClient(host, port, RedisCoordinates.password(), 0)) {
            String info = client.infoServer();
            Matcher version = VERSION_PATTERN.matcher(info);
            Matcher os = OS_PATTERN.matcher(info);
            System.out.println("[external] 云 Redis 实测版本 redis_version="
                    + (version.find() ? version.group(1) : "未知")
                    + " @ " + host + ":" + port
                    + "（平台 " + (os.find() ? os.group(1).trim() : "未知") + "）");
        } catch (IOException e) {
            System.out.println("[external] 版本标注探测失败（" + host + ":" + port + "）："
                    + e.getMessage() + "——不影响守卫放行，版本以 INFO 实测为准");
        }
    }

    /** 【文章 27-16】external 目标主机：REDIS_HOST 环境变量（云坐标唯一来源） */
    public static String redisHost() {
        return System.getenv("REDIS_HOST");
    }

    /** 【文章 27-16】external 目标端口：REDIS_PORT → 缺省 16379（与 external.yml 兜底一致） */
    public static int redisPort() {
        return parsePort(System.getenv("REDIS_PORT"));
    }

    /**
     * 【文章 27-16】裸 Socket 探活：只验证 TCP 可达，不发命令——
     * 守卫职责到"能连上"为止，认证/版本问题留给后续设施暴露。
     */
    public static boolean canConnect(String host, int port, int timeoutMillis) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, port), timeoutMillis);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /** 【文章 27-16】端口解析：缺省 16379（external 模板的约定端口），非法值同样回缺省 */
    private static int parsePort(String raw) {
        if (raw == null || raw.isBlank()) {
            return 16379;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            return 16379;
        }
    }
}