package com.example.gavel.demo.structure;

import io.lettuce.core.codec.ByteArrayCodec;
import io.lettuce.core.output.ArrayOutput;
import io.lettuce.core.output.CommandOutput;
import io.lettuce.core.output.IntegerOutput;
import org.springframework.data.redis.connection.DecoratedRedisConnection;
import org.springframework.data.redis.connection.lettuce.LettuceConnection;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * 【文章 27-9】Redis 8.0 新命令守卫演示：HSETEX/HGETEX/HGETDEL
 * （Hash 字段级"值+TTL"融合命令族）。
 *
 * <p>四问框架：同 Redis60Demo 类头（守卫演示集公共四问），8.0 差异：
 * <ul>
 *   <li><b>解决什么问题</b>：7.4 的字段 TTL 要 HSET+HEXPIRE 两条
 *       命令（两次 RTT，中间还有"值已写 TTL 未设"的窗口）；
 *       8.0 把"写值+设 TTL"（HSETEX）、"读值+管 TTL"（HGETEX）、
 *       "读值+删字段"（HGETDEL）各融合为一条原子命令。</li>
 *   <li><b>不用会怎样</b>：两步路线的窗口期里字段无 TTL——
 *       进程恰在两步之间崩溃，该字段永久滞留（脏数据）。</li>
 *   <li><b>替代方案（只列同等或更优）</b>：Lua 脚本把 HSET+HEXPIRE
 *       包成原子在 7.4 上等价可行（本平台 RedisScripts 路线）；
 *       8.0 原生命令在简洁性与服务端优化上更优。VectorSet 族
 *       （VADD/VSIM 等）同为 8.0 核心内建，见 VectorSetDemo。</li>
 *   <li><b>利用 Redis 什么性质 / 适用边界</b>：单线程命令原子——
 *       值与 TTL 同命令生效，无中间态。FNX/FXX 条件族：FNX 仅
 *       字段不存在才写（HSETNX 的带 TTL 版）、FXX 仅存在才写。
 *       HGETEX PERSIST 读后转永久 / EX n 滑动续期——GETEX 的
 *       Hash 字段版。HGETDEL 原子读删——GETDEL 的字段版，
 *       一次性字段消费（如临时凭证）的底座。FIELDS numfields
 *       批量语法与 7.4 HEXPIRE 族一致。</li>
 * </ul>
 *
 * <p>键由调用方给定，测试一律 TEST_PREFIX 命名空间。
 * 原生通道一律三参 execute 显式 CommandOutput（陷阱与手法见 Redis60Demo
 * 类头第四问 / nativeExecute）。
 * 镜像测试 @RequiresRedisVersion("8.0")：内嵌 5.0.14 自动 skip，
 * T3 云端 8.2.13 补测。
 *
 * <p>★服务器配置（任务23）：HSETEX/HGETEX/HGETDEL 族（8.0.0 新增，非 7.4）
 * 开箱即用，无需任何服务器额外配置（非模块、无 directive 开关）。
 * 互引：deploy/redis-production.conf 与文章 27 ch18。
 */
public class Redis80Demo {

    /** 字符串模板：原生通道 + HGET 断言装配 */
    private final StringRedisTemplate redis;

    /** 【文章 27-9】构造器注入 */
    public Redis80Demo(StringRedisTemplate redis) {
        this.redis = redis;
    }

    /**
     * 【文章 27-9】HSETEX：写值同时设字段秒级 TTL。
     * 语法：HSETEX key [FNX|FXX] [EX s|PX ms|EXAT ts|PXAT ts|KEEPTTL]
     * FIELDS numfields field value...——TTL 选项在 FIELDS 段之前。
     * 回复：整数 1=写入成功（FNX/FXX 条件不满足时 0）。
     * 对照 7.4：HSET+HEXPIRE 两条 → 这里一条原子完成。
     */
    public long hsetex(String key, String field, String value, long seconds) {
        // HSETEX 回复整数 1/0 → IntegerOutput（Long）。★未收录命令落默认
        // ByteArrayOutput，整数回复触发 set(long) 抛异常，必须显式 IntegerOutput。
        Object reply = nativeExecute("HSETEX", new IntegerOutput<>(ByteArrayCodec.INSTANCE),
                bytes(key), bytes("EX"), bytes(String.valueOf(seconds)),
                bytes("FIELDS"), bytes("1"), bytes(field), bytes(value));
        return reply instanceof Long n ? n : 0;
    }

    /**
     * 【文章 27-9】HGETEX EX：读值同时滑动续期。
     * 语法：HGETEX key EX seconds FIELDS numfields field... →
     * 逐字段值数组（bulk，字段不存在为 nil）。读一次续一次命——
     * 热点字段常驻、冷字段自然过期。单字段取首元素。
     */
    public String hgetexRenew(String key, String field, long seconds) {
        // HGETEX 回复逐字段值数组（bulk，不存在为 nil 元素）→ ArrayOutput。
        Object reply = nativeExecute("HGETEX", new ArrayOutput<>(ByteArrayCodec.INSTANCE),
                bytes(key), bytes("EX"), bytes(String.valueOf(seconds)),
                bytes("FIELDS"), bytes("1"), bytes(field));
        return firstValue(reply);
    }

    /**
     * 【文章 27-9】HGETEX PERSIST：读值并撤销字段 TTL（转永久）。
     * 语法同 hgetexRenew，TTL 选项换 PERSIST。业务：临时缓存
     * 被确认长期需要时就地转正，免二次写。
     */
    public String hgetexPersist(String key, String field) {
        // HGETEX PERSIST 回复逐字段值数组 → ArrayOutput。
        Object reply = nativeExecute("HGETEX", new ArrayOutput<>(ByteArrayCodec.INSTANCE),
                bytes(key), bytes("PERSIST"),
                bytes("FIELDS"), bytes("1"), bytes(field));
        return firstValue(reply);
    }

    /**
     * 【文章 27-9】HGETDEL：原子读走即删字段。
     * 语法：HGETDEL key FIELDS numfields field... → 逐字段值数组，
     * 读到的同时字段已删。业务：一次性字段消费（临时凭证/
     * 闪购资格），并发第二个请求必拿 nil——GETDEL 的字段版。
     */
    public String hgetdel(String key, String field) {
        // HGETDEL 回复逐字段值数组（读走即删）→ ArrayOutput。
        Object reply = nativeExecute("HGETDEL", new ArrayOutput<>(ByteArrayCodec.INSTANCE),
                bytes(key), bytes("FIELDS"), bytes("1"), bytes(field));
        return firstValue(reply);
    }

    /** 【文章 27-9】读字段（断言用）：HGET，无字段返回 null */
    public String hget(String key, String field) {
        Object value = redis.opsForHash().get(key, field);
        return value == null ? null : String.valueOf(value);
    }

    /** 【文章 27-9】查字段 TTL（断言用）：HTTL（7.4+），单字段取首码 */
    public long httl(String key, String field) {
        // HTTL 回复逐字段 TTL 整数数组 → ArrayOutput（元素整数→Long）。
        Object reply = nativeExecute("HTTL", new ArrayOutput<>(ByteArrayCodec.INSTANCE),
                bytes(key), bytes("FIELDS"), bytes("1"), bytes(field));
        if (reply instanceof List<?> codes && !codes.isEmpty()
                && codes.get(0) instanceof Long code) {
            return code;
        }
        return reply instanceof Long code ? code : -2;
    }

    /**
     * 【文章 27-9】逐字段值数组解析：取首元素（单字段调用），
     * nil/空数组返回 null（字段不存在是正常分支）。
     */
    private static String firstValue(Object reply) {
        if (reply instanceof List<?> values && !values.isEmpty() && values.get(0) != null) {
            return str(values.get(0));
        }
        return null;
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