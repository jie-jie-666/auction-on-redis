package com.example.gavel.demo.structure;

import io.lettuce.core.codec.ByteArrayCodec;
import io.lettuce.core.output.ArrayOutput;
import io.lettuce.core.output.CommandOutput;
import io.lettuce.core.output.IntegerOutput;
import io.lettuce.core.output.StatusOutput;
import io.lettuce.core.output.ValueOutput;
import org.springframework.data.redis.connection.DecoratedRedisConnection;
import org.springframework.data.redis.connection.lettuce.LettuceConnection;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 【文章 27-9】Redis 7.0 新命令守卫演示：SINTERCARD/LMPOP/ZMPOP/
 * EXPIRETIME/FUNCTION 族。
 *
 * <p>四问框架：同 Redis60Demo 类头（守卫演示集公共四问），此处只列
 * 7.0 各命令的业务价值与利用的性质：
 * <ul>
 *   <li>SINTERCARD——交集基数（只数个数不拉成员）。业务：共同关注
 *       数量展示。对照 SINTER 拉全量交集再 size：SINTERCARD 服务端
 *       计数即返回，LIMIT 参数还能提前短路（数到上限即停）。</li>
 *   <li>LMPOP/ZMPOP——多队列/多榜原子批量弹出。业务：多优先级
 *       队列消费（先弹高优先级队列，空则次之）——7.0 之前要
 *       Lua 脚本模拟，原生一条命令原子完成"选队列+弹出"。
 *       利用性质：单线程原子 + List quicklist/ZSet skiplist 端点操作。</li>
 *   <li>EXPIRETIME——读键过期的绝对时间戳（秒）。对照 TTL 只给
 *       剩余秒数：审计/对账要"具体几点过期"，EXPIRETIME 直接给
 *       epoch（-1 无 TTL / -2 键不存在）。</li>
 *   <li>FUNCTION 族——服务端函数库（Lua 脚本的持久化升级）。
 *       EVAL 每次传脚本体（脚本缓存易失、SCRIPT LOAD 不跨重启），
 *       FUNCTION LOAD 把函数库持久化进 RDB/AOF 并随主从复制——
 *       重启/故障转移后函数仍在。业务：复杂原子逻辑（比价+更新+
 *       去重）沉淀为服务端函数。★函数库是全局对象不是键——
 *       TestKeyCleanup 的 SCAN 清不掉，测试必须显式 FUNCTION DELETE
 *       （本类提供 deleteFunction，镜像测试 finally 调用）。</li>
 * </ul>
 *
 * <p>键由调用方给定，测试一律 TEST_PREFIX 命名空间。
 * 原生通道一律三参 execute 显式 CommandOutput（陷阱与手法见 Redis60Demo
 * 类头第四问 / nativeExecute）。
 * 镜像测试 @RequiresRedisVersion("7.0")：内嵌 5.0.14 自动 skip。
 */
public class Redis70Demo {

    /** 演示函数库名：gavel 前缀防与云端其他库撞名 */
    public static final String LIBRARY_NAME = "gavel_demo_lib";

    /** 演示函数名：回显第一个参数（最小可验证函数） */
    public static final String FUNCTION_NAME = "gavel_echo";

    /** 字符串模板：原生通道 + 常规 ops 装配 */
    private final StringRedisTemplate redis;

    /** 【文章 27-9】构造器注入 */
    public Redis70Demo(StringRedisTemplate redis) {
        this.redis = redis;
    }

    /**
     * 【文章 27-9】SINTERCARD：交集基数。语法：SINTERCARD numkeys
     * key... [LIMIT n] → 整数基数。LIMIT 0=不限制；LIMIT n 数到 n
     * 即短路返回（"至少 n 个共同点"的判定场景省算力）。
     * 与 TagService.commonTagCount 同一命令（业务主路径已用）。
     */
    public long sintercard(int limit, String... keys) {
        List<byte[]> args = new ArrayList<>();
        args.add(bytes(String.valueOf(keys.length)));
        for (String key : keys) {
            args.add(bytes(key));
        }
        args.add(bytes("LIMIT"));
        args.add(bytes(String.valueOf(limit)));
        // SINTERCARD 回复整数基数 → IntegerOutput（Long）。★未收录命令落默认
        // ByteArrayOutput，整数回复触发 set(long) 抛异常，必须显式 IntegerOutput。
        Object reply = nativeExecute("SINTERCARD", new IntegerOutput<>(ByteArrayCodec.INSTANCE),
                args.toArray(new byte[0][]));
        return reply instanceof Long n ? n : 0;
    }

    /**
     * 【文章 27-9】LMPOP：多 List 批量弹出。语法：LMPOP numkeys
     * key... LEFT|RIGHT [COUNT n] → [命中的键名, [元素...]]，
     * 全空返回 nil。按声明顺序选第一个非空队列弹出——多优先级
     * 消费的原子形态（选队列与弹出之间不被插队）。
     * 返回弹出元素列表（空列表=全空，正常分支）。
     */
    public List<String> lmpopLeft(int count, String... keys) {
        // LMPOP 回复 [键名, [元素...]] 嵌套数组（全空 nil→空 List）→ ArrayOutput。
        Object reply = nativeExecute("LMPOP", new ArrayOutput<>(ByteArrayCodec.INSTANCE),
                popArgs("LEFT", count, keys));
        return parsePopElements(reply);
    }

    /**
     * 【文章 27-9】ZMPOP：多 ZSet 批量弹出。语法：ZMPOP numkeys
     * key... MIN|MAX [COUNT n] → [命中的键名, [[member, score], ...]]。
     * MIN 弹最低分（延时队列到点任务形态）、MAX 弹最高分
     * （排行榜 Top 收割形态）。返回 member→score 保序映射。
     */
    public Map<String, Double> zmpopMin(int count, String... keys) {
        // ZMPOP 回复 [键名, [[member, score], ...]] 嵌套数组 → ArrayOutput。
        Object reply = nativeExecute("ZMPOP", new ArrayOutput<>(ByteArrayCodec.INSTANCE),
                popArgs("MIN", count, keys));
        Map<String, Double> result = new LinkedHashMap<>();
        if (reply instanceof List<?> parts && parts.size() == 2
                && parts.get(1) instanceof List<?> pairs) {
            for (Object pair : pairs) {
                if (pair instanceof List<?> ms && ms.size() == 2) {
                    result.put(str(ms.get(0)), Double.parseDouble(str(ms.get(1))));
                }
            }
        }
        return result;
    }

    /**
     * 【文章 27-9】EXPIRETIME：过期绝对时间戳（秒）。
     * 语法：EXPIRETIME key → epoch 秒；-1=键存在但无 TTL；
     * -2=键不存在。PSETEX 设的毫秒 TTL 也换算成秒返回
     * （要毫秒精度用 PEXPIRETIME）。
     */
    public long expireTime(String key) {
        // EXPIRETIME 回复整数 epoch 秒 → IntegerOutput（Long）。
        Object reply = nativeExecute("EXPIRETIME", new IntegerOutput<>(ByteArrayCodec.INSTANCE), bytes(key));
        return reply instanceof Long n ? n : -2;
    }

    /**
     * 【文章 27-9】FUNCTION LOAD REPLACE：装载/替换函数库。
     * 语法：FUNCTION LOAD [REPLACE] code——code 首行必须是
     * "#!lua name=库名" 引擎声明，随后 redis.register_function
     * 注册函数。REPLACE：同名库直接替换（不带则同名报错——
     * 共享实例上重复跑测试必须 REPLACE，幂等装载）。
     * 函数体 function(keys, args)：keys 是声明的键参数、
     * args 是普通参数；返回 args[1] 即回显。回复：库名（bulk）。
     */
    public String loadFunction() {
        String code = "#!lua name=" + LIBRARY_NAME + "\n"
                + "redis.register_function('" + FUNCTION_NAME + "', function(keys, args) "
                + "return args[1] end)";
        // FUNCTION LOAD 回复库名（bulk）→ ValueOutput（byte[]）。
        Object reply = nativeExecute("FUNCTION", new ValueOutput<>(ByteArrayCodec.INSTANCE),
                bytes("LOAD"), bytes("REPLACE"), bytes(code));
        return reply == null ? null : str(reply);
    }

    /**
     * 【文章 27-9】FCALL：调用服务端函数。语法：FCALL 函数名
     * numkeys [key...] [arg...]——numkeys 声明键参数个数（服务端
     * 据此做集群键槽校验），其余是普通参数。回复：函数返回值
     * （Lua string → bulk）。对照 EVALSHA：FCALL 按名调用，
     * 不需要客户端缓存 SHA。
     */
    public String callFunction(String argument) {
        // FCALL 回复函数返回值（Lua string→bulk）→ ValueOutput。
        Object reply = nativeExecute("FCALL", new ValueOutput<>(ByteArrayCodec.INSTANCE),
                bytes(FUNCTION_NAME), bytes("0"), bytes(argument));
        return reply == null ? null : str(reply);
    }

    /**
     * 【文章 27-9】FUNCTION DELETE：删除函数库（测试清场必调）。
     * 语法：FUNCTION DELETE 库名 → +OK。★函数库全局持久（非键、
     * 不随 UNLINK 清理），共享实例上残留会污染下一轮——
     * 镜像测试 finally/@AfterAll 必须调用本方法。
     */
    public boolean deleteFunction() {
        // FUNCTION DELETE 回复 +OK 状态串 → StatusOutput（String "OK"）。
        Object reply = nativeExecute("FUNCTION", new StatusOutput<>(ByteArrayCodec.INSTANCE),
                bytes("DELETE"), bytes(LIBRARY_NAME));
        return "OK".equals(str(reply));
    }

    /** 【文章 27-9】播种 List（LMPOP 装配用）：LPUSH 左进 */
    public void seedList(String key, String... values) {
        redis.opsForList().leftPushAll(key, values);
    }

    /** 【文章 27-9】播种 ZSet（ZMPOP/SINTERCARD 装配用） */
    public void seedZset(String key, String member, double score) {
        redis.opsForZSet().add(key, member, score);
    }

    /** 【文章 27-9】播种 Set（SINTERCARD 装配用） */
    public void seedSet(String key, String... members) {
        redis.opsForSet().add(key, members);
    }

    /**
     * 【文章 27-9】LMPOP/ZMPOP 公共参数拼装：numkeys key... 方向 COUNT n。
     * 两命令语法同构（方向词 LEFT/MIN 位置一致），抽公共防漂移。
     */
    private byte[][] popArgs(String direction, int count, String... keys) {
        List<byte[]> args = new ArrayList<>();
        args.add(bytes(String.valueOf(keys.length)));
        for (String key : keys) {
            args.add(bytes(key));
        }
        args.add(bytes(direction));
        args.add(bytes("COUNT"));
        args.add(bytes(String.valueOf(count)));
        return args.toArray(new byte[0][]);
    }

    /**
     * 【文章 27-9】LMPOP 回复解析：[键名, [元素...]] 取第二段；
     * nil（全空）/形态异常返回空列表——正常分支不抛异常。
     */
    private static List<String> parsePopElements(Object reply) {
        List<String> elements = new ArrayList<>();
        if (reply instanceof List<?> parts && parts.size() == 2
                && parts.get(1) instanceof List<?> items) {
            for (Object item : items) {
                elements.add(str(item));
            }
        }
        return elements;
    }

    /**
     * 【文章 27-9】原生通道统一入口：取原生 LettuceConnection 三参 execute，
     * 显式 CommandOutput 绕过 TypeHints（陷阱详见 Redis60Demo 类头第四问）。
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