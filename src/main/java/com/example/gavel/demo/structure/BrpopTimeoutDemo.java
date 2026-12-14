package com.example.gavel.demo.structure;

import io.lettuce.core.codec.ByteArrayCodec;
import io.lettuce.core.output.ArrayOutput;
import org.springframework.data.redis.connection.DecoratedRedisConnection;
import org.springframework.data.redis.connection.lettuce.LettuceConnection;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * 【文章 27-3】BRPOP 阻塞弹出与超时演示（5.0 基线，无需守卫）。
 *
 * <p>四问框架：
 * <ol>
 *   <li><b>解决什么问题</b>：List 队列消费者的等待姿势——RPOP
 *       轮询空队列是忙等（每次一次 RTT，间隔短压服务端、间隔长
 *       延迟高）。BRPOP 让服务端把客户端挂起（阻塞在键的
 *       blocking 链表上），有元素 LPUSH 即刻唤醒弹出——零轮询、
 *       毫秒级触达；timeout 参数保证空队列不会永久挂死。</li>
 *   <li><b>不用会怎样</b>：轮询消费 CPU/网络空转；或无超时阻塞——
 *       队列永远没消息时线程永久挂起，优雅停机都做不到。</li>
 *   <li><b>替代方案（只列同等或更优）</b>：可靠队列诉求下
 *       LMOVE/BLMOVE 更优（弹出即转入 processing 备份队列，
 *       崩溃可恢复——见 ReliableListQueue，BRPOP 弹出后崩溃
 *       消息即丢，at-most-once）；专业 MQ（RocketMQ/Kafka）在
 *       持久可靠性与消费组语义上更优。BRPOP 定位：可容忍丢失
 *       的轻量任务流（日志缓冲/通知推送）。</li>
 *   <li><b>利用 Redis 什么性质 / 适用边界</b>：List quicklist
 *       右端弹出 O(1)；服务端维护键→阻塞客户端链表，LPUSH 时
 *       按 FIFO 唤醒等待者（多消费者公平竞争，单线程命令执行
 *       保证一个元素只弹给一个客户端）。★阻塞命令独占连接——
 *       阻塞期间该连接不能发其他命令，连接池必须够用
 *       （RedisConfig 已配池）。timeout=0 表示永久阻塞（生产
 *       慎用）；5.0 只支持整数秒（6.0 起支持小数秒）。</li>
 * </ol>
 *
 * <p>原生回复形态演示：BRPOP 成功 → 二元数组 [键名, 元素]
 * （多键 BRPOP 时告知来自哪个键）；超时 → nil（null）。
 *
 * <p>★Lettuce 原生通道回复形态陷阱（本演示集公共教训，详见 Redis60Demo
 * 类头）：两参 connection.execute(cmd, args) 经 TypeHints 把 BRPOP 解码成
 * KeyValueOutput（回复是 KeyValue 对象而非 List，instanceof List 永远 false，
 * 有数据也回 null——空队列测试碰巧因 nil→null 通过，掩盖了缺陷）。故用
 * 三参 execute 显式 ArrayOutput 绕过 TypeHints：成功产 List[键byte[], 值byte[]]，
 * 超时 nil 产空 List（size!=2 → 返回 null，正常分支）。
 * 键由调用方给定，测试一律 TEST_PREFIX 命名空间。
 */
public class BrpopTimeoutDemo {

    /** 字符串模板：原生 BRPOP + LPUSH 装配 */
    private final StringRedisTemplate redis;

    /** 【文章 27-3】构造器注入 */
    public BrpopTimeoutDemo(StringRedisTemplate redis) {
        this.redis = redis;
    }

    /**
     * 【文章 27-3】原生 BRPOP：阻塞右弹 + 整数秒超时。
     * 语法：BRPOP key timeout——右端弹出（FIFO：LPUSH 左进
     * BRPOP 右出）；timeout 秒内无元素返回 nil。
     * 回复解析：成功是二元数组 [key, value]，取第二段；
     * null（超时/键不存在）是正常分支返回 null，不抛异常。
     * ★本调用会阻塞当前线程至多 timeout 秒——测试用 1s 短超时
     * 实证"超时返回 null"，绝不 0（永久阻塞）。
     */
    public String brpop(String key, int timeoutSeconds) {
        // 三参 execute + 显式 ArrayOutput：绕过 TypeHints 的 BRPOP→KeyValueOutput
        // 映射（两参 execute 会把回复解码成 KeyValue 而非 List）。ArrayOutput
        // 产 List<Object>：成功=[键byte[], 值byte[]]，超时 nil=空 List。
        // ★StringRedisTemplate 回调里的 connection 是 DefaultStringRedisConnection
        // （或其 close-suppressing 代理），经 DecoratedRedisConnection.getDelegate()
        // 取出原生 LettuceConnection 再强转——三参 execute 是 LettuceConnection
        // 扩展（RedisConnection 接口未声明），必须拿到原生连接才能调。
        Object reply = redis.execute((RedisCallback<Object>) connection ->
                ((LettuceConnection) ((DecoratedRedisConnection) connection).getDelegate())
                        .execute("BRPOP", new ArrayOutput<>(ByteArrayCodec.INSTANCE),
                                bytes(key), bytes(String.valueOf(timeoutSeconds))));
        if (reply instanceof List<?> pair && pair.size() == 2) {
            return str(pair.get(1));
        }
        return null; // 超时 nil（空 List）：正常分支
    }

    /**
     * 【文章 27-3】对照路线：RPOP 非阻塞右弹——空队列立即返回
     * null（零等待），与 BRPOP 的"等到有或超时"形成姿势对照。
     * 模板 rightPop 即 RPOP。
     */
    public String rpop(String key) {
        return redis.opsForList().rightPop(key);
    }

    /** 【文章 27-3】生产者装配：LPUSH 左进（与 BRPOP 右出构成 FIFO） */
    public void lpush(String key, String value) {
        redis.opsForList().leftPush(key, value);
    }

    /** 【文章 27-3】UTF-8 字节化 */
    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    /** 【文章 27-3】回复防御转换：bulk→byte[] 转文本，绝不裸 cast */
    private static String str(Object reply) {
        if (reply instanceof byte[] raw) {
            return new String(raw, StandardCharsets.UTF_8);
        }
        return String.valueOf(reply);
    }
}