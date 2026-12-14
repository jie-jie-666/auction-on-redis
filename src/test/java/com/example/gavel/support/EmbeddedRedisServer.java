package com.example.gavel.support;

import redis.embedded.RedisServer;

import java.io.IOException;
import java.net.ServerSocket;
import java.time.Duration;
import java.time.Instant;

/**
 * 【文章 27-16】内嵌 Redis 服务器工具：测试期在 JVM 旁拉起真实 redis-server 进程。
 *
 * <p>业务作用：让全部 Redis 测试免安装、免 Docker、免外网——
 * embedded-redis 1.4.4 的 jar 内置各平台二进制（Windows amd64 为
 * redis-server 5.0.14.1），解压到临时目录后以子进程方式启动。
 * 测试跑的是真实服务端而非模拟桩，命令语义/过期/持久化行为与生产一致。
 *
 * <p>真实 API 说明（已解包 jar 核实，非凭记忆）：codemonstur 分支的入口是
 * {@code RedisServer.newRedisServer()} 返回 {@code redis.embedded.core.RedisServerBuilder}，
 * 支持 port/bind/setting/executableProvider/onShutdownForceStop；
 * 可执行文件接口叫 ExecutableProvider（旧 kstyrc 分支的 RedisExecProvider 不存在）。
 *
 * <p>三个关键防御：
 * <ol>
 *   <li>随机空闲端口：ServerSocket(0) 让 OS 分配，多测试类/多模块并行不撞端口；</li>
 *   <li>bind 127.0.0.1：只绑回环，Windows 防火墙不会弹"允许访问网络"对话框
 *       （绑 0.0.0.0 会弹，无人值守的 CI 上直接卡死）；</li>
 *   <li>就绪等待：start() 返回不等于可服务，用裸 Socket PING 轮询到 PONG
 *       才放行，杜绝"连接拒绝"型闪断失败。</li>
 * </ol>
 */
public final class EmbeddedRedisServer implements AutoCloseable {

    /** 回环地址：与 bind 配置一致，测试连接一律用它 */
    public static final String HOST = "127.0.0.1";

    private final RedisServer server;
    private final int port;
    private boolean started;

    /**
     * 【文章 27-16】默认构造：随机空闲端口。绝大多数测试用这个。
     */
    public EmbeddedRedisServer() throws IOException {
        this(findFreePort());
    }

    /**
     * 【文章 27-16】指定端口构造：需要固定坐标复现问题时使用。
     * setting 以"键 值"整串传入（builder 原样拼进命令行）；
     * maxmemory 128mb 给内嵌实例限内存，防止测试机被吃满；
     * onShutdownForceStop(true)：优雅 SHUTDOWN 失败时强杀子进程，
     * 避免 Windows 上偶发的进程残留占用端口。
     */
    public EmbeddedRedisServer(int port) throws IOException {
        this.port = port;
        this.server = RedisServer.newRedisServer()
                .port(port)
                .bind(HOST)
                .setting("maxmemory 128mb")
                .onShutdownForceStop(true)
                .build();
    }

    /**
     * 【文章 27-16】启动并等待就绪。synchronized 防重复 start；
     * 就绪判定是裸协议 PING→PONG（不依赖任何客户端库的握手逻辑）。
     */
    public synchronized void start() throws IOException {
        if (started) {
            return;
        }
        server.start();
        awaitReady(Duration.ofSeconds(20));
        started = true;
    }

    /**
     * 【文章 27-16】停止子进程。stop 内部走 SHUTDOWN，失败时
     * onShutdownForceStop 兜底强杀；幂等——未启动或已停止时直接返回。
     */
    public synchronized void stop() {
        if (!started) {
            return;
        }
        try {
            server.stop();
        } catch (IOException e) {
            throw new IllegalStateException("内嵌 Redis 停止失败", e);
        } finally {
            started = false;
        }
    }

    /** 【文章 27-16】实际监听端口：注入 spring.data.redis.port 用 */
    public int getPort() {
        return port;
    }

    /** 【文章 27-16】AutoCloseable 适配：try-with-resources 场景自动 stop */
    @Override
    public void close() {
        stop();
    }

    /**
     * 【文章 27-16】探测空闲端口：ServerSocket(0) 由 OS 分配后立即释放。
     * 存在极小的"释放→被抢"竞态窗口，测试场景可接受；真撞上时
     * start 会失败并暴露端口号，重跑即可。
     */
    public static int findFreePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            socket.setReuseAddress(true);
            return socket.getLocalPort();
        }
    }

    /**
     * 【文章 27-16】就绪轮询：每 100ms 试一次 PING，直到 PONG 或超时。
     * 连接失败/读失败都视为"还没就绪"继续等；超时抛异常并带上端口号，
     * 让失败信息可直接定位是哪个实例没起来。
     */
    private void awaitReady(Duration timeout) throws IOException {
        Instant deadline = Instant.now().plus(timeout);
        IOException last = null;
        while (Instant.now().isBefore(deadline)) {
            try (RespClient client = new RespClient(HOST, port, null, 0)) {
                if ("PONG".equals(client.ping())) {
                    return;
                }
            } catch (IOException e) {
                last = e;
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("等待内嵌 Redis 就绪时被中断", e);
            }
        }
        throw new IOException("内嵌 Redis 在 " + timeout.toSeconds()
                + "s 内未就绪（端口 " + port + "）", last);
    }
}