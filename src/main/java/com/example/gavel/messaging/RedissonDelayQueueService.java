package com.example.gavel.messaging;

import com.example.gavel.common.RedisKeyConstants;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.redisson.api.RBlockingQueue;
import org.redisson.api.RDelayedQueue;
import org.redisson.api.RedissonClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.concurrent.TimeUnit;

/**
 * 【文章 27-8】延时队列·Redisson 路线（RDelayedQueue）：对象 API 的到点投递。
 *
 * <p>四问框架：
 * <ol>
 *   <li><b>解决什么问题</b>：与 DelayQueueService（ZSet 路线）同一诉求
 *       ——"未来某时刻执行某动作"，本路线用 Redisson 分布式对象 API
 *       实现：offer(任务, 延迟) 投递，阻塞 take() 到点即得，
 *       无需自写轮询/抢占代码。</li>
 *   <li><b>不用会怎样</b>：手写 ZSet 路线要自己实现轮询、ZREM 抢占、
 *       批量截断、锁优化（DelayQueueService 那一整套）；RDelayedQueue
 *       把这些封装成对象语义，开发成本低。但封装有代价（见下）。</li>
 *   <li><b>替代方案（只列同等或更优）</b>：RocketMQ/Kafka 延时消息在
 *       持久可靠性上更优（引擎级不丢 + 死信 + 重试）。Redis 内部
 *       两条路线对照——★RDelayedQueue 的到点转移是<b>客户端任务</b>：
 *       Redisson 在客户端跑 QueueTransferTask，把到期元素从内部
 *       timeout ZSet（redisson_delay_queue_timeout:{name}）搬进目标
 *       List。若所有客户端实例都宕机，到期任务滞留在 timeout ZSet
 *       无人搬运——到点不触发（单点风险在"搬运者"）；ZSet 路线数据
 *       与判定全在服务端，任何存活实例轮询即消费，无客户端单点。
 *       结论：轻量内部任务可用本路线（API 简洁），关键交易延时
 *       （支付关单）优先 ZSet 路线 + 兜底扫描，或上专业 MQ。</li>
 *   <li><b>利用 Redis 什么性质 / 适用边界</b>：RDelayedQueue 底层
 *       仍是 ZSet（score=到期时间戳）+ List（目标队列）+ 客户端
 *       定时搬运——复用 skiplist 有序性与单线程原子命令，与手写
 *       路线同源。take() 阻塞等待目标 List（BLPOP 语义），到点即醒
 *       不空转。边界：监听线程是单消费者形态，多实例各自 take
 *       天然负载均衡（BLPOP 单线程原子弹出不会重复）；但"搬运"
 *       依赖客户端存活（上文单点风险）。</li>
 * </ol>
 *
 * <p>键契约：目标队列名 = DELAY_QUEUE + "order:redisson"（与 ZSet
 * 路线的 DELAY_QUEUE+"order" 区分——两条路线是对照实现，不混用
 * 同一队列，否则重复消费）。测试注入 TEST_PREFIX 命名空间。
 * 生命周期：@PostConstruct 起监听线程（daemon），@PreDestroy 停——
 * 只停线程不 destroy 队列（destroy 会删内部键，在途任务全丢）。
 */
@Service
public class RedissonDelayQueueService {

    /** 日志：投递/到点/异常轨迹留痕 */
    private static final Logger log = LoggerFactory.getLogger(RedissonDelayQueueService.class);

    /** Redisson 客户端：分布式对象入口 */
    private final RedissonClient redisson;

    /** 任务分派器：与 ZSet 路线共用同一消费终点（业务单点收敛） */
    private final DelayTaskDispatcher dispatcher;

    /** 目标阻塞队列名：生产 = DELAY_QUEUE + "order:redisson" */
    private final String queueName;

    /** 监听线程运行标志：volatile 保证 stop 写入对监听线程立即可见 */
    private volatile boolean running;

    /** 监听线程引用：stop 时 interrupt 唤醒阻塞中的 take() */
    private Thread listenerThread;

    /** 目标队列引用：offer/size 共用，start 时初始化 */
    private RBlockingQueue<String> blockingQueue;

    /** 延时队列引用：offer 入口，start 时初始化 */
    private RDelayedQueue<String> delayedQueue;

    /** 【文章 27-8】生产构造器：队列名委托冻结常量派生 */
    @Autowired
    public RedissonDelayQueueService(RedissonClient redisson, DelayTaskDispatcher dispatcher) {
        this(redisson, dispatcher, RedisKeyConstants.DELAY_QUEUE + "order:redisson");
    }

    /** 【文章 27-8】全参构造器：测试注入 TEST_PREFIX 命名空间 */
    public RedissonDelayQueueService(RedissonClient redisson, DelayTaskDispatcher dispatcher,
                                     String queueName) {
        this.redisson = redisson;
        this.dispatcher = dispatcher;
        this.queueName = queueName;
    }

    /**
     * 【文章 27-8】启动监听（@PostConstruct：Bean 装配完成后自动调用）。
     * getBlockingQueue(name) 拿目标队列，getDelayedQueue(目标) 拿延时
     * 包装——offer 进延时队列的元素到点后被 Redisson 客户端搬运进
     * 目标队列，take() 阻塞等待目标队列。监听线程 daemon=true：
     * 不阻止 JVM 退出（测试 fork 进程能正常结束）；命名 gavel-delay-listener
     * 便于线程 dump 定位。循环内 take() → dispatch，业务异常捕获续跑
     * ——毒消息不能杀死监听线程（线程死 = 整条路线静默停摆）。
     */
    @PostConstruct
    public void start() {
        blockingQueue = redisson.getBlockingQueue(queueName);
        delayedQueue = redisson.getDelayedQueue(blockingQueue);
        running = true;
        listenerThread = new Thread(this::listenLoop, "gavel-delay-listener");
        listenerThread.setDaemon(true);
        listenerThread.start();
    }

    /**
     * 【文章 27-8】投递延时任务：offer(payload, delay, unit)。
     * 语法：RDelayedQueue.offer 把元素写入内部 timeout ZSet
     * （score=now+delay），客户端搬运任务到点移入目标 List。
     * 业务：与 ZSet 路线 schedule 语义等价，延迟时长显式给定
     * （订单关单 = 30 分钟），不用绝对时间戳——对象 API 的便利。
     */
    public void offer(String payloadJson, long delay, TimeUnit unit) {
        delayedQueue.offer(payloadJson, delay, unit);
        log.info("RDelayedQueue 投递任务，延迟 {} {}：{}", delay, unit, payloadJson);
    }

    /**
     * 【文章 27-8】目标队列积压（size）：到点已搬运、尚未被 take 的任务数。
     * 监控指标；注意不含还在 timeout ZSet 里未到点的任务
     * （那部分要读内部键，对象 API 不直接暴露——封装的代价之一）。
     */
    public int readySize() {
        return blockingQueue == null ? 0 : blockingQueue.size();
    }

    /**
     * 【文章 27-8】停止监听（@PreDestroy：容器关闭时自动调用）。
     * running=false + interrupt：take() 阻塞中被中断抛 InterruptedException，
     * 循环据此退出。★绝不 delayedQueue.destroy()——destroy 删除内部
     * timeout ZSet 与目标队列，在途任务全丢；停机只停"搬运与消费"，
     * 数据留在 Redis，重启后继续（这正是持久队列的意义）。
     */
    @PreDestroy
    public void stop() {
        running = false;
        if (listenerThread != null) {
            listenerThread.interrupt();
        }
    }

    /**
     * 【文章 27-8】监听循环：take() 阻塞到点即醒（BLPOP 语义，不空转）。
     * InterruptedException → 退出（stop 的正常路径，恢复中断标志是纪律）；
     * 业务 RuntimeException → 告警续跑（毒消息隔离）。
     */
    private void listenLoop() {
        while (running) {
            try {
                String payload = blockingQueue.take();
                dispatcher.dispatch(payload);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (RuntimeException e) {
                log.error("RDelayedQueue 消费异常，跳过当前任务继续监听", e);
            }
        }
    }
}