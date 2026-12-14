package com.example.gavel.demo.structure;

import io.lettuce.core.codec.ByteArrayCodec;
import io.lettuce.core.output.ArrayOutput;
import io.lettuce.core.output.CommandOutput;
import io.lettuce.core.output.ValueOutput;
import org.springframework.data.redis.connection.DecoratedRedisConnection;
import org.springframework.data.redis.connection.lettuce.LettuceConnection;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.nio.charset.StandardCharsets;

/**
 * 【文章 27-9】Redis 7.4 新命令守卫演示：HEXPIRE/HTTL/HPERSIST
 * 与 listpackex 编码实证。
 *
 * <p>四问框架：同 Redis60Demo 类头（守卫演示集公共四问），7.4 差异：
 * <ul>
 *   <li><b>解决什么问题</b>：Hash 字段级 TTL——7.4 之前"整键一起死"
 *       或客户端模拟（RMapCache 辅助 ZSet+驱逐任务，见 RMapCacheDemo
 *       对照）。HEXPIRE 让服务端原生管理每个字段的寿命。</li>
 *   <li><b>不用会怎样</b>：字段级过期需求拆成 N 个 String 键——
 *       键数爆炸、失去 Hash 紧凑内存；或依赖客户端驱逐——
 *       客户端全下线时过期字段滞留。</li>
 *   <li><b>替代方案（只列同等或更优）</b>：8.0 的 HSETEX/HGETEX
 *       （写读同时管理字段 TTL）在命令融合度上更优——一条命令
 *       完成"值+TTL"，7.4 要 HSET+HEXPIRE 两条（见 Redis80Demo）。</li>
 *   <li><b>利用 Redis 什么性质 / 适用边界</b>：★云侧 8.2.13 实测：
 *       小 Hash 设置字段 TTL 后 OBJECT ENCODING 从 listpack 变
 *       listpackex——listpack 条目尾部追加过期时间戳，仍是连续
 *       紧凑内存（对照"每字段一个键"的松散形态，内存优势保留）。
 *       过期执行：服务端惰性（读到过期字段即删）+ 周期主动扫描，
 *       不依赖任何客户端。FIELDS numfields 语法显式声明字段个数
 *       （多字段批量同族命令的统一纪律）。边界：字段 TTL 与
 *       整键 TTL 并存时取更早生效者。</li>
 * </ul>
 *
 * <p>键由调用方给定，测试一律 TEST_PREFIX 命名空间。
 * 原生通道一律三参 execute 显式 CommandOutput（陷阱与手法见 Redis60Demo
 * 类头第四问 / nativeExecute）。
 * 镜像测试 @RequiresRedisVersion("7.4")：内嵌 5.0.14 自动 skip。
 *
 * <p>★服务器配置（任务23）：HEXPIRE/HTTL/HPERSIST 族（7.4.0 新增）开箱即用，
 * 无需任何服务器额外配置（非模块、无 directive 开关；字段 TTL 仅 listpackex
 * 编码支持，设 TTL 后自动切换编码，无需配置）。互引：deploy/redis-production.conf
 * 与文章 27 ch18。
 */
public class Redis74Demo {

    /** 字符串模板：原生通道 + HSET 装配 */
    private final StringRedisTemplate redis;

    /** 【文章 27-9】构造器注入 */
    public Redis74Demo(StringRedisTemplate redis) {
        this.redis = redis;
    }

    /** 【文章 27-9】装配字段（HSET，任何版本）：字段 TTL 演示的前置 */
    public void hset(String key, String field, String value) {
        redis.opsForHash().put(key, field, value);
    }

    /**
     * 【文章 27-9】HEXPIRE：给字段设秒级 TTL。
     * 语法：HEXPIRE key seconds [NX|XX|GT|LT] FIELDS numfields field...
     * ——NX 仅对无 TTL 字段设置 / XX 仅有 TTL 时 / GT 仅新 TTL 更大 /
     * LT 仅更小（条件族与 ZADD GT/LT 同一设计语言）。
     * 回复：逐字段状态码数组——1=设置成功，0=条件不满足，
     * -2=字段不存在。单字段调用取首元素。
     */
    public long hexpire(String key, String field, long seconds) {
        // HEXPIRE 回复逐字段状态码整数数组 → ArrayOutput（元素整数→Long）。
        Object reply = nativeExecute("HEXPIRE", new ArrayOutput<>(ByteArrayCodec.INSTANCE),
                bytes(key), bytes(String.valueOf(seconds)),
                bytes("FIELDS"), bytes("1"), bytes(field));
        return firstCode(reply);
    }

    /**
     * 【文章 27-9】HTTL：查字段剩余 TTL（秒）。
     * 语法：HTTL key FIELDS numfields field... → 逐字段数组：
     * 正数=剩余秒，-1=字段存在但无 TTL，-2=字段不存在。
     * 毫秒精度用 HPTTL（同族）。
     */
    public long httl(String key, String field) {
        // HTTL 回复逐字段剩余 TTL 整数数组 → ArrayOutput（元素整数→Long）。
        Object reply = nativeExecute("HTTL", new ArrayOutput<>(ByteArrayCodec.INSTANCE),
                bytes(key), bytes("FIELDS"), bytes("1"), bytes(field));
        return firstCode(reply);
    }

    /**
     * 【文章 27-9】HPERSIST：撤销字段 TTL（转永久，值保留）。
     * 语法：HPERSIST key FIELDS numfields field... → 逐字段数组：
     * 1=撤销成功，-1=字段本无 TTL，-2=字段不存在。
     */
    public long hpersist(String key, String field) {
        // HPERSIST 回复逐字段状态码整数数组 → ArrayOutput（元素整数→Long）。
        Object reply = nativeExecute("HPERSIST", new ArrayOutput<>(ByteArrayCodec.INSTANCE),
                bytes(key), bytes("FIELDS"), bytes("1"), bytes(field));
        return firstCode(reply);
    }

    /**
     * 【文章 27-9】OBJECT ENCODING：内部编码实证。
     * 语法：OBJECT ENCODING key → bulk 编码名。小 Hash 无字段 TTL
     * 时 listpack；设字段 TTL 后 listpackex（7.4 实测）；超阈值
     * （hash-max-listpack-entries/value）转 hashtable。
     * 演示价值：编码决定内存形态与操作复杂度，listpack 是连续
     * 内存顺序扫描（小数据省内存），hashtable 是 O(1) 查找
     * （大数据省时间）——Redis 按规模自动切换。
     */
    public String encodingOf(String key) {
        // OBJECT ENCODING 回复编码名（bulk）→ ValueOutput（byte[]）。
        Object reply = nativeExecute("OBJECT", new ValueOutput<>(ByteArrayCodec.INSTANCE),
                bytes("ENCODING"), bytes(key));
        return reply == null ? null : str(reply);
    }

    /** 【文章 27-9】读字段值（TTL 生效断言用）：HGET，无字段返回 null */
    public String hget(String key, String field) {
        Object value = redis.opsForHash().get(key, field);
        return value == null ? null : String.valueOf(value);
    }

    /**
     * 【文章 27-9】逐字段状态码解析：数组取首元素（单字段调用），
     * 标量防御兼容，其余形态返回 -2（按"字段不存在"分支处理）。
     */
    private static long firstCode(Object reply) {
        if (reply instanceof java.util.List<?> codes && !codes.isEmpty()
                && codes.get(0) instanceof Long code) {
            return code;
        }
        return reply instanceof Long code ? code : -2;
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