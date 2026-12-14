package com.example.gavel.messaging;

import com.example.gavel.common.RedisKeyConstants;
import io.lettuce.core.codec.ByteArrayCodec;
import io.lettuce.core.output.CommandOutput;
import io.lettuce.core.output.ValueOutput;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.connection.DecoratedRedisConnection;
import org.springframework.data.redis.connection.lettuce.LettuceConnection;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

/**
 * 【文章 27-3】可靠 List 队列（LMOVE/BLMOVE 双队列模式）：崩溃可恢复的任务投递。
 *
 * <p>四问框架：
 * <ol>
 *   <li><b>解决什么问题</b>：把"待处理任务"可靠地交给消费者——
 *       消费者取走任务后崩溃，任务不能丢。朴素 BRPOP 弹出即消失，
 *       崩溃瞬间任务永久丢失；可靠队列用"pending → processing → done"
 *       三段 List 把任务生命周期显式化，任何阶段崩溃都能恢复。</li>
 *   <li><b>不用会怎样</b>：BRPOP + 本地内存兜底——弹出后先写本地日志
 *       再处理，崩溃后扫日志重放。这是把可靠性责任推给每个消费者，
 *       日志格式/重放逻辑各写一套，且多实例间无法互相接管对方
 *       的在途任务。processing 队列把"在途"状态放回共享存储，
 *       任何实例都能认领恢复。</li>
 *   <li><b>替代方案（只列同等或更优）</b>：RocketMQ/Kafka 在持久可靠性
 *       上更优——磁盘顺序写 + 副本复制 + 消费位点管理，消息不丢是
 *       引擎级承诺，还有死信/重试/回溯全套设施；Redis List 队列的
 *       可靠性止步于"Redis 自身持久化（RDB/AOF）+ 本模式的状态机"，
 *       适合轻量内部任务（通知/投影刷新），核心交易消息应上专业 MQ。
 *       Redis 内部对比：Stream 消费组（见 DealStreamService）原生
 *       提供 PEL（待确认列表）+ XAUTOCLAIM，是 List 双队列模式的
 *       引擎级升级——本类保留是为了展示"用基础结构手搭可靠语义"
 *       的思路，理解它才能理解 Stream 为什么那样设计。</li>
 *   <li><b>利用 Redis 什么性质 / 适用边界</b>：LMOVE（≥6.2）把
 *       "源队列弹出 + 目标队列压入"合成一条原子命令——单线程服务端
 *       保证两步之间不会崩溃出"弹出了但没压入"的中间态，这正是
 *       RPOPLPUSH 的继任者（后者只能右弹左压，LMOVE 四向任选）。
 *       BLMOVE 是 LMOVE 的阻塞版：源空时挂起连接等待（不空转轮询），
 *       超时回 nil。List 底层 quicklist（listpack 节点双向链表），
 *       两端操作 O(1)。边界：processing 里的任务无超时自动回收——
 *       需要外部巡检（recoverAll）把滞留任务搬回 pending；
 *       任务体是字符串，超大载荷应存对象存储只传引用。</li>
 * </ol>
 *
 * <p>三段键：前缀 + "pending" / "processing" / "done"。
 * 生产前缀 = DELAY_QUEUE + "reliable:"（DELAY_QUEUE 命名空间下的
 * 可靠队列子族）；测试注入 TEST_PREFIX 命名空间定向隔离。
 * 版本守卫：LMOVE/BLMOVE 需 ≥6.2（embedded 5.0.14 自动 skip，
 * T3 云端补测）；BRPOP 是 2.0 基线命令，阻塞超时演示不受守卫限制。
 * 原生通道一律三参 execute 显式 CommandOutput（陷阱与手法见
 * Redis60Demo 类头第四问 / nativeExecute）。
 *
 * <p>★服务器配置（任务23）——appendonly/appendfsync/save（三段 List 键不可再生）：
 * LMOVE/BLMOVE/LPUSH 命令本身开箱即用无需额外配置；需要服务器侧配置的是
 * 持久化——本模式的可靠性止步于“Redis 自身持久化 + 状态机”（第三问已论证），
 * 默认 appendonly no 时重启即空库：pending/processing/done 三段全丢，
 * recoverAll 巡检也无从恢复——在途任务永久丢失。
 * <ul>
 *   <li><b>appendonly yes</b>：默认 no——开 AOF 每条写命令追加进日志，重启回放
 *       恢复，LMOVE 的原子转移也被完整记录。运行时 CONFIG SET appendonly yes
 *       亦可（触发 AOF 重写，未 CONFIG REWRITE 则重启丢失）；生产姿势 conf
 *       持久化＋重启（模板已在位）。</li>
 *   <li><b>appendfsync everysec</b>：默认 everysec——每秒刷盘宕机最多丢 1 秒；
 *       always 每写 fsync 吞吐掉数量级；no 交 OS（Linux 约 30 秒）丢失窗口
 *       不可控。conf/CONFIG SET 两态皆可。</li>
 *   <li><b>save 三档（900 1/300 10/60 10000）</b>：RDB 冷备第二保险，紧凑二进制
 *       适合定时拷走异地；7.0+ 出厂默认 3600 1/300 100/60 10000，模板显式旧三档
 *       防漂移。conf＋重启。</li>
 *   <li><b>淘汰保护</b>：三段队列键无 TTL，volatile-lru 天然免淘汰——allkeys-lru
 *       会把 processing 里的在途任务一并淘汰（崩溃恢复无从谈起），权衡见
 *       conf 的 maxmemory-policy 段。</li>
 * </ul>
 * 互引：deploy/redis-production.conf（AOF/RDB 段）与文章 27 ch18。
 */
@Service
public class ReliableListQueue {

    /** 字符串模板：List 命令族挂在 opsForList，BLMOVE 原生走 execute */
    private final StringRedisTemplate redis;

    /** 队列键前缀：生产 = DELAY_QUEUE + "reliable:"，三段键在其下拼装 */
    private final String queuePrefix;

    /** 【文章 27-3】生产构造器：前缀委托冻结常量派生，单一来源 */
    @Autowired
    public ReliableListQueue(StringRedisTemplate redis) {
        this(redis, RedisKeyConstants.DELAY_QUEUE + "reliable:");
    }

    /** 【文章 27-3】全参构造器：测试注入 TEST_PREFIX 命名空间 */
    public ReliableListQueue(StringRedisTemplate redis, String queuePrefix) {
        this.redis = redis;
        this.queuePrefix = queuePrefix;
    }

    /**
     * 【文章 27-3】生产投递（LPUSH pending payload）。
     * 左压右弹构成 FIFO：LPUSH 从左侧进，消费从右侧出，
     * 先投递的任务先被处理。O(1) quicklist 头插。
     * 返回投递后队列长度（监控积压用）。
     */
    public long enqueue(String payload) {
        Long size = redis.opsForList().leftPush(queuePrefix + "pending", payload);
        return size == null ? 0 : size;
    }

    /**
     * 【文章 27-3】非阻塞取任务（LMOVE pending processing RIGHT LEFT，≥6.2）。
     * 语法：opsForList().move(src, Direction.RIGHT, dst, Direction.LEFT)
     * 即 LMOVE——从 pending 右端弹出（最老任务）原子压入 processing 左端。
     * 原子性关键：弹出与压入之间服务端不会插入其他命令也不会"半完成"，
     * 消费者拿到任务的同时任务已在 processing 留痕——此刻崩溃，
     * 任务仍在 processing 可被 recoverAll 救回，绝不丢失。
     * 队列空返回 null（正常分支，调用方决定轮询间隔或改阻塞版）。
     */
    public String takeToProcessing() {
        return redis.opsForList().move(queuePrefix + "pending",
                org.springframework.data.redis.connection.RedisListCommands.Direction.RIGHT,
                queuePrefix + "processing",
                org.springframework.data.redis.connection.RedisListCommands.Direction.LEFT);
    }

    /**
     * 【文章 27-3】阻塞取任务（BLMOVE pending processing RIGHT LEFT timeout，≥6.2）。
     * 原生 execute 直发：BLMOVE 源空时服务端挂起该连接（客户端不空转），
     * 有新任务立即唤醒返回，超时回 nil。timeout 单位秒（支持小数）。
     * 与 BRPOP 的对照：BRPOP 只弹不留痕（崩溃丢任务），BLMOVE 弹出即
     * 留痕 processing——阻塞语义相同，可靠性升一级。
     * 注意：阻塞命令独占一条连接直到返回，连接池必须够用
     * （RedisConfig 已配 lettuce.pool，正是为阻塞命令预留）。
     */
    public String takeToProcessingBlocking(Duration timeout) {
        // BLMOVE 回复 bulk string（任务体）或 nil（超时）→ ValueOutput
        // （get() 即 byte[]/null）；原生通道一律三参 execute 显式 CommandOutput
        // （陷阱与手法见 Redis60Demo 类头第四问 / nativeExecute）
        Object reply = nativeExecute("BLMOVE", new ValueOutput<>(ByteArrayCodec.INSTANCE),
                bytes(queuePrefix + "pending"), bytes(queuePrefix + "processing"),
                bytes("RIGHT"), bytes("LEFT"),
                bytes(String.valueOf(timeout.toMillis() / 1000.0)));
        return reply == null ? null : str(reply);
    }

    /**
     * 【文章 27-3】确认完成（LMOVE processing done RIGHT LEFT，≥6.2）。
     * 业务处理成功后调用：任务从 processing 原子移入 done 归档。
     * FIFO 纪律：processing 右端是最早取走的任务，单消费者按序 ack；
     * 多消费者各自持有任务体时本简化模型不适用（应换 Stream 消费组，
     * PEL 按消费者精确追踪每条消息——这正是 Stream 的优势）。
     * 返回被归档的任务体；processing 空返回 null。
     */
    public String ackToDone() {
        return redis.opsForList().move(queuePrefix + "processing",
                org.springframework.data.redis.connection.RedisListCommands.Direction.RIGHT,
                queuePrefix + "done",
                org.springframework.data.redis.connection.RedisListCommands.Direction.LEFT);
    }

    /**
     * 【文章 27-3】崩溃恢复（LMOVE processing pending RIGHT LEFT 循环，≥6.2）。
     * 巡检发现消费者崩溃（心跳丢失/ processing 滞留超阈值）后调用：
     * 把全部在途任务搬回 pending 重新投递。逐条 LMOVE 而非 RPOPLPUSH
     * 循环——每条都是原子移动，恢复过程自身崩溃也不丢任务。
     * 返回救回的任务数。幂等：processing 空时循环立即结束返回 0。
     * 生产注意：恢复前先确认原消费者真死（否则双重处理），
     * 任务体应自带幂等键，消费侧按键去重。
     */
    public long recoverAll() {
        long recovered = 0;
        String moved;
        do {
            moved = redis.opsForList().move(queuePrefix + "processing",
                    org.springframework.data.redis.connection.RedisListCommands.Direction.RIGHT,
                    queuePrefix + "pending",
                    org.springframework.data.redis.connection.RedisListCommands.Direction.LEFT);
            if (moved != null) {
                recovered++;
            }
        } while (moved != null);
        return recovered;
    }

    /**
     * 【文章 27-3】BRPOP 阻塞弹出演示（基线命令，无版本守卫）。
     * 语法：opsForList().rightPop(key, timeout) 底层发 BRPOP key timeout——
     * 源空时服务端挂起连接，超时返回 null。与 BLMOVE 的本质区别：
     * BRPOP 弹出即从 Redis 消失（至多一次语义），演示用无妨，
     * 可靠任务投递必须走 takeToProcessing 的留痕路线。
     * 本方法同时是"阻塞超时行为"的实证入口：空队列 + 短超时 → null。
     */
    public String brpop(Duration timeout) {
        return redis.opsForList().rightPop(queuePrefix + "pending", timeout);
    }

    /** 【文章 27-3】pending 积压长度（LLEN，O(1)）：监控告警指标 */
    public long pendingSize() {
        Long size = redis.opsForList().size(queuePrefix + "pending");
        return size == null ? 0 : size;
    }

    /** 【文章 27-3】processing 在途长度（LLEN）：滞留巡检指标 */
    public long processingSize() {
        Long size = redis.opsForList().size(queuePrefix + "processing");
        return size == null ? 0 : size;
    }

    /** 【文章 27-3】done 归档长度（LLEN）：吞吐审计指标 */
    public long doneSize() {
        Long size = redis.opsForList().size(queuePrefix + "done");
        return size == null ? 0 : size;
    }

    /** 【文章 27-3】done 归档抽样（LRANGE 0 -1）：小归档全量取回审计 */
    public List<String> doneItems() {
        List<String> items = redis.opsForList().range(queuePrefix + "done", 0, -1);
        return items == null ? List.of() : items;
    }

    /**
     * 【文章 27-3】原生通道统一入口：取原生 LettuceConnection 三参 execute。
     * 显式 CommandOutput 绕过 TypeHints（陷阱详见 Redis60Demo 类头第四问）；
     * getDelegate() 剥掉 StringRedisTemplate 的装饰器/代理壳。
     */
    private Object nativeExecute(String command, CommandOutput<byte[], byte[], ?> output, byte[]... args) {
        return redis.execute((RedisCallback<Object>) connection ->
                ((LettuceConnection) ((DecoratedRedisConnection) connection).getDelegate())
                        .execute(command, output, args));
    }

    /** 【文章 27-3】UTF-8 字节化：原生通道参数统一编码 */
    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    /**
     * 【文章 27-3】原生回复转文本：execute 对 bulk string 回传 byte[]，
     * 统一兜底转换（与 VenueService 同款纪律，各类自包含便于文章引用）。
     */
    private static String str(Object raw) {
        if (raw instanceof byte[] bytes) {
            return new String(bytes, StandardCharsets.UTF_8);
        }
        return String.valueOf(raw);
    }
}