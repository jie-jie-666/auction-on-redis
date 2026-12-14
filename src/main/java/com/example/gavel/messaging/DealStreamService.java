package com.example.gavel.messaging;

import com.example.gavel.common.RedisKeyConstants;
import io.lettuce.core.codec.ByteArrayCodec;
import io.lettuce.core.output.ArrayOutput;
import io.lettuce.core.output.CommandOutput;
import io.lettuce.core.output.StatusOutput;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.DecoratedRedisConnection;
import org.springframework.data.redis.connection.lettuce.LettuceConnection;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.PendingMessage;
import org.springframework.data.redis.connection.stream.PendingMessages;
import org.springframework.data.redis.connection.stream.PendingMessagesSummary;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 【文章 27-8】成交事件 Stream 消费服务：消费组 + 确认 + 认领的完整可靠消费。
 *
 * <p>四问框架：
 * <ol>
 *   <li><b>解决什么问题</b>：落槌产出的成交事件（STREAM_DEAL）必须被
 *       结算/通知/统计可靠消费——消费者崩溃未确认的消息要能被别的
 *       消费者接管，不能丢也不能无人处理。Stream 消费组 + PEL
 *       （Pending Entries List）+ XACK/XCLAIM/XAUTOCLAIM 是引擎级答案。</li>
 *   <li><b>不用会怎样</b>：Pub/Sub 推成交事件——订阅者掉线瞬间消息
 *       永久丢失（fire-and-forget），结算漏单是资损事故；List BRPOP
 *       弹出即消失，崩溃丢消息（ReliableListQueue 的双队列模式是
 *       手搭补丁）。Stream 把"已投递未确认"显式记在 PEL，
 *       崩溃恢复是引擎能力不是应用补丁。</li>
 *   <li><b>替代方案（只列同等或更优）</b>：RocketMQ/Kafka 在持久
 *       可靠性上更优——磁盘副本 + 消费位点 + 死信/重试/回溯全套，
 *       跨系统集成的成交事件总线应上专业 MQ；Redis Stream 的优势是
 *       与缓存同栈零额外组件，适合平台内部事件流转。对照 Pub/Sub：
 *       出价推送（PUBSUB_BID）用 Pub/Sub 合理（丢一帧下一帧覆盖，
 *       at-most-once 够用），成交事件必须 Stream（at-least-once +
 *       幂等消费）——同一平台两种消息语义各得其所。</li>
 *   <li><b>利用 Redis 什么性质 / 适用边界</b>：Stream 底层 rax
 *       （基数树）索引 + listpack 紧凑存储消息体，追加 O(1)；
 *       消费组把"每条消息投给组内一个消费者"做进服务端，PEL 记录
 *       投递时刻/次数/归属。XREADGROUP BLOCK 2000 COUNT 10：阻塞式
 *       拉取（不空转）+ 批量截断；XACK 确认后 PEL 移除；XPENDING
 *       查滞留；XCLAIM（5.0 基线）/XAUTOCLAIM（≥6.2）把超时未确认
 *       消息转给别的消费者——认领 min-idle 语义防止抢走正在处理的
 *       消息。边界：at-least-once（认领可能重复投递），消费侧必须
 *       幂等（按 orderNo 去重）；Stream 不自动删已确认消息，
 *       XDEL/XACKDEL（≥8.2）/MAXLEN 修剪是配套纪律。</li>
 * </ol>
 *
 * <p>键/组契约：流键 = STREAM_DEAL（冻结契约直接作完整键），
 * 组名 = STREAM_GROUP（"gavel-group"，冻结完整名）。
 * 消息体 fields 全字符串：orderNo/lotId/userId/amount（落槌产出）。
 * 版本守卫：XAUTOCLAIM ≥6.2、XACKDEL/XDELEX ≥8.2（embedded 5.0.14
 * 自动 skip，T3 云端补测）；XCLAIM/XPENDING/XACK 是 5.0 基线，
 * 崩溃认领测试在 embedded 上走 XCLAIM 路线照样实证。
 * 原生通道一律三参 execute 显式 CommandOutput（陷阱与手法见
 * Redis60Demo 类头第四问 / nativeExecute）。
 *
 * <p>★服务器配置（任务23）——appendonly/appendfsync/save（Stream 是不可再生键）：
 * XADD/XREADGROUP/XACK 命令本身开箱即用无需额外配置；真正需要服务器侧
 * 配置的是持久化——流本体与消费组 PEL 全在内存，默认 appendonly no 时
 * 重启即空库：未确认的成交事件全丢，结算漏单是资损事故。
 * <ul>
 *   <li><b>appendonly yes</b>：默认 no——开 AOF 每条写命令追加进日志，
 *       重启回放恢复。运行时 CONFIG SET appendonly yes 亦可（触发 AOF
 *       重写，未 CONFIG REWRITE 则重启丢失）；生产姿势 conf 持久化＋重启
 *       （模板已在位）。</li>
 *   <li><b>appendfsync everysec</b>：默认 everysec——每秒刷盘宕机最多丢 1 秒；
 *       always 每写 fsync 吞吐掉数量级；no 交 OS（Linux 约 30 秒）丢失窗口
 *       不可控。conf/CONFIG SET 两态皆可。</li>
 *   <li><b>save 三档（900 1/300 10/60 10000）</b>：RDB 冷备第二保险——
 *       紧凑二进制适合定时拷走异地；7.0+ 出厂默认 3600 1/300 100/60 10000，
 *       模板显式旧三档防漂移。conf＋重启。</li>
 *   <li><b>淘汰保护</b>：流键无 TTL，volatile-lru 天然免淘汰——allkeys-lru
 *       会把流本体一并淘汰（任务丢失），权衡见 conf 的 maxmemory-policy 段。</li>
 * </ul>
 * 互引：deploy/redis-production.conf（AOF/RDB 段）与文章 27 ch18。
 */
@Service
public class DealStreamService {

    /** 日志：消费/确认/认领轨迹留痕 */
    private static final Logger log = LoggerFactory.getLogger(DealStreamService.class);

    /** 字符串模板：Stream 命令族挂在 opsForStream，新命令原生 execute */
    private final StringRedisTemplate redis;

    /** 流键：生产 = RedisKeyConstants.STREAM_DEAL（冻结契约完整键） */
    private final String streamKey;

    /** 消费组名：生产 = RedisKeyConstants.STREAM_GROUP（gavel-group） */
    private final String groupName;

    /** 【文章 27-8】生产构造器：键/组委托冻结常量 */
    @Autowired
    public DealStreamService(StringRedisTemplate redis) {
        this(redis, RedisKeyConstants.STREAM_DEAL, RedisKeyConstants.STREAM_GROUP);
    }

    /** 【文章 27-8】全参构造器：测试注入 TEST_PREFIX 命名空间 */
    public DealStreamService(StringRedisTemplate redis, String streamKey, String groupName) {
        this.redis = redis;
        this.streamKey = streamKey;
        this.groupName = groupName;
    }

    /**
     * 【文章 27-8】类型明确的 Stream 操作入口。
     * 语法细节：opsForStream() 是泛型方法 &lt;HK,HV&gt;，直接链式调用
     * （如 redis.opsForStream().read(...)）时编译器无法从外层赋值目标
     * 反推 HK/HV，会退化成 MapRecord&lt;String,Object,Object&gt; 而与本类
     * 声明的 MapRecord&lt;String,String,String&gt; 不兼容。把调用收进
     * 本方法，返回类型作为推断目标锁定 HK=HV=String（StringRedisTemplate
     * 的 hashKey/hashValue 序列化器本就是 StringRedisSerializer，
     * 类型与序列化器一致），同时全部 Stream 命令统一从此出口，
     * 便于后续换 codec / 加埋点。
     */
    private StreamOperations<String, String, String> streams() {
        return redis.opsForStream();
    }

    /**
     * 【文章 27-8】建消费组（XGROUP CREATE key group $ MKSTREAM）。
     * 原生 execute 逐词：$ = 只消费建组之后的新消息（对照 0-0 从头）；
     * MKSTREAM = 流键不存在时顺带创建（否则 XGROUP CREATE 报
     * "requires the key to exist"）。BUSYGROUP（组已存在）是正常
     * 分支——多实例启动都调本方法，捕获后忽略即幂等，不抛异常。
     */
    public void ensureGroup() {
        try {
            // XGROUP CREATE 回复 +OK 状态串 → StatusOutput（get() 即 String "OK"）
            nativeExecute("XGROUP", new StatusOutput<>(ByteArrayCodec.INSTANCE),
                    bytes("CREATE"), bytes(streamKey), bytes(groupName), bytes("$"), bytes("MKSTREAM"));
        } catch (RuntimeException e) {
            if (isBusyGroup(e)) {
                log.debug("消费组 {} 已存在，幂等跳过", groupName);
                return;
            }
            throw e;
        }
    }

    /**
     * 【文章 27-8】产出成交事件（XADD key * field value...）。
     * 语法：opsForStream().add(MapRecord)——RecordId.autoGenerate()
     * 即 "*"（服务端生成 毫秒时间戳-序号 id）；fields 全字符串
     * （orderNo/lotId/userId/amount），与冻结契约一致。
     * 返回服务端生成的 RecordId（落槌侧日志/审计用）。
     * 本方法是通用产出口；落槌主路径在 HammerFallService 内联 XADD
     * （事务编排内一步完成），两处语义一致。
     */
    public RecordId addDeal(Map<String, String> fields) {
        MapRecord<String, String, String> record = MapRecord.create(streamKey, fields);
        RecordId id = streams().add(record);
        log.info("成交事件入流 {}：{}", id, fields);
        return id;
    }

    /**
     * 【文章 27-8】消费一轮（XREADGROUP GROUP group consumer BLOCK ms COUNT n STREAMS key >）。
     * 语法逐段：Consumer.from(group, consumer) 声明组内身份；
     * StreamReadOptions.empty().block(时长).count(条数) 即 BLOCK/COUNT；
     * ReadOffset.lastConsumed() 即 ">"（只取从未投递给本组的新消息）。
     * 处理→确认纪律：每条处理成功后立即 XACK（acknowledge），
     * PEL 移除该条；处理失败不 ack——消息滞留 PEL 等待认领重试，
     * 这正是 at-least-once 的实现机理。返回本轮已确认的消息列表。
     * BLOCK 期间无消息返回空列表（正常分支）；连接池必须够用
     * （阻塞命令独占连接，RedisConfig 已配池）。
     */
    public List<MapRecord<String, String, String>> consumeOnce(String consumerName,
                                                               Duration block, int count) {
        List<MapRecord<String, String, String>> records = streams().read(
                Consumer.from(groupName, consumerName),
                StreamReadOptions.empty().block(block).count(count),
                StreamOffset.create(streamKey, ReadOffset.lastConsumed()));
        List<MapRecord<String, String, String>> acked = new ArrayList<>();
        if (records == null) {
            return acked;
        }
        for (MapRecord<String, String, String> record : records) {
            // 处理动作：成交事件投影/结算由下游消费方编排，这里留痕即处理
            log.info("消费成交事件 {}：{}", record.getId(), record.getValue());
            streams().acknowledge(streamKey, groupName, record.getId());
            acked.add(record);
        }
        return acked;
    }

    /**
     * 【文章 27-8】滞留总数（XPENDING key group）。
     * 返回 PEL 摘要的总条数——"已投递未确认"积压指标；
     * 组不存在/无滞留返回 0。运维巡检第一指标。
     */
    public long pendingCount() {
        PendingMessagesSummary summary = streams().pending(streamKey, groupName);
        return summary == null ? 0 : summary.getTotalPendingMessages();
    }

    /**
     * 【文章 27-8】滞留明细 id（XPENDING key group - + count）。
     * Range.unbounded() 即 "-" 到 "+" 全区间；返回 PEL 条目列表
     * （含归属消费者/滞留时长/投递次数），认领前据此选目标。
     */
    public List<RecordId> pendingIds(int limit) {
        PendingMessages pending = streams().pending(
                streamKey, groupName, Range.unbounded(), limit);
        List<RecordId> ids = new ArrayList<>();
        if (pending != null) {
            for (PendingMessage message : pending) {
                ids.add(message.getId());
            }
        }
        return ids;
    }

    /**
     * 【文章 27-8】手动认领（XCLAIM，5.0 基线，embedded 可跑）。
     * 语法：opsForStream().claim(key, group, 新消费者, minIdle, ids...)
     * 即 XCLAIM key group consumer min-idle-time id...——只认领
     * "滞留 ≥ minIdle"的消息（防抢走正在处理的在途消息）。
     * 认领后消息归属新消费者，处理成功再 XACK。崩溃恢复测试路径：
     * 消费者 A 读走不 ack（模拟崩溃）→ B 用本方法 minIdle=0 认领 → ack。
     * 返回认领到的消息（已确认）。
     */
    public List<MapRecord<String, String, String>> claimManual(String consumerName,
                                                               Duration minIdle, RecordId... ids) {
        List<MapRecord<String, String, String>> claimed =
                streams().claim(streamKey, groupName, consumerName, minIdle, ids);
        List<MapRecord<String, String, String>> acked = new ArrayList<>();
        if (claimed == null) {
            return acked;
        }
        for (MapRecord<String, String, String> record : claimed) {
            log.info("XCLAIM 认领成交事件 {} → {}", record.getId(), consumerName);
            streams().acknowledge(streamKey, groupName, record.getId());
            acked.add(record);
        }
        return acked;
    }

    /**
     * 【文章 27-8】自动认领（XAUTOCLAIM，≥6.2 守卫，云端补测）。
     * 原生语法：XAUTOCLAIM key group consumer min-idle-time start [COUNT n]
     * ——服务端自动扫 PEL 把滞留超时的消息批量转给本消费者，
     * 省去"先 XPENDING 查 id 再 XCLAIM"两步（两步之间 PEL 可能变化）。
     * 回复（RESP2）：[新游标, [[id, [field, value, ...]], ...], 已删id列表(7.0+)]
     * ——游标用于下轮续扫（"0-0" 从头）；第三段 6.2 没有，解析防御跳过。
     * 认领后逐条处理 + XACK。返回本轮认领并确认的条数。
     */
    public int claimIdle(String consumerName, long minIdleMillis, int count) {
        // XAUTOCLAIM 回复嵌套数组 [游标, [[id,[f,v...]]...], ...] → ArrayOutput
        // （bulk 元素→byte[]、嵌套→List；两参 execute 会丢数组结构）
        Object reply = nativeExecute("XAUTOCLAIM", new ArrayOutput<>(ByteArrayCodec.INSTANCE),
                bytes(streamKey), bytes(groupName), bytes(consumerName),
                bytes(String.valueOf(minIdleMillis)), bytes("0-0"),
                bytes("COUNT"), bytes(String.valueOf(count)));
        if (!(reply instanceof List<?> parts) || parts.size() < 2
                || !(parts.get(1) instanceof List<?> entries)) {
            return 0;
        }
        int claimed = 0;
        for (Object entry : entries) {
            if (!(entry instanceof List<?> pair) || pair.size() < 2) {
                continue;
            }
            RecordId id = RecordId.of(str(pair.get(0)));
            Map<String, String> fields = parseFlatFields(pair.get(1));
            log.info("XAUTOCLAIM 认领成交事件 {} → {}：{}", id, consumerName, fields);
            streams().acknowledge(streamKey, groupName, id);
            claimed++;
        }
        return claimed;
    }

    /**
     * 【文章 27-8】确认并删除（XACKDEL，≥8.2 守卫演示，云端补测）。
     * 官方语法：XACKDEL key group [KEEPREF|DELREF|ACKED] IDS numids
     * id...——一次完成"PEL 确认 + 消息体删除"，替代 XACK + XDEL
     * 两条命令（8.2 前确认后消息体仍在流里占内存，要另发 XDEL）。
     * numids 显式声明后续 id 个数（多 id 批量语法）。
     * ★策略必须显式传 ACKED（云 8.2.13 实测校正）：默认 KEEPREF
     * 是"确认即删"，他组 PEL 会悬空——成交流被结算/审计多组
     * 消费，引用安全必须 ACKED（所有组都确认才真删）。
     * ★回复形态（RESP2）：逐 id 状态码数组——1=已确认且删除，
     * 2=已确认但因其他消费组仍引用而未删，-1=PEL 无此 id。
     * 本方法单 id 调用，取数组首元素返回；防御兼容标量回复。
     */
    public Long ackDel(RecordId id) {
        // 回复逐 id 状态码整数数组 → ArrayOutput（整数元素→Long）；
        // ACKED 在 IDS 之前（官方语法：策略选项在 IDS 段前）
        Object reply = nativeExecute("XACKDEL", new ArrayOutput<>(ByteArrayCodec.INSTANCE),
                bytes(streamKey), bytes(groupName), bytes("ACKED"), bytes("IDS"), bytes("1"), bytes(id.getValue()));
        return firstStatusCode(reply);
    }

    /**
     * 【文章 27-8】按 id 删除（XDELEX，≥8.2 守卫演示，云端补测）。
     * 官方语法：XDELEX key [KEEPREF|DELREF|ACKED] IDS numids id...。
     * ★默认 KEEPREF=有 PEL 引用也照删（留悬空引用，并非与 XDEL
     * 兼容的"引用安全"）；本方法显式传 ACKED：所有组都确认了
     * 才删，否则回 2（DELREF 则连带清引用）。★回复形态（RESP2）：
     * 逐 id 状态码数组——1=已删除，-1=无此条目，2=ACKED 下有
     * PEL 引用未删。单 id 取首元素。
     */
    public Long xdel(RecordId id) {
        // 回复逐 id 状态码整数数组 → ArrayOutput（整数元素→Long）；
        // 显式 ACKED 在 IDS 前，与 ackDel 同款引用安全纪律
        Object reply = nativeExecute("XDELEX", new ArrayOutput<>(ByteArrayCodec.INSTANCE),
                bytes(streamKey), bytes("ACKED"), bytes("IDS"), bytes("1"), bytes(id.getValue()));
        return firstStatusCode(reply);
    }

    /**
     * 【文章 27-8】逐 id 状态码回复解析：数组取首元素，标量直接收，
     * 其余形态返回 null（调用方按 null 走告警分支，绝不裸 cast）。
     */
    private static Long firstStatusCode(Object reply) {
        if (reply instanceof List<?> codes && !codes.isEmpty()) {
            return codes.get(0) instanceof Long code ? code : null;
        }
        return reply instanceof Long code ? code : null;
    }

    /**
     * 【文章 27-8】BUSYGROUP 判定：异常链逐层找消息文本。
     * Lettuce 把服务端错误包成 RedisSystemException，BUSYGROUP
     * 字样可能在 cause 里——逐层 getMessage 匹配，命中即幂等分支。
     */
    private static boolean isBusyGroup(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t.getMessage() != null && t.getMessage().contains("BUSYGROUP")) {
                return true;
            }
        }
        return false;
    }

    /**
     * 【文章 27-8】扁平 field/value 列表 → Map：XRANGE 系回复的
     * 消息体是 [f1, v1, f2, v2, ...] 扁平数组（RESP2 无 map 类型），
     * 两两配对还原。LinkedHashMap 保持字段顺序（审计可读）。
     */
    private static Map<String, String> parseFlatFields(Object raw) {
        Map<String, String> fields = new LinkedHashMap<>();
        if (raw instanceof List<?> flat) {
            for (int i = 0; i + 1 < flat.size(); i += 2) {
                fields.put(str(flat.get(i)), str(flat.get(i + 1)));
            }
        }
        return fields;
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

    /** 【文章 27-8】UTF-8 字节化：原生通道参数统一编码 */
    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    /**
     * 【文章 27-8】原生回复转文本：execute 对 bulk string 回传 byte[]，
     * 统一兜底转换（与 VenueService/ReliableListQueue 同款纪律）。
     */
    private static String str(Object raw) {
        if (raw instanceof byte[] bytes) {
            return new String(bytes, StandardCharsets.UTF_8);
        }
        return String.valueOf(raw);
    }
}