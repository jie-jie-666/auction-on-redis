package com.example.gavel.demo.structure;

import io.lettuce.core.codec.ByteArrayCodec;
import io.lettuce.core.output.ArrayOutput;
import io.lettuce.core.output.CommandOutput;
import io.lettuce.core.output.StatusOutput;
import org.springframework.data.redis.connection.DecoratedRedisConnection;
import org.springframework.data.redis.connection.lettuce.LettuceConnection;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 【文章 27-9】Redis 8.2 新命令守卫演示：XACKDEL/XDELEX
 * （Stream 确认与删除的融合升级）。
 *
 * <p>四问框架：同 Redis60Demo 类头（守卫演示集公共四问），8.2 差异：
 * <ul>
 *   <li><b>解决什么问题</b>：8.2 之前 XACK 只清 PEL 引用，消息体
 *       仍留在流里占内存——要回收还得再发 XDEL（两条命令，且
 *       XDEL 不检查其他消费组是否还引用该消息，误删会让别的组
 *       读不到历史）。XACKDEL 一条命令"确认+删除"，配上显式
 *       ACKED 策略才是"引用计数安全删除"；XDELEX 把 XDEL 升级
 *       为可选引用策略（KEEPREF 保留引用/DELREF 连带删引用/
 *       ACKED 只删已确认的）。</li>
 *   <li><b>不用会怎样</b>：高吞吐成交流只 XACK 不 XDEL——消息体
 *       无限堆积吃内存；裸 XDEL——其他消费组 PEL 里出现悬空引用。</li>
 *   <li><b>替代方案（只列同等或更优）</b>：XADD MAXLEN ~ n 近似
 *       修剪在"总量控制"上更优（写入即修剪，零额外命令）；
 *       XACKDEL/XDELEX 在"逐条精确回收+引用安全"上更优，两者互补。
 *       业务主路径 DealStreamService.ackDel/xdel 已封装同款命令。</li>
 *   <li><b>利用 Redis 什么性质 / 适用边界</b>：Stream rax 树存
 *       消息体 + 每消费组 PEL 存引用——显式 ACKED 策略利用引用
 *       计数判定"所有组都确认了才真删"。★官方语法（云 8.2.13
 *       实测校正）：XACKDEL key group [KEEPREF|DELREF|ACKED] IDS
 *       numids id...；XDELEX key [KEEPREF|DELREF|ACKED] IDS numids
 *       id...。★默认策略是 KEEPREF（确认即删、不管他组引用，
 *       会留悬空 PEL）——"引用安全"必须显式传 ACKED，本演示
 *       两方法都显式传。回复均为逐 id 状态码数组：1=确认/删除
 *       成功；2=ACKED 下因他组引用/未全确认而未删；-1=PEL 无此
 *       id（XACKDEL）/无此条目（XDELEX）。</li>
 * </ul>
 *
 * <p>原生通道一律三参 execute 显式 CommandOutput（陷阱与手法见
 * Redis60Demo 类头第四问 / nativeExecute）。
 *
 * <p>键由调用方给定，测试一律 TEST_PREFIX 命名空间。
 * 镜像测试 @RequiresRedisVersion("8.2")：内嵌 5.0.14 自动 skip，
 * T3 云端 8.2.13 补测。
 *
 * <p>★服务器配置（任务23）：XACKDEL/XDELEX（8.2.0 新增）开箱即用，无需任何
 * 服务器额外配置（Stream 命令族非模块、无 directive 开关；流本体持久化
 * 依赖 appendonly，见 DealStreamService 类头★服务器配置段）。互引：文章 27 ch18。
 */
public class Redis82Demo {

    /** 字符串模板：原生通道 + Stream 常规 ops */
    private final StringRedisTemplate redis;

    /** 【文章 27-9】构造器注入 */
    public Redis82Demo(StringRedisTemplate redis) {
        this.redis = redis;
    }

    /**
     * 【文章 27-9】建消费组（XGROUP CREATE ... MKSTREAM，5.0 基线）。
     * 演示前置：XACKDEL 必须有消费组与 PEL。MKSTREAM：键不存在
     * 时顺带建空流（不带则报错）。$ 起点：只消费建组后的新消息。
     * BUSYGROUP（组已存在）由调用方测试幂等处理或先删键。
     */
    public void createGroup(String key, String group) {
        // XGROUP CREATE 回复 +OK 状态串 → StatusOutput（get() 即 String "OK"）
        nativeExecute("XGROUP", new StatusOutput<>(ByteArrayCodec.INSTANCE),
                bytes("CREATE"), bytes(key), bytes(group), bytes("$"), bytes("MKSTREAM"));
    }

    /**
     * 【文章 27-9】产出一条消息（XADD key * field value，5.0 基线）。
     * MapRecord.create + opsForStream().add——RecordId.autoGenerate
     * 即 "*"（服务端生成 毫秒时间戳-序号 id）。返回 id 字符串。
     */
    public String addEntry(String key, String field, String value) {
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put(field, value);
        RecordId id = redis.opsForStream().add(MapRecord.create(key, fields));
        return id == null ? null : id.getValue();
    }

    /**
     * 【文章 27-9】读走但不确认（模拟崩溃消费者，制造 PEL 滞留）。
     * XREADGROUP GROUP group consumer COUNT 1 STREAMS key >——
     * ">" 只读未投递的新消息；读完不 XACK，消息滞留 PEL
     * （XACKDEL 的演示前置：先有 PEL 引用才能演示确认+删除）。
     * 返回读到的消息 id（无消息返回 null）。
     */
    public String consumeWithoutAck(String key, String group, String consumer) {
        // XREADGROUP 回复嵌套数组 → ArrayOutput（bulk 元素→byte[]、嵌套→List；
        // 无新消息时 nil 数组→空 List，下方防御解析返回 null 正常分支）
        Object reply = nativeExecute("XREADGROUP", new ArrayOutput<>(ByteArrayCodec.INSTANCE),
                bytes("GROUP"), bytes(group), bytes(consumer),
                bytes("COUNT"), bytes("1"), bytes("STREAMS"), bytes(key), bytes(">"));
        // 回复：[[键名, [[id, [f, v, ...]], ...]]] 或 nil（无新消息）
        if (reply instanceof List<?> streams && !streams.isEmpty()
                && streams.get(0) instanceof List<?> stream && stream.size() == 2
                && stream.get(1) instanceof List<?> entries && !entries.isEmpty()
                && entries.get(0) instanceof List<?> entry && !entry.isEmpty()) {
            return str(entry.get(0));
        }
        return null;
    }

    /**
     * 【文章 27-9】XACKDEL：确认并安全删除（8.2 核心演示）。
     * 官方语法：XACKDEL key group [KEEPREF|DELREF|ACKED] IDS numids
     * id...——numids 显式声明 id 个数。★策略必须显式传 ACKED：
     * 默认 KEEPREF 是"确认即删"（他组 PEL 会悬空），云 8.2.13
     * 首跑 xackdelEx 期望 2 实得 1 就是漏传策略踩中默认值。
     * ACKED：所有组都确认才真删。回复：逐 id 状态码数组
     * （1=确认且删/2=确认但他组仍引用未删/-1=PEL 无此 id），
     * 单 id 取首元素。
     */
    public Long ackDel(String key, String group, String id) {
        // 回复逐 id 状态码整数数组 → ArrayOutput（整数元素→Long）；
        // ACKED 必须在 IDS 之前（官方语法：策略选项在 IDS 段前）
        Object reply = nativeExecute("XACKDEL", new ArrayOutput<>(ByteArrayCodec.INSTANCE),
                bytes(key), bytes(group), bytes("ACKED"), bytes("IDS"), bytes("1"), bytes(id));
        return firstCode(reply);
    }

    /**
     * 【文章 27-9】XDELEX：按 id 删除（可选引用策略，8.2）。
     * 官方语法：XDELEX key [KEEPREF|DELREF|ACKED] IDS numids id...。
     * ★默认 KEEPREF=有 PEL 引用也照删（留悬空引用，非"引用安全"）；
     * 本方法显式传 ACKED：所有组都确认了才删，否则回 2。
     * DELREF 则连带清引用。回复：逐 id 状态码数组（1=已删/
     * -1=无此条目/2=ACKED 下有引用未删）。
     */
    public Long xdelEx(String key, String id) {
        // 回复逐 id 状态码整数数组 → ArrayOutput（整数元素→Long）；
        // 显式 ACKED 在 IDS 前，与 ackDel 同款引用安全纪律
        Object reply = nativeExecute("XDELEX", new ArrayOutput<>(ByteArrayCodec.INSTANCE),
                bytes(key), bytes("ACKED"), bytes("IDS"), bytes("1"), bytes(id));
        return firstCode(reply);
    }

    /** 【文章 27-9】流长度（删除生效断言用）：XLEN，空键 0 */
    public long xlen(String key) {
        Long size = redis.opsForStream().size(key);
        return size == null ? 0 : size;
    }

    /** 【文章 27-9】PEL 滞留数（确认生效断言用）：XPENDING 摘要 */
    public long pendingCount(String key, String group) {
        var summary = redis.opsForStream().pending(key, group);
        return summary == null ? 0 : summary.getTotalPendingMessages();
    }

    /**
     * 【文章 27-9】逐 id 状态码解析：数组取首元素，标量防御兼容，
     * 其余形态返回 null（调用方按异常分支断言，绝不裸 cast）。
     */
    private static Long firstCode(Object reply) {
        if (reply instanceof List<?> codes && !codes.isEmpty()
                && codes.get(0) instanceof Long code) {
            return code;
        }
        return reply instanceof Long code ? code : null;
    }

    /**
     * 【文章 27-9】原生通道统一入口：取原生 LettuceConnection 三参 execute。
     * 显式 CommandOutput 绕过 TypeHints（陷阱详见 Redis60Demo 类头第四问）；
     * getDelegate() 剥掉 StringRedisTemplate 的装饰器/代理壳。
     */
    private Object nativeExecute(String command, CommandOutput<byte[], byte[], ?> output, byte[]... args) {
        return redis.execute((RedisCallback<Object>) connection ->
                ((LettuceConnection) ((DecoratedRedisConnection) connection).getDelegate())
                        .execute(command, output, args));
    }

    /** 【文章 27-9】UTF-8 字节化 */
    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    /** 【文章 27-9】回复防御转换：bulk→byte[] 转文本，绝不裸 cast */
    private static String str(Object reply) {
        if (reply instanceof byte[] raw) {
            return new String(raw, StandardCharsets.UTF_8);
        }
        return String.valueOf(reply);
    }
}