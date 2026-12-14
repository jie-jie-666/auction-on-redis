package com.example.gavel.messaging;

import com.example.gavel.common.RedisKeyConstants;
import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.TestKeyCleanup;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.connection.DefaultMessage;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * 【文章 27-8】【复杂】BidBroadcastListener 镜像测试：Pub/Sub 出价广播全链路。
 *
 * <p>验证什么：
 * <ol>
 *   <li>★真实链路：convertAndSend(PUBSUB_BID, json) → 服务端 PUBLISH
 *       扇出 → 容器订阅连接收到 → onMessage 回调 → latestFrame 投影
 *       可查——发布端（M2 契约）与订阅端（BidPubSubConfig 装配）
 *       在真 Redis 上端到端接通；</li>
 *   <li>覆盖式投影：同拍品第二帧覆盖第一帧——价格帧语义是
 *       "当前状态"不是"历史流水"，旧帧不保留；</li>
 *   <li>毒消息隔离：缺 lotId / lotId 为负 / 非法 JSON 都不抛异常、
 *       不污染投影——回调抛异常会中断监听容器后续分发，必须隔离。</li>
 * </ol>
 *
 * <p>装配手法：监听器注入容器真实 Bean（生产 BidPubSubConfig 已把它
 * 挂到 PUBSUB_BID 通道）——不手动 new，否则验证不到真实订阅链路。
 *
 * <p>★异步竞态的处理手法：
 * ①订阅建立竞态：容器 start 后 SUBSCRIBE 在独立线程异步发出，
 *   测试立刻 PUBLISH 可能赶在订阅生效前（Pub/Sub 不补发，消息真丢）
 *   ——用"重发+轮询"循环兜底：每 100ms 重发一次直到投影出现，
 *   5s 预算内必达（订阅早已建立，重发只是幂等覆盖同一帧）。
 * ②帧间顺序：同一发布连接的 PUBLISH 按序送达、容器单订阅连接
 *   按序分发——第一帧投影出现后再发第二帧，旧帧不可能后来覆盖；
 *   断言前轮询等内容变为第二帧（消除主线程断言抢跑的竞态）。
 *
 * <p>隔离纪律：PUBSUB_BID 是冻结通道名（全容器共享，不能改），
 * 靠每测试专属 lotId（990001 起）隔离投影互扰；通道不是键，
 * 不进键空间无需清场——@AfterAll 仍走标准清场器（空扫无害，
 * 模板纪律统一）。直接 onMessage 用 DefaultMessage 构造确定性
 * 毒消息（不经过网络，分支覆盖不受时序影响）。
 *
 * <p>【复杂】复杂点：①订阅建立竞态——容器 start 后 SUBSCRIBE
 * 在独立线程异步发出，立刻 PUBLISH 可能赶在订阅生效前
 * （Pub/Sub at-most-once 不补发，消息真丢且不报错）——单次
 * 发布断言必然偶发红；「重发+轮询」循环兜底（每 100ms 重发
 * 直到投影出现，5s 预算），重发同一帧幂等（覆盖式投影）；
 * ②帧间顺序对齐点——publishUntilProjected 返回即第一帧确已
 * 投影，此后才发第二帧（同发布连接 PUBLISH 保序送达+容器
 * 单订阅连接保序分发），轮询到内容变为第二帧再断言（消除
 * 主线程断言抢跑）；③DefaultMessage 参数顺序陷阱——
 * (channel, body) 通道在前载荷在后与直觉相反，传反了
 * getBody() 拿到通道名，毒消息全走「解析失败」分支、目标
 * 分支静默漏覆盖；④毒消息隔离——回调抛异常会中断监听
 * 容器后续分发，一条毒消息杀死整条广播链路。读者需注意：
 * PUBSUB_BID 是冻结通道名全容器共享，隔离靠每测试专属
 * lotId（990001 起）；通道不是键不进键空间，@AfterAll 空扫
 * 只是模板纪律统一。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：Pub/Sub 出价广播全链路——convertAndSend
 *       →服务端 PUBLISH 扇出→容器订阅连接→onMessage 回调→
 *       latestFrame 投影可查（M2 发布契约与 BidPubSubConfig 装配
 *       端到端接通）；覆盖式投影（价格帧是当前状态非历史流水，
 *       旧帧不保留）；毒消息隔离（缺 lotId/负 lotId/非法 JSON
 *       不抛不污染投影）。</li>
 *   <li><b>②怎么测</b>：真实 Redis+容器真实监听器 Bean（不手动
 *       new，否则验证不到真实订阅链路）；重发+轮询 5s 预算兜
 *       订阅竞态；第一帧投影对齐点后再发第二帧+轮询内容变更；
 *       直接 onMessage(DefaultMessage) 确定性覆盖三种毒分支；
 *       专属 lotId 隔离共享 Bean 投影；@AfterAll 标准清场器空扫。</li>
 *   <li><b>③为什么可以这样测</b>：Pub/Sub at-most-once 不补发——
 *       重发轮询是启动竞态的合法兜底非掩盖丢帧（订阅毫秒级
 *       建立，5s 预算充分）；同连接保序送达是 Redis 确定性语义，
 *       对齐点编排让覆盖断言调度无关；毒分支绕过网络直接回调，
 *       覆盖不受时序影响；投影最新帧语义用冻结载荷精确断言。</li>
 * </ul>
 */
class BidBroadcastListenerTest extends AbstractEmbeddedRedisTest {

    /** 本类专属清场器（通道非键，清场空扫；模板纪律统一保留） */
    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    /** 字符串模板：发布端 convertAndSend（与 M2 发布姿势一致） */
    private final StringRedisTemplate redis;

    /** 被测监听器：容器真实 Bean（BidPubSubConfig 已挂 PUBSUB_BID） */
    private final BidBroadcastListener listener;

    /** 【文章 27-8】构造器注入（测试构造器必须显式 @Autowired） */
    @Autowired
    BidBroadcastListenerTest(StringRedisTemplate redis, BidBroadcastListener listener) {
        this.redis = redis;
        this.listener = listener;
    }

    /** 出价帧载荷（冻结契约：lotId/userId 数值、amount 数值、at 文本） */
    private static String frame(long lotId, String amount) {
        return "{\"lotId\":" + lotId + ",\"userId\":2,\"amount\":" + amount
                + ",\"at\":\"2027-06-01T10:00:00\"}";
    }

    /**
     * 重发+轮询直到投影出现：兜住"订阅尚未生效"的启动竞态。
     * PUBLISH 是 at-most-once——订阅生效前发的帧永久丢失且不报错，
     * 单次发布断言必然偶发红。重发同一帧幂等（覆盖式投影），
     * 5s 预算足够容器完成 SUBSCRIBE（实测毫秒级）。
     */
    private void publishUntilProjected(long lotId, String payload) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        boolean projected = false;
        while (System.nanoTime() < deadline) {
            redis.convertAndSend(RedisKeyConstants.PUBSUB_BID, payload);
            long waitUntil = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(100);
            while (System.nanoTime() < waitUntil) {
                if (listener.latestFrame(lotId).isPresent()) {
                    projected = true;
                    break;
                }
                Thread.sleep(10);
            }
            if (projected) {
                break;
            }
        }
        assertThat(projected)
                .as("PUBLISH → 容器订阅 → onMessage 投影链路 5s 内未接通")
                .isTrue();
    }

    /**
     * 【文章 27-8】真实 Pub/Sub 链路：发布 → 订阅回调 → 投影可查。
     * 业务：M2 有效出价广播一帧，展示层兜底读 latestFrame 拿到原文。
     * 语法点：convertAndSend 用模板的通道/值序列化器（String 模板
     * 即 UTF-8 原文），与监听器 new String(body, UTF_8) 严格对称；
     * PUBLISH 返回接收者数（本测试不依赖该值——订阅竞态下可能为 0，
     * 这正是 at-most-once 语义，重发轮询兜底）。
     */
    @Test
    void publishReachesListenerProjectionThroughRealPubSub() throws InterruptedException {
        long lotId = 990001L; // 本测试专属：共享 Bean 投影按 lotId 隔离
        String payload = frame(lotId, "9000.00");
        publishUntilProjected(lotId, payload);
        assertThat(listener.latestFrame(lotId)).contains(payload);
    }

    /**
     * 【文章 27-8】覆盖式投影：第二帧覆盖第一帧，只存最新。
     * 业务：竞价页只显示最新价——若投影保留旧帧，展示层可能读到
     * 过期价格（比丢帧更糟：丢帧回退事实源，错帧直接显示错价）。
     * 手法：publishUntilProjected 返回即"第一帧确已投影"（对齐点），
     * 此后才发第二帧——同连接 PUBLISH 保序，旧帧不可能后来覆盖；
     * 轮询到投影内容变为第二帧原文为止再断言。
     */
    @Test
    void latestFrameIsOverwrittenByNewerBid() throws InterruptedException {
        long lotId = 990002L;
        String first = frame(lotId, "9000.00");
        String second = frame(lotId, "9500.00");
        publishUntilProjected(lotId, first);

        redis.convertAndSend(RedisKeyConstants.PUBSUB_BID, second);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline
                && !second.equals(listener.latestFrame(lotId).orElse(null))) {
            Thread.sleep(20);
        }
        assertThat(listener.latestFrame(lotId)).contains(second);
    }

    /**
     * 【文章 27-8】毒消息隔离：坏载荷不抛异常、不污染投影。
     * 业务：广播链路混入脏数据（上游 bug/手工 PUBLISH 误投）——
     * 回调抛异常会中断容器后续分发，一条毒消息杀死整条广播链路。
     * 手法：直接 onMessage(DefaultMessage) 确定性覆盖三分支：
     * 缺 lotId（path 默认 -1 拦截）、lotId 为负（<0 拦截）、
     * 非法 JSON（readTree 抛异常被 catch 告警）。
     * 语法点：★DefaultMessage 构造参数顺序是 (channel, body)——
     * 通道在前载荷在后（与直觉相反，传反了 getBody() 拿到通道名，
     * 毒消息全走"解析失败"分支、目标分支静默漏覆盖）；
     * pattern 参数传 null（精确通道订阅恒 null，与生产回调一致）。
     */
    @Test
    void poisonPayloadsAreIsolatedWithoutThrowing() {
        assertThatCode(() -> listener.onMessage(new DefaultMessage(
                RedisKeyConstants.PUBSUB_BID.getBytes(StandardCharsets.UTF_8),
                "{\"userId\":2,\"amount\":9000.00}".getBytes(StandardCharsets.UTF_8)), null))
                .doesNotThrowAnyException();
        assertThatCode(() -> listener.onMessage(new DefaultMessage(
                RedisKeyConstants.PUBSUB_BID.getBytes(StandardCharsets.UTF_8),
                "{\"lotId\":-5,\"userId\":2}".getBytes(StandardCharsets.UTF_8)), null))
                .doesNotThrowAnyException();
        assertThatCode(() -> listener.onMessage(new DefaultMessage(
                RedisKeyConstants.PUBSUB_BID.getBytes(StandardCharsets.UTF_8),
                "这不是JSON".getBytes(StandardCharsets.UTF_8)), null))
                .doesNotThrowAnyException();

        // 毒消息都没进投影（Optional 空是正常分支：从未收到有效帧）
        assertThat(listener.latestFrame(-5L)).isEmpty();
        assertThat(listener.latestFrame(990003L)).isEmpty();
    }

    /**
     * 【文章 27-16】类级清场：Pub/Sub 通道不是键（消息不落键空间），
     * 本类实际零键写入——标准 SCAN 空扫无害，保留模板纪律统一。
     */
    @AfterAll
    static void cleanupKeys() {
        CLEANUP.cleanup();
    }
}