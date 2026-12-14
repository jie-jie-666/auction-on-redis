package com.example.gavel.support;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 【文章 27-16】最小 RESP 协议客户端：裸 Socket 直连 Redis，不依赖任何客户端库。
 *
 * <p>业务作用：测试基础设施的"听诊器"——就绪探测（PING）、版本守卫（INFO server）、
 * 键清理（SCAN/UNLINK）都走它。为什么不用 Lettuce/Jedis：
 * 守卫与清理发生在 Spring 容器之外（甚至容器启动之前），裸协议零依赖、
 * 行为完全可控，还能在文章里逐字节展示 RESP 报文，一举两得。
 *
 * <p>语法机制：RESP2 请求统一为"数组 of 批量字符串"：
 * {@code *<参数个数>\r\n$<字节长>\r\n<参数>\r\n...}；
 * 回复按首字节分派：+简单串 / -错误 / :整数 / $批量串 / *数组。
 * 实现 AutoCloseable 以配合 try-with-resources 保证 Socket 必被关闭。
 */
public final class RespClient implements AutoCloseable {

    private final Socket socket;
    private final BufferedOutputStream out;
    private final BufferedInputStream in;

    /**
     * 【文章 27-16】建连 + 可选 AUTH/SELECT。
     * 连接超时 2s（守卫场景快速失败），读超时 5s（防半开连接永久阻塞）。
     * password 为空则跳过 AUTH；database 为 0 则跳过 SELECT（默认库）。
     */
    public RespClient(String host, int port, String password, int database) throws IOException {
        socket = new Socket();
        socket.connect(new InetSocketAddress(host, port), 2000);
        socket.setSoTimeout(5000);
        out = new BufferedOutputStream(socket.getOutputStream());
        in = new BufferedInputStream(socket.getInputStream());
        if (password != null && !password.isBlank()) {
            command("AUTH", password);
        }
        if (database != 0) {
            command("SELECT", String.valueOf(database));
        }
    }

    /**
     * 【文章 27-16】发送任意命令并读回回复。
     * 参数按 UTF-8 字节长度计长（$ 后是字节数不是字符数，中文键名必踩的点）。
     * 返回类型随回复而变：String（+/$）、Long（:）、List&lt;Object&gt;（*）。
     */
    public Object command(String... args) throws IOException {
        StringBuilder request = new StringBuilder("*").append(args.length).append("\r\n");
        for (String arg : args) {
            byte[] bytes = arg.getBytes(StandardCharsets.UTF_8);
            request.append('$').append(bytes.length).append("\r\n").append(arg).append("\r\n");
        }
        out.write(request.toString().getBytes(StandardCharsets.UTF_8));
        out.flush();
        return readReply();
    }

    /** 【文章 27-16】就绪探测便捷方法：成功返回 "PONG" */
    public String ping() throws IOException {
        return (String) command("PING");
    }

    /** 【文章 27-16】取 INFO server 段原文：版本守卫从中解析 redis_version */
    public String infoServer() throws IOException {
        return (String) command("INFO", "server");
    }

    /**
     * 【文章 27-16】按首字节分派解析回复。
     * 错误回复（- 开头）直接抛 IOException——测试工具场景下
     * 命令失败就该立刻暴露，而不是把错误串当正常值往下传。
     */
    private Object readReply() throws IOException {
        int type = in.read();
        if (type == -1) {
            throw new IOException("连接被服务端关闭");
        }
        return switch (type) {
            case '+' -> readLine();
            case '-' -> throw new IOException("Redis 错误回复: " + readLine());
            case ':' -> Long.parseLong(readLine());
            case '$' -> {
                int length = Integer.parseInt(readLine());
                if (length == -1) {
                    yield null; // 空批量串（键不存在等）
                }
                byte[] payload = in.readNBytes(length);
                in.readNBytes(2); // 尾部 \r\n
                yield new String(payload, StandardCharsets.UTF_8);
            }
            case '*' -> {
                int count = Integer.parseInt(readLine());
                List<Object> items = new ArrayList<>(Math.max(count, 0));
                for (int i = 0; i < count; i++) {
                    items.add(readReply());
                }
                yield items;
            }
            default -> throw new IOException("未知回复类型: " + (char) type);
        };
    }

    /** 【文章 27-16】读一行（到 \r\n 为止）：RESP 的行协议基础 */
    private String readLine() throws IOException {
        StringBuilder line = new StringBuilder();
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\r') {
                in.read(); // 消费 '\n'
                return line.toString();
            }
            line.append((char) b);
        }
        throw new IOException("读行时连接被截断");
    }

    /** 【文章 27-16】关闭 Socket：try-with-resources 自动调用，杜绝句柄泄漏 */
    @Override
    public void close() throws IOException {
        socket.close();
    }
}