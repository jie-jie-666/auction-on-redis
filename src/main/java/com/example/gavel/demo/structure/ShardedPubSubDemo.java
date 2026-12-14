package com.example.gavel.demo.structure;

import io.lettuce.core.codec.ByteArrayCodec;
import io.lettuce.core.output.CommandOutput;
import io.lettuce.core.output.IntegerOutput;
import org.redisson.api.RShardedTopic;
import org.redisson.api.RedissonClient;
import org.redisson.api.listener.MessageListener;
import org.redisson.client.codec.StringCodec;
import org.springframework.data.redis.connection.DecoratedRedisConnection;
import org.springframework.data.redis.connection.lettuce.LettuceConnection;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.nio.charset.StandardCharsets;

/**
 * 【文章 27-8】Sharded Pub/Sub 守卫演示（≥7.0）：SPUBLISH/SSUBSCRIBE。
 *
 * <p>四问框架：
 * <ol>
 *   <li><b>解决什么问题</b>：集群模式下普通 PUBLISH 的广播风暴——
 *       Redis Cluster 会把 PUBLISH 消息转发到★所有节点（每个节点
 *       再推给各自订阅者），N 节点集群一条消息 N 倍内网流量。
 *       7.0 的 Sharded Pub/Sub 把通道按 CRC16 槽位归属到唯一分片，
 *       SPUBLISH 只在该分片内传播——流量与节点数解耦。</li>
 *   <li><b>不用会怎样</b>：大集群高频广播（出价推送）内网带宽被
 *       广播复制吃光；或干脆放弃 Pub/Sub 全走 Stream——实时
 *       推送延迟上升（消费轮询/阻塞读 vs 推送直达）。</li>
 *   <li><b>替代方案（只列同等或更优）</b>：可靠性诉求下 Stream
 *       消费组更优（at-least-once + PEL 重试，见 DealStreamService
 *       对照）；专业消息推送（WebSocket 网关 + MQ）在海量在线
 *       连接上更优。Sharded Pub/Sub 定位：集群内低延迟广播且
 *       容忍 at-most-once（掉线瞬间的消息不补发）。</li>
 *   <li><b>利用 Redis 什么性质 / 适用边界</b>：Pub/Sub 本质是
 *       "发后即忘"——服务端不为订阅者持久化任何消息（对照
 *       Stream 的 rax+listpack 持久体），在线订阅者收到、离线
 *       即丢。Sharded 版利用集群槽位路由：SSUBSCRIBE 的通道名
 *       参与槽位计算，客户端必须连到通道归属分片才能订阅
 *       （Redisson RShardedTopic 自动处理分片路由）。单机/内嵌
 *       5.0 无此命令（unknown command）——@RequiresRedisVersion("7.0")
 *       守卫，T3 云端补测。</li>
 * </ol>
 *
 * <p>两条实证路线：①Redisson RShardedTopic 对象 API（订阅+发布
 * 一体，分片路由自动）；②原生 SPUBLISH（模板 execute，展示命令
 * 本体与"接收者计数"回复）。裸 RESP2 的 SSUBSCRIBE 推送报文形态
 * 由镜像测试用 RespClient 直接实证（订阅后任何命令的回复流里
 * 会先插入 smessage 推送数组——协议层演示点）。
 *
 * <p>原生通道一律三参 execute 显式 CommandOutput（陷阱与手法见
 * Redis60Demo 类头第四问 / nativeExecute）。
 */
public class ShardedPubSubDemo {

    /** Redisson 客户端：RShardedTopic 对象 API 路线 */
    private final RedissonClient redisson;

    /** 字符串模板：原生 SPUBLISH 路线 */
    private final StringRedisTemplate redis;

    /** 【文章 27-8】构造器注入：双客户端（对象 API 与原生通道对照） */
    public ShardedPubSubDemo(RedissonClient redisson, StringRedisTemplate redis) {
        this.redisson = redisson;
        this.redis = redis;
    }

    /**
     * 【文章 27-8】原生 SPUBLISH：分片通道发布。
     * 语法：SPUBLISH channel message → 整数=收到消息的订阅者数
     * （与普通 PUBLISH 回复同语义；0=无人订阅，消息即丢——
     * at-most-once 的直观实证）。通道名按槽位归属分片，
     * 单机模式下与普通 PUBLISH 行为一致（无集群转发开销）。
     */
    public long spublish(String channel, String message) {
        // SPUBLISH 回复整数（接收者计数）→ IntegerOutput（get() 即 Long）；
        // 两参 execute 落默认 ByteArrayOutput，整数回复抛异常（见 Redis60Demo 类头）
        Object reply = nativeExecute("SPUBLISH", new IntegerOutput<>(ByteArrayCodec.INSTANCE),
                channel.getBytes(StandardCharsets.UTF_8),
                message.getBytes(StandardCharsets.UTF_8));
        return reply instanceof Long n ? n : 0;
    }

    /**
     * 【文章 27-8】RShardedTopic 订阅：getShardedTopic(channel,
     * StringCodec.INSTANCE).addListener(String.class, listener)——
     * 底层 SSUBSCRIBE，Redisson 自动处理集群分片路由与断线重订阅。
     * 返回监听器 id（移除订阅用）。
     * ★codec 陷阱（云 8.2.13 首跑载荷 JSON→null 的根因，字节码
     * 实证）：addListener 的 String.class 只做监听器分发过滤，
     * 解码器取自 topic 自身的 codec——不显式传则用 Config 默认
     * Kryo5Codec（二进制序列化，String 也被包成二进制帧）。
     * 原生 SPUBLISH 发的是 UTF-8 裸文本，Kryo5 解码失败→监听器
     * 永不触发（重试/放宽等待都无效，确定性缺陷非延迟 flaky）。
     * 跨客户端裸文本互通必须三处都显式 StringCodec.INSTANCE。
     */
    public int subscribe(String channel, MessageListener<String> listener) {
        RShardedTopic topic = redisson.getShardedTopic(channel, StringCodec.INSTANCE);
        return topic.addListener(String.class, listener);
    }

    /**
     * 【文章 27-8】RShardedTopic 发布：topic.publish(message) →
     * 接收者计数（Long）。与原生 SPUBLISH 同一命令的对象 API 形态。
     * 同样显式 StringCodec：载荷按 UTF-8 裸文本上线，与原生
     * SPUBLISH/他客户端订阅者互通（默认 Kryo5Codec 会包二进制帧）。
     */
    public long publish(String channel, String message) {
        RShardedTopic topic = redisson.getShardedTopic(channel, StringCodec.INSTANCE);
        return topic.publish(message);
    }

    /**
     * 【文章 27-8】移除订阅：removeListener(id)——底层 SUNSUBSCRIBE。
     * 测试清场必调：共享实例上残留订阅会让后续 spublish 的
     * 接收者计数漂移（断言不确定的根源）。
     */
    public void unsubscribe(String channel, int listenerId) {
        // codec 与 subscribe/publish 一致：Redisson 按 topic 名+codec
        // 缓存对象，不同 codec 会拿到不同实例导致移除不到监听器
        RShardedTopic topic = redisson.getShardedTopic(channel, StringCodec.INSTANCE);
        topic.removeListener(listenerId);
    }

    /**
     * 【文章 27-8】原生通道统一入口：取原生 LettuceConnection 三参 execute。
     * 显式 CommandOutput 绕过 TypeHints（陷阱详见 Redis60Demo 类头第四问）；
     * getDelegate() 剥掉 StringRedisTemplate 的装饰器/代理壳。
     */
    private Object nativeExecute(String command, CommandOutput<byte[], byte[], ?> output, byte[]... args) {
        return redis.execute((RedisCallback<Object>) connection ->
                ((LettuceConnection) ((DecoratedRedisConnection) connection).getDelegate())
                        .execute(command, output, args));
    }
}