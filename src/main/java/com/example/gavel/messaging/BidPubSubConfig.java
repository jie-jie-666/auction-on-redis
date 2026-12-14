package com.example.gavel.messaging;

import com.example.gavel.common.RedisKeyConstants;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

/**
 * 【文章 27-8】Pub/Sub 订阅装配：RedisMessageListenerContainer 注册。
 *
 * <p>业务作用：把 BidBroadcastListener 挂到 PUBSUB_BID 通道上——
 * 容器负责订阅连接的建立/断线重连/消息分发线程池，监听器只管
 * 业务回调。没有容器，MessageListener 只是一个普通对象，
 * SUBSCRIBE 命令根本不会发出（静默失效，不报错）。
 *
 * <p>语法机制：RedisMessageListenerContainer 实现 InitializingBean/
 * DisposableBean——作为 @Bean 注册后 Spring 生命周期自动 start/stop；
 * setConnectionFactory 给订阅专用连接（订阅连接进入 subscribe 模式
 * 后只能发订阅类命令，绝不能与命令连接混用——容器内部自动隔离）；
 * addMessageListener(listener, ChannelTopic) 声明"精确通道"订阅
 * （对照 PatternTopic 的 PSUBSCRIBE 模式匹配）。
 *
 * <p>为什么配置类放 messaging 包而非共享 config 包：订阅是 M3
 * 消息模块的私有装配，包边界纪律——共享 config 骨架冻结，
 * 各模块自己的装配类放自己的包，组件扫描同样能发现。
 */
@Configuration
public class BidPubSubConfig {

    /**
     * 【文章 27-8】监听容器 Bean：连接工厂 + 监听器 + 通道三要素。
     * 通道名委托冻结常量 PUBSUB_BID（完整名，无尾冒号）——
     * 与 M2 发布端 convertAndSend 的通道严格一致，拼写漂移即静默丢消息。
     * 容器默认 SimpleAsyncTaskExecutor 分发回调，生产可换有界池
     * （本平台广播量级下默认足够，注释留升级接缝）。
     */
    @Bean
    public RedisMessageListenerContainer bidListenerContainer(RedisConnectionFactory connectionFactory,
                                                              BidBroadcastListener listener) {
        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(connectionFactory);
        container.addMessageListener(listener, new ChannelTopic(RedisKeyConstants.PUBSUB_BID));
        return container;
    }
}