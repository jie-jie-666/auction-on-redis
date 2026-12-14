package com.example.gavel.messaging;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 【文章 27-8】出价实时广播监听器（Pub/Sub）：PUBSUB_BID 的订阅消费端。
 *
 * <p>四问框架：
 * <ol>
 *   <li><b>解决什么问题</b>：竞价页"当前最高价"实时跳动——M2 每次
 *       有效出价向 PUBSUB_BID 通道发布 {lotId,userId,amount,at}，
 *       本监听器订阅后记日志 + 维护内存投影（每拍品最新出价快照），
 *       供展示层兜底读取（WebSocket 推送由前端网关另行编排）。</li>
 *   <li><b>不用会怎样</b>：前端轮询排行榜接口——万人竞价页每秒一轮
 *       ZREVRANGE，读放大压垮 Redis；Pub/Sub 服务端一次 PUBLISH
 *       扇出给全部订阅连接，推模式零轮询。</li>
 *   <li><b>替代方案（只列同等或更优）</b>：Stream 消费组在持久可靠性
 *       上更优（PEL + XACK，掉线消息不丢）——但出价推送恰恰<b>不需要</b>
 *       持久：丢一帧下一帧立即覆盖，补发旧价格反而显示错误。
 *       Pub/Sub 的 at-most-once（fire-and-forget，离线订阅者收不到、
 *       不补发）与"实时价格帧"语义精确匹配；成交事件则必须 Stream
 *       （DealStreamService），两种消息语义各得其所是选型核心。
 *       Sharded Pub/Sub（≥7.0，SSUBSCRIBE/SPUBLISH）在集群模式下
 *       更优——分片通道按 slot 路由，避免 PUBLISH 全节点广播风暴；
 *       守卫演示见 demo.structure.ShardedPubSubDemo。</li>
 *   <li><b>利用 Redis 什么性质 / 适用边界</b>：PUBLISH 是 O(N+M)
 *       扇出（N 订阅者 + M 模式订阅），服务端单线程内一次完成，
 *       消息不落盘不进键空间——纯内存转发，延迟微秒级。
 *       边界：订阅连接断开期间消息永久丢失；订阅者消费慢会被
 *       输出缓冲区限制踢掉（client-output-buffer-limit pubsub）。
 *       故投影只是展示兜底，事实源永远是 M2 的 BID_RANK/流水。</li>
 * </ol>
 *
 * <p>载荷契约（冻结）：{"lotId":1,"userId":2,"amount":9000.00,"at":"..."}
 * ——lotId/userId 数值、amount 数值、at 时间文本。解析失败只告警
 * 不抛异常：广播链路上毒消息不能杀死监听容器。
 * 通道名 = RedisKeyConstants.PUBSUB_BID（冻结完整名），订阅注册
 * 见 BidPubSubConfig（RedisMessageListenerContainer 装配）。
 */
@Component
public class BidBroadcastListener implements MessageListener {

    /** 日志：出价帧轨迹（排查"价格没跳动"的第一现场） */
    private static final Logger log = LoggerFactory.getLogger(BidBroadcastListener.class);

    /** JSON 解析器：载荷是纯文本 JSON，普通 ObjectMapper 即可 */
    private final ObjectMapper objectMapper = new ObjectMapper();

    /**
     * 内存投影：lotId → 最新出价帧 JSON 原文。
     * ConcurrentHashMap 线程安全——监听容器线程写、HTTP 线程读。
     * 只存最新一帧（覆盖式）：价格帧语义是"当前状态"不是"历史流水"，
     * 历史归 BID_HISTORY（M2 写入），投影不重复承载。
     */
    private final Map<Long, String> latestFrames = new ConcurrentHashMap<>();

    /**
     * 【文章 27-8】订阅回调（MessageListener 契约方法）。
     * 语法：message.getBody() 是 PUBLISH 载荷字节，/channel 是通道名
     * （pattern 订阅时非空，本监听器是精确通道订阅恒 null）。
     * 解析 → 投影覆盖 → 日志。任何异常捕获告警：监听容器线程
     * 抛出异常会中断后续消息分发，毒消息必须隔离在回调内。
     */
    @Override
    public void onMessage(Message message, byte[] pattern) {
        String payload = new String(message.getBody(), StandardCharsets.UTF_8);
        try {
            JsonNode node = objectMapper.readTree(payload);
            long lotId = node.path("lotId").asLong(-1);
            if (lotId < 0) {
                log.warn("出价广播缺少有效 lotId，跳过：{}", payload);
                return;
            }
            latestFrames.put(lotId, payload);
            log.info("出价广播投影 lot={} user={} amount={} at={}",
                    lotId, node.path("userId").asLong(),
                    node.path("amount").asText(), node.path("at").asText());
        } catch (Exception e) {
            log.warn("出价广播载荷解析失败，跳过（毒消息隔离）：{}", payload, e);
        }
    }

    /**
     * 【文章 27-8】读最新出价帧投影（展示兜底）。
     * Optional 空分支：从未收到该拍品广播（刚订阅/无人出价）——
     * 展示层回退读 RankService（BID_RANK 事实源），不报错。
     */
    public Optional<String> latestFrame(long lotId) {
        return Optional.ofNullable(latestFrames.get(lotId));
    }
}