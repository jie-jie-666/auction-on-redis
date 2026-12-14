package com.example.gavel.demo.structure;

import io.lettuce.core.codec.ByteArrayCodec;
import io.lettuce.core.output.ArrayOutput;
import io.lettuce.core.output.CommandOutput;
import io.lettuce.core.output.IntegerOutput;
import io.lettuce.core.output.ValueOutput;
import org.springframework.data.redis.connection.DecoratedRedisConnection;
import org.springframework.data.redis.connection.lettuce.LettuceConnection;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 【文章 27-9】Redis 6.2 新命令守卫演示：GETDEL/GETEX/COPY/SMISMEMBER/
 * ZADD GT|LT/ZDIFF/ZUNION。
 *
 * <p>四问框架：同 Redis60Demo 类头（守卫演示集公共四问），此处只列
 * 6.2 各命令的业务价值与利用的性质：
 * <ul>
 *   <li>GETDEL——原子"读走即删"。业务：一次性令牌/验证码消费，
 *       6.2 之前 GET+DEL 两步有竞态（两个请求都 GET 到同一令牌）；
 *       GETDEL 单线程原子保证只有一个请求拿到值。利用性质：
 *       单命令原子读-改-写。</li>
 *   <li>GETEX——读值同时管理 TTL（EX/PX/EXAT/PXAT/PERSIST）。
 *       业务：滑动过期（读一次续一次命）或读后转永久。
 *       对照 GET+EXPIRE 两步竞态，一条命令原子完成。</li>
 *   <li>COPY——服务端键复制（可跨库 DB 参数、REPLACE 覆盖）。
 *       业务：缓存快照/灰度键克隆，数据不出服务端（对照
 *       DUMP+RESTORE 序列化路线，COPY 更直接）。</li>
 *   <li>SMISMEMBER——批量成员判定，一次 RTT 查 N 个成员
 *       （对照 N 次 SISMEMBER）。回复逐成员 1/0 数组。</li>
 *   <li>ZADD GT/LT——条件更新分数：GT 只在新分更大时更新、
 *       LT 只在更小时更新（新成员总是加入）。业务：排行榜
 *       "只涨不跌"（GT 防旧分数回放覆盖新高）——这正是 M2
 *       出价推进 ZSet 的原子护栏，无需客户端读-比-写。
 *       利用性质：skiplist 更新在单线程命令内完成比较+写入。</li>
 *   <li>ZDIFF/ZUNION——ZSet 差集/并集（ZMPOP 见 7.0 演示）。
 *       业务：共同关注差集（我关注的减去他关注的）、多榜合并。
 *       利用性质：服务端集合代数，O(N+M) 归并而非客户端拉全量。</li>
 * </ul>
 *
 * <p>键由调用方给定，测试一律 TEST_PREFIX 命名空间。
 * 原生通道一律三参 execute 显式 CommandOutput（陷阱与手法见 Redis60Demo
 * 类头第四问 / nativeExecute）。
 * 镜像测试 @RequiresRedisVersion("6.2")：内嵌 5.0.14 自动 skip。
 */
public class Redis62Demo {

    /** 字符串模板：原生通道 + 常规 ops 对照 */
    private final StringRedisTemplate redis;

    /** 【文章 27-9】构造器注入 */
    public Redis62Demo(StringRedisTemplate redis) {
        this.redis = redis;
    }

    /**
     * 【文章 27-9】GETDEL：原子读走即删。语法：GETDEL key →
     * 旧值（bulk）或 nil（键不存在）。读到的同时键已删除——
     * 第二个并发请求必拿 nil，一次性消费语义的原子底座。
     */
    public String getDel(String key) {
        // GETDEL 回复旧值（bulk）或 nil → ValueOutput（byte[]/null）。
        Object reply = nativeExecute("GETDEL", new ValueOutput<>(ByteArrayCodec.INSTANCE), bytes(key));
        return reply == null ? null : str(reply);
    }

    /**
     * 【文章 27-9】GETEX PERSIST：读值并撤销 TTL（转永久）。
     * 语法：GETEX key PERSIST → 值不变、TTL 清除。
     * 对照路线 GETEX key EX n 为滑动续期（读一次续 n 秒）。
     */
    public String getExPersist(String key) {
        // GETEX 回复值（bulk）或 nil → ValueOutput。
        Object reply = nativeExecute("GETEX", new ValueOutput<>(ByteArrayCodec.INSTANCE),
                bytes(key), bytes("PERSIST"));
        return reply == null ? null : str(reply);
    }

    /**
     * 【文章 27-9】COPY：服务端键复制。语法：COPY src dst [REPLACE]
     * → 整数 1=复制成功，0=目标已存在且未带 REPLACE（不覆盖）。
     * TTL 随值一起复制（源键剩余寿命原样带走）。
     */
    public boolean copy(String source, String destination, boolean replace) {
        // COPY 回复整数 1/0 → IntegerOutput（Long）。★两参 execute 经 TypeHints
        // 把 COPY 映射成 BooleanOutput（回复是 Boolean 而非 Long，instanceof Long
        // 永远 false → 恒返回 false），显式 IntegerOutput 修正。
        Object reply = replace
                ? nativeExecute("COPY", new IntegerOutput<>(ByteArrayCodec.INSTANCE),
                        bytes(source), bytes(destination), bytes("REPLACE"))
                : nativeExecute("COPY", new IntegerOutput<>(ByteArrayCodec.INSTANCE),
                        bytes(source), bytes(destination));
        return reply instanceof Long n && n == 1;
    }

    /**
     * 【文章 27-9】SMISMEMBER：批量成员判定。语法：SMISMEMBER key
     * member... → 与入参等长的 1/0 数组（逐成员存在性）。
     * 一次 RTT 替代 N 次 SISMEMBER——Set 的 hashtable/intset
     * 编码下单成员判定 O(1)，批量即 N 个 O(1) 服务端内完成。
     */
    public List<Boolean> smismember(String key, String... members) {
        List<byte[]> args = new ArrayList<>();
        args.add(bytes(key));
        for (String member : members) {
            args.add(bytes(member));
        }
        // SMISMEMBER 回复逐成员 1/0 整数数组 → ArrayOutput（元素整数→Long）。
        Object reply = nativeExecute("SMISMEMBER", new ArrayOutput<>(ByteArrayCodec.INSTANCE),
                args.toArray(new byte[0][]));
        List<Boolean> result = new ArrayList<>();
        if (reply instanceof List<?> flags) {
            for (Object flag : flags) {
                result.add(flag instanceof Long n && n == 1);
            }
        }
        return result;
    }

    /**
     * 【文章 27-9】ZADD GT：只涨不跌的条件加分。
     * 语法：ZADD key GT score member——GT 修饰符：已存在成员
     * 仅当新 score > 当前 score 才更新；新成员总是加入。
     * 回复：新增成员数（不含"仅更新"的成员——要统计更新数加 CH）。
     * 业务：出价排行榜防旧价回放（M2 主路径用 Lua 比较，GT 是
     * 6.2+ 的原生等价护栏）。LT 对称：只跌不涨（降价榜）。
     */
    public long zaddGt(String key, String member, double score) {
        // ZADD 回复新增成员数（整数）→ IntegerOutput（Long）。
        Object reply = nativeExecute("ZADD", new IntegerOutput<>(ByteArrayCodec.INSTANCE),
                bytes(key), bytes("GT"), bytes(String.valueOf(score)), bytes(member));
        return reply instanceof Long n ? n : 0;
    }

    /** 【文章 27-9】ZADD LT：只跌不涨（与 GT 对称，语义见 zaddGt） */
    public long zaddLt(String key, String member, double score) {
        // ZADD 回复新增成员数（整数）→ IntegerOutput（Long）。
        Object reply = nativeExecute("ZADD", new IntegerOutput<>(ByteArrayCodec.INSTANCE),
                bytes(key), bytes("LT"), bytes(String.valueOf(score)), bytes(member));
        return reply instanceof Long n ? n : 0;
    }

    /**
     * 【文章 27-9】ZDIFF：差集。语法：ZDIFF numkeys key1 key2...
     * → 在第一个 ZSet 但不在其余 ZSet 的成员数组（不带分数；
     * WITHSCORES 可附带）。numkeys 显式声明键个数——多键命令
     * 的统一语法纪律（服务端据此切分键段与选项段）。
     */
    public List<String> zdiff(String... keys) {
        return multiKeySetCommand("ZDIFF", keys);
    }

    /**
     * 【文章 27-9】ZUNION：并集。语法：ZUNION numkeys key1 key2...
     * → 全部成员（默认 AGGREGATE SUM 分数求和；可选 MIN/MAX）。
     * 业务：多场次排行榜合并总榜。服务端归并 skiplist，
     * 客户端零全量拉取。
     */
    public List<String> zunion(String... keys) {
        return multiKeySetCommand("ZUNION", keys);
    }

    /** 【文章 27-9】播种 ZSet（测试装配用）：普通 ZADD 无修饰符 */
    public void seedZset(String key, String member, double score) {
        redis.opsForZSet().add(key, member, score);
    }

    /** 【文章 27-9】查分数（GT/LT 断言用）：ZSCORE，无成员返回 null */
    public Double scoreOf(String key, String member) {
        return redis.opsForZSet().score(key, member);
    }

    /**
     * 【文章 27-9】多键集合命令公共拼装：cmd numkeys key1 key2...
     * ——ZDIFF/ZUNION 语法同构，抽公共方法防两处拼装漂移。
     */
    private List<String> multiKeySetCommand(String command, String... keys) {
        List<byte[]> args = new ArrayList<>();
        args.add(bytes(String.valueOf(keys.length)));
        for (String key : keys) {
            args.add(bytes(key));
        }
        // ZDIFF/ZUNION 回复成员数组（bulk）→ ArrayOutput（元素 bulk→byte[]）。
        Object reply = nativeExecute(command, new ArrayOutput<>(ByteArrayCodec.INSTANCE),
                args.toArray(new byte[0][]));
        List<String> members = new ArrayList<>();
        if (reply instanceof List<?> items) {
            for (Object item : items) {
                members.add(str(item));
            }
        }
        return members;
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