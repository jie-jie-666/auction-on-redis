package com.example.gavel.demo.structure;

import io.lettuce.core.codec.ByteArrayCodec;
import io.lettuce.core.output.ArrayOutput;
import io.lettuce.core.output.CommandOutput;
import io.lettuce.core.output.StatusOutput;
import org.springframework.data.redis.connection.DecoratedRedisConnection;
import org.springframework.data.redis.connection.lettuce.LettuceConnection;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 【文章 27-9】Redis 6.0 新命令守卫演示：SET KEEPTTL / SCAN TYPE。
 *
 * <p>四问框架（守卫演示集的公共四问，各版本类只补差异）：
 * <ol>
 *   <li><b>解决什么问题</b>：新命令在低版本服务端必然 unknown command——
 *       演示集把每个版本的代表命令用原生 execute 逐条实证，
 *       配 @RequiresRedisVersion 守卫：内嵌 5.0.14 自动 skip 并报告
 *       原因，云端高版本真跑断言。同一套代码两个环境都"说真话"。</li>
 *   <li><b>不用会怎样</b>：不守卫直接跑——内嵌环境一片红，误以为
 *       代码有 bug；或干脆不写新命令演示——文章与代码脱节，
 *       读者不知道命令真实回复形态。</li>
 *   <li><b>替代方案（只列同等或更优）</b>：Testcontainers 起真实
 *       高版本 Redis 容器在环境真实性上更优（任意版本随拉随用）——
 *       本平台演示场景用内嵌二进制（零 Docker 依赖）+ 云端补测
 *       的组合，守卫注解就是两个环境的切换开关。</li>
 *   <li><b>利用 Redis 什么性质 / 适用边界</b>：connection.execute
 *       原生通道绕过模板命令枚举（Spring Data Redis 3.5 未收录的
 *       命令也能发）。单线程命令执行保证每条演示命令自身原子。
 *       ★回复形态陷阱（本演示集公共教训，各 Demo 引用本类头）：
 *       两参 execute(cmd, args) 经 LettuceConnection$TypeHints 按命令名
 *       选解码器——已知命令按内置映射（BRPOP→KeyValueOutput、
 *       COPY→BooleanOutput、SET→StatusOutput、ZADD→IntegerOutput、
 *       HEXPIRE 族→IntegerListOutput），未收录命令（SINTERCARD/
 *       HSETEX/XACKDEL/VADD 族等）落默认 ByteArrayOutput；而
 *       ByteArrayOutput 只实现 set(ByteBuffer)，整数回复触发基类
 *       set(long) 抛 UnsupportedOperationException、数组回复 multi()
 *       空操作致元素丢失。故一律三参 execute(cmd, 显式 CommandOutput,
 *       args) 绕过 TypeHints：整数→IntegerOutput(Long)、bulk→
 *       ValueOutput(byte[])、状态→StatusOutput(String)、数组→
 *       ArrayOutput(List&lt;Object&gt;：元素 bulk→byte[]/整数→Long/
 *       嵌套→List/nil→空 List）。三参是 LettuceConnection 扩展
 *       （RedisConnection 接口未声明），且 StringRedisTemplate 回调
 *       拿到的是 DefaultStringRedisConnection 装饰器——经
 *       DecoratedRedisConnection.getDelegate() 取原生连接再强转
 *       （见 nativeExecute）。边界：原生通道无类型安全，显式指定
 *       解码器 + 防御解析是防坑核心。</li>
 * </ol>
 *
 * <p>6.0 代表命令业务价值：
 * <ul>
 *   <li>SET KEEPTTL——更新值但保留剩余 TTL。6.0 之前 SET 必清 TTL，
 *       "续值不续命"要先 TTL 查剩余再 SET 再 EXPIRE 三步（还有竞态）；
 *       KEEPTTL 一条命令原子完成。业务：缓存值刷新但过期节奏不变。</li>
 *   <li>SCAN TYPE——按数据类型过滤扫描。清理/审计只找某类键
 *       （如全部 hash），不再拉全量键回客户端逐个 TYPE 判别。</li>
 * </ul>
 *
 * <p>键由调用方给定，测试一律 TEST_PREFIX 命名空间 + TestKeyCleanup。
 */
public class Redis60Demo {

    /** 字符串模板：原生通道入口 */
    private final StringRedisTemplate redis;

    /** 【文章 27-9】构造器注入 */
    public Redis60Demo(StringRedisTemplate redis) {
        this.redis = redis;
    }

    /**
     * 【文章 27-9】SET KEEPTTL：更新值保留剩余 TTL（6.0+）。
     * 语法：SET key value KEEPTTL——与 NX/XX/EX 等选项同族，
     * KEEPTTL 声明"不动 TTL"（键本无 TTL 则保持无 TTL）。
     * 回复：+OK 状态串（原生通道转 byte[]/String，防御判 OK）。
     * 对照 plainSet：普通 SET 清空 TTL（键变永久）——测试并排
     * 断言两者 TTL 差异即 6.0 语义实证。
     */
    public boolean setKeepTtl(String key, String value) {
        // SET 回复 +OK 状态串 → StatusOutput（get() 即 String "OK"）。
        Object reply = nativeExecute("SET", new StatusOutput<>(ByteArrayCodec.INSTANCE),
                bytes(key), bytes(value), bytes("KEEPTTL"));
        return "OK".equals(str(reply));
    }

    /** 【文章 27-9】对照路线：普通 SET（任何版本），TTL 被清空 */
    public void plainSet(String key, String value) {
        redis.opsForValue().set(key, value);
    }

    /**
     * 【文章 27-9】SCAN TYPE：按类型过滤的渐进扫描（6.0+）。
     * 语法：SCAN cursor TYPE type COUNT n——TYPE 过滤在服务端
     * 完成（先扫键再查类型表，不匹配的丢弃），客户端只收到
     * 目标类型的键。回复：[新游标, 键数组]；游标回 "0" 即扫完。
     * 本方法单批演示（游标由调用方传入/续传），COUNT 是每批
     * 工作量提示而非精确条数（SCAN 的既有语义）。
     */
    public List<String> scanByType(String cursor, String type, int count) {
        // SCAN 回复 [游标, [键...]] 嵌套数组 → ArrayOutput（元素 bulk→byte[]、
        // 嵌套→List）；两参 execute 落默认 ByteArrayOutput 会丢数组结构。
        Object reply = nativeExecute("SCAN", new ArrayOutput<>(ByteArrayCodec.INSTANCE),
                bytes(cursor), bytes("TYPE"), bytes(type),
                bytes("COUNT"), bytes(String.valueOf(count)));
        List<String> keys = new ArrayList<>();
        if (reply instanceof List<?> parts && parts.size() == 2
                && parts.get(1) instanceof List<?> batch) {
            for (Object key : batch) {
                keys.add(str(key));
            }
        }
        return keys;
    }

    /**
     * 【文章 27-9】TTL 查询（对照断言用）：模板 getExpire 即 TTL 命令，
     * 返回剩余秒数；-1=键存在但无 TTL，-2=键不存在。
     */
    public long ttlSeconds(String key) {
        Long ttl = redis.getExpire(key);
        return ttl == null ? -2 : ttl;
    }

    /**
     * 【文章 27-9】原生通道统一入口：取原生 LettuceConnection 三参 execute。
     * 显式 CommandOutput 绕过 TypeHints（陷阱详见类头第四问）；
     * DecoratedRedisConnection.getDelegate() 剥掉 StringRedisTemplate 的
     * DefaultStringRedisConnection 装饰（或 close-suppressing 代理）。
     */
    private Object nativeExecute(String command, CommandOutput<byte[], byte[], ?> output, byte[]... args) {
        return redis.execute((RedisCallback<Object>) connection ->
                ((LettuceConnection) ((DecoratedRedisConnection) connection).getDelegate())
                        .execute(command, output, args));
    }

    /** 【文章 27-9】UTF-8 字节化：原生通道参数统一编码 */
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