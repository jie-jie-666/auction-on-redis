package com.example.gavel.demo.structure;

import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.RequiresRedisVersion;
import com.example.gavel.support.TestKeyCleanup;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【文章 27-8】【复杂】ShardedPubSubDemo 镜像测试：Sharded Pub/Sub 守卫实证。
 *
 * <p>验证什么（全部 ≥7.0 守卫，内嵌 5.0.14 自动 skip，T3 云端补测）：
 * <ol>
 *   <li>无人订阅时 SPUBLISH 返回 0——at-most-once 语义的直观实证：
 *       服务端不为离线订阅者持久化任何消息，发后即忘；</li>
 *   <li>★双路线互通：Redisson RShardedTopic 订阅（底层 SSUBSCRIBE）
 *       能收到原生 SPUBLISH 的载荷，且接收者计数 ≥1；反向再走
 *       Redisson publish（对象 API 形态的同一命令）同样触达——
 *       两条路线是同一协议命令的不同封装，不是两套系统。</li>
 * </ol>
 *
 * <p>★订阅异步竞态手法：addListener 返回时 SSUBSCRIBE 可能尚未在
 * 服务端注册完成（Redisson 异步发送），立刻 SPUBLISH 会数到 0。
 * 故用"重发 + 短轮询"兜底：循环内发一条、等 500ms 收一条，
 * 收到即止（上限 5s）——Pub/Sub 无补发，早发的几条丢了就丢了，
 * 这正是 at-most-once 的边界，测试只断言"订阅生效后必达"。
 *
 * <p>业务对照：出价推送（PUBSUB_BID）容忍丢帧（下一帧覆盖），
 * 用 Pub/Sub 合理；成交事件必须 Stream（DealStreamService 对照）。
 *
 * <p>清场纪律：Pub/Sub 通道不是键（SCAN 扫不到也无需扫），
 * 残留订阅靠 finally unsubscribe 移除（否则共享实例上后续
 * spublish 计数漂移）；@AfterAll 标准 cleanup 保留纪律兜底。
 * 守卫标方法级（类级守卫会在容器启动前误探默认坐标）。
 *
 * <p>【复杂】复杂点：①订阅异步竞态——addListener 返回时
 * SSUBSCRIBE 可能尚未在服务端注册完成（Redisson 异步发送），
 * 立刻 SPUBLISH 会数到 0；重发 + 短轮询兜底（每轮发一条、
 * poll 500ms，收到即止，上限 10 轮≈5s）；②at-most-once 边界——
 * Pub/Sub 无补发，早发的几条丢了就丢了，测试只断言"订阅
 * 生效后必达"（收到载荷的那轮接收者计数 ≥1）；③通道不是
 * 键——SCAN 扫不到，残留订阅靠 finally unsubscribe 移除
 * （否则共享实例上后续 spublish 计数漂移）；④双路线互通——
 * Redisson RShardedTopic 对象 API 与原生 SPUBLISH 是同一协议
 * 命令的不同封装，不是两套系统。读者需注意：重发轮询非
 * 掩盖——早发丢失是 at-most-once 官方语义，"订阅生效后必达"
 * 才是可断言的不变量；出价推送容忍丢帧（下一帧覆盖）用
 * Pub/Sub 合理，成交事件必须 Stream。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：Sharded Pub/Sub 的 at-most-once 语义与
 *       双路线互通，对应出价推送（容忍丢帧）场景：无人订阅
 *       SPUBLISH 返回 0（服务端不为离线订阅者持久化）；
 *       Redisson 订阅 × 原生发布双向触达（接收者计数 ≥1）。</li>
 *   <li><b>②怎么测</b>：真实 Redis + Redisson RShardedTopic +
 *       原生字符串模板；BlockingQueue 收载荷；重发轮询兜订阅
 *       异步竞态（poll 500ms 上限 10 轮）；finally unsubscribe
 *       移除残留订阅；方法级守卫 ≥7.0（内嵌 5.0.14 自动 skip，
 *       云端补测）；通道名含 runId 防串扰（虽非键命名纪律
 *       一致）；@AfterAll 标准 cleanup 纪律兜底；超时预算基类
 *       继承。</li>
 *   <li><b>③为什么可以这样测</b>：Pub/Sub 无补发是官方语义——
 *       早发丢失是 at-most-once 边界非测试缺陷，重发轮询只
 *       断言"订阅生效后必达"（诚实口径）；接收者计数 ≥1 与
 *       载荷到达双证订阅生效；通道非键决定清场纪律（finally
 *       unsubscribe 而非 SCAN，残留订阅致计数漂移是真实
 *       风险）；双路线互通证明协议生态基础（任何语言裸
 *       SPUBLISH 都能触达对象 API 订阅）。</li>
 * </ul>
 */
class ShardedPubSubDemoTest extends AbstractEmbeddedRedisTest {

    /** 本类专属清场器 */
    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    /** 被测演示：手动实例化（纯 POJO，双客户端注入） */
    private final ShardedPubSubDemo demo;

    /** 【文章 27-8】构造器注入（测试构造器必须显式 @Autowired） */
    @Autowired
    ShardedPubSubDemoTest(RedissonClient redisson, StringRedisTemplate redis) {
        this.demo = new ShardedPubSubDemo(redisson, redis);
    }

    /**
     * 【文章 27-8】无人订阅：SPUBLISH 返回 0，消息即丢。
     * 业务：竞价大厅没人在线时出价广播不产生任何投递成本——
     * 服务端只数"当前通道在线订阅者"，数到 0 直接丢弃载荷。
     * 语法点：SPUBLISH channel message → 整数接收者计数；
     * 通道名含本类 runId 前缀（虽非键，命名纪律一致防串扰）。
     * 对照普通 PUBLISH：单机模式下行为一致，差异只在集群路由。
     */
    @Test
    @RequiresRedisVersion("7.0")
    void spublishWithoutSubscribersReturnsZero() {
        String channel = CLEANUP.keyPrefix() + "sharded:empty";
        assertThat(demo.spublish(channel, "{\"lotId\":1,\"amount\":100}")).isZero();
    }

    /**
     * 【文章 27-8】★双路线互通全链路：Redisson 订阅 × 原生发布。
     * 业务：订阅端用对象 API（自动分片路由/断线重订阅），
     * 发布端可以是任何语言的裸 SPUBLISH——协议互通是生态基础。
     * 手法：①addListener(String.class) 挂监听，载荷进 BlockingQueue；
     * ②重发轮询兜订阅异步竞态（见类头）：每轮原生 spublish 一条，
     * poll 500ms，收到即断言该轮接收者计数 ≥1（订阅已生效）；
     * ③反向验证：demo.publish（RShardedTopic.publish，同一命令的
     * 对象 API 形态）再发一条，计数 ≥1 且队列收到——两路线闭环。
     * finally 必 unsubscribe：残留订阅会让后续测试计数漂移。
     */
    @Test
    @RequiresRedisVersion("7.0")
    void nativeSpublishReachesRedissonSubscriberAndViceVersa() throws InterruptedException {
        String channel = CLEANUP.keyPrefix() + "sharded:live";
        LinkedBlockingQueue<String> received = new LinkedBlockingQueue<>();
        int listenerId = demo.subscribe(channel, (channelName, message) -> received.add(message));
        try {
            String payload = "{\"lotId\":7,\"userId\":2,\"amount\":9000.00,\"at\":1}";
            String got = null;
            long receivers = 0;
            // 重发轮询：订阅注册是异步的，早发的消息可能丢（at-most-once）
            for (int attempt = 0; attempt < 10 && got == null; attempt++) {
                receivers = demo.spublish(channel, payload);
                got = received.poll(500, TimeUnit.MILLISECONDS);
            }
            assertThat(got).as("订阅生效后原生 SPUBLISH 载荷必达").isEqualTo(payload);
            assertThat(receivers).as("收到载荷的那轮发布，接收者计数至少为 1").isGreaterThanOrEqualTo(1L);

            // 反向：对象 API 发布（底层同一 SPUBLISH 命令）同样触达
            String payload2 = "{\"lotId\":7,\"userId\":3,\"amount\":9500.00,\"at\":2}";
            assertThat(demo.publish(channel, payload2)).isGreaterThanOrEqualTo(1L);
            assertThat(received.poll(2, TimeUnit.SECONDS)).isEqualTo(payload2);
        } finally {
            demo.unsubscribe(channel, listenerId);
        }
    }

    /**
     * 【文章 27-16】类级清场：通道非键无残留，标准 SCAN+UNLINK 保留纪律。
     * 订阅已在各测试 finally 移除；此处兜底扫一遍本类 runId 前缀键
     * （正常为 0 个——Pub/Sub 不落键，这正是与 Stream 的本质差异）。
     */
    @AfterAll
    static void cleanupKeys() {
        CLEANUP.cleanup();
    }
}