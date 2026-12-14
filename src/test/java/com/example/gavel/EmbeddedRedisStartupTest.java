package com.example.gavel;

import com.example.gavel.support.PinnedEmbeddedRedisExtension;
import com.example.gavel.support.RespClient;
import com.example.gavel.support.TestKeyCleanup;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.io.IOException;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【文章 27-16】【复杂】内嵌 Redis 启动冒烟：验证测试基础设施本身可用。
 *
 * <p>验证什么：扩展自启停的真实 redis-server 能响应 PING；
 * INFO server 可解析；TestKeyCleanup 的 SCAN/UNLINK 定向清理契约成立。
 * 这是所有 Redis 测试的地基——地基冒烟不过，其余测试无从谈起。
 *
 * <p>纯 JUnit 场景：@ExtendWith 一行接入，不起 Spring 容器，秒级完成。
 * 强制内嵌（Pinned）：被测对象就是内嵌设施的起停与清理契约，
 * external 模式下也不能路由到云——否则冒烟对象就不是内嵌了。
 *
 * <p>【复杂】复杂点：这是「元测试」——被测对象是测试设施本身（内嵌
 * 起停就绪 + 定向清场契约），而非业务代码。复杂在：①Pinned 路由语义
 * （断言绑定内嵌固有特性，必须覆写路由钩子恒内嵌，否则 external 下
 * 冒烟对象被换成云实例，语义错误）；②清理精确计数断言依赖 runId
 * 隔离成立。读者需注意：cleanup()==2 是精确契约——本类只写两个键，
 * 若隔离失效（别的键混进前缀）计数必红，这正是设计意图：隔离破坏
 * 必须响亮失败而非静默多删。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：全部 Redis 测试的地基——扩展自启停的真实
 *       redis-server 能响应 PING、INFO server 可解析；TestKeyCleanup
 *       「只清自己 runId、清得干净」两条纪律成立。</li>
 *   <li><b>②怎么测</b>：纯 JUnit + @ExtendWith(PinnedEmbeddedRedisExtension)
 *       起本类专属内嵌（随机空闲端口，类间完全隔离），不起 Spring 容器；
 *       RespClient 裸 RESP 协议直发命令（绕开一切客户端库）；坐标从系统
 *       属性取（扩展 BeforeAll 已写入，与容器内绑定同源）；清理契约用
 *       「写 2 键 → cleanup 返回恰 2 → 再 GET 为 null」三步双重验证。</li>
 *   <li><b>③为什么可以这样测</b>：裸协议验证排除客户端库握手逻辑干扰，
 *       测的就是服务端就绪本身（start() 返回不等于可服务，PING→PONG
 *       才是可服务判据）；清理计数是精确契约而非测量值——runId 前缀
 *       保证计数域内只有本类写的键，删除数==写入数是确定性等式；
 *       Pinned 恒内嵌是语义必需：冒烟对象就是内嵌设施，路由到云属于
 *       测错对象（见 PinnedEmbeddedRedisExtension 类注释三类名单）。</li>
 * </ul>
 */
@ExtendWith(PinnedEmbeddedRedisExtension.class)
class EmbeddedRedisStartupTest {

    /** 本类专属清理器：runId 隔离，@AfterAll 之外也可随用随清 */
    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    /**
     * 【文章 27-16】就绪冒烟：裸协议 PING 必须回 PONG，INFO 必须含版本行。
     * 坐标从系统属性取——扩展在 BeforeAll 已写入，与容器内绑定同源。
     */
    @Test
    void embeddedServerAnswersPing() throws IOException {
        String host = System.getProperty("spring.data.redis.host");
        int port = Integer.parseInt(System.getProperty("spring.data.redis.port"));
        try (RespClient client = new RespClient(host, port, null, 0)) {
            assertThat(client.ping()).isEqualTo("PONG");
            assertThat(client.infoServer()).contains("redis_version:");
        }
    }

    /**
     * 【文章 27-16】清理契约冒烟：写两个 runId 前缀键 → cleanup 恰好删 2 个
     * → 再 GET 为 null。证明"只清自己、清得干净"两条纪律都成立。
     */
    @Test
    void cleanupRemovesOnlyOwnRunIdKeys() throws IOException {
        String host = System.getProperty("spring.data.redis.host");
        int port = Integer.parseInt(System.getProperty("spring.data.redis.port"));
        String k1 = CLEANUP.keyPrefix() + "k1";
        String k2 = CLEANUP.keyPrefix() + "k2";
        try (RespClient client = new RespClient(host, port, null, 0)) {
            client.command("SET", k1, "v1");
            client.command("SET", k2, "v2");
        }
        assertThat(CLEANUP.cleanup()).isEqualTo(2);
        try (RespClient client = new RespClient(host, port, null, 0)) {
            assertThat(client.command("GET", k1)).isNull();
            assertThat(client.command("GET", k2)).isNull();
        }
    }
}