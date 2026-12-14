package com.example.gavel.scenario;

import com.example.gavel.common.RedisKeyConstants;
import org.redisson.api.RAtomicLong;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 【文章 27-2】全局发号器（String INCR 号段模式）：订单号等全局 id 的唯一来源。
 *
 * <p>四问框架：
 * <ol>
 *   <li><b>解决什么问题</b>：落槌建单需要全局唯一、趋势递增的订单号
 *       （对外短号，不暴露自增主键防推算成交量）。多实例部署下
 *       "唯一性"不能靠单机内存计数，必须有一个全局仲裁点。</li>
 *   <li><b>不用会怎样</b>：直接用数据库自增主键当订单号——每单一次
 *       INSERT 才有号，且自增 id 对外暴露可被逐单爬取推算成交量；
 *       用 UUID 则无序（B+ 树页分裂）且 36 字符太长。Redis INCR
 *       单线程原子自增，一次 RTT 拿一个号，趋势递增且短。</li>
 *   <li><b>替代方案（只列同等或更优）</b>：雪花算法（Snowflake）在
 *       "无网络往返"上更优——纯本地位运算（时间戳+机器位+序列号），
 *       零依赖零延迟，代价是要治理机器位分配与时钟回拨
 *       （对照实现见 demo.structure.SnowflakeDemo）；美团 Leaf 的
 *       号段+双 buffer 在持久性与预取上更优（号段落库、崩溃不丢段）。
 *       本服务选 Redis 号段：平台已有 Redis，步长 1000 把网络往返
 *       摊薄到千分之一，唯一性由单线程 INCRBY 原子保证，是复杂度
 *       与收益的平衡点。</li>
 *   <li><b>利用 Redis 什么性质 / 适用边界</b>：INCRBY 是单线程原子
 *       读-改-写——两个实例同时 INCRBY 1000 必然拿到不相交的两段
 *       （如 1000 与 2000），无需分布式锁。号段模式：一次取 1000 个
 *       号缓存在本地（[end-999, end]），本地 AtomicLong 分发，
 *       耗尽再取下一段——每 1000 单才一次网络往返。边界：实例崩溃
 *       会浪费当前段剩余号（id 不连续但唯一性不受影响，订单号允许
 *       跳号）；Redis 宕机期间本地段耗尽则发号阻塞——持久性要求
 *       更高的场景换 Leaf 号段落库方案。三种路线本服务都给出：
 *       号段（主路径）/ 每次 INCR（对照）/ RAtomicLong（Redisson 对照）。</li>
 * </ol>
 *
 * <p>键设计：ID_SEGMENT + 业务名（如 "order"）→ 该业务的号段计数器；
 * RAtomicLong 对照键 = 前缀 + "atomic:" + 业务名（同命名空间便于清理）。
 * 订单号形态："GV" + 号段 id（如 GV1001），VARCHAR(32) 内短号。
 */
@Service
public class IdService {

    /** 号段步长：一次 INCRBY 1000 取一千个号，网络往返摊薄到千分之一 */
    private static final long STEP = 1000L;

    /** 字符串模板：INCRBY 走 opsForValue().increment(key, delta) */
    private final StringRedisTemplate redis;

    /** Redisson 客户端：RAtomicLong 对照路线（分布式原子长整型对象） */
    private final RedissonClient redisson;

    /** 号段键前缀：生产 = RedisKeyConstants.ID_SEGMENT（gavel:id:segment:） */
    private final String segmentPrefix;

    /** 本地号段缓存：业务名 → 当前段。ConcurrentHashMap 线程安全容器 */
    private final Map<String, Segment> segments = new ConcurrentHashMap<>();

    /** 【文章 27-2】生产构造器：键前缀委托冻结常量，双客户端构造器注入 */
    @Autowired
    public IdService(StringRedisTemplate redis, RedissonClient redisson) {
        this(redis, redisson, RedisKeyConstants.ID_SEGMENT);
    }

    /** 【文章 27-2】全参构造器：测试注入 TEST_PREFIX 命名空间 */
    public IdService(StringRedisTemplate redis, RedissonClient redisson, String segmentPrefix) {
        this.redis = redis;
        this.redisson = redisson;
        this.segmentPrefix = segmentPrefix;
    }

    /**
     * 【文章 27-2】号段发号（主路径）：本地段内分发，耗尽才取新段。
     * 语法：synchronized 保证"判耗尽→取段→分发"在单实例内原子；
     * 跨实例的唯一性不靠这把锁——靠 Redis INCRBY 的单线程原子性，
     * 两实例取到的段天然不相交。increment(key, STEP) 即 INCRBY key 1000，
     * 返回自增后的值（段尾 end），段区间 = [end-STEP+1, end]。
     * 崩溃语义：实例挂掉时当前段剩余号作废（跳号），唯一性无损——
     * 订单号业务允许跳号，这是号段模式用"连续性"换"低延迟"的取舍。
     */
    public synchronized long nextId(String biz) {
        Segment segment = segments.get(biz);
        if (segment == null || segment.cursor >= segment.max) {
            Long end = redis.opsForValue().increment(segmentPrefix + biz, STEP);
            long tail = end == null ? STEP : end;
            segment = new Segment(tail - STEP, tail);
            segments.put(biz, segment);
        }
        return ++segment.cursor;
    }

    /**
     * 【文章 27-2】订单号便捷入口："GV" + 号段 id。
     * 业务：落槌建单时 DealOrder.orderNo 的唯一来源（冻结契约：
     * orderNo=IdService 生成）。前缀 GV 是拍卖行标识，纯数字 id
     * 加字母前缀后不可被误当自增主键遍历。
     */
    public String nextOrderNo() {
        return "GV" + nextId("order");
    }

    /**
     * 【文章 27-2】对照路线一：每次 INCR 一个号（无本地缓存）。
     * increment(key, 1) 即 INCR key——每号一次网络往返，
     * 与号段模式对照可实测 RTT 差异（号段快约三个数量级）。
     * 键加 ":direct" 后缀与号段键隔离，两条路线互不污染计数。
     * 适用：发号频率极低（每秒个位数）时省掉本地缓存的复杂度。
     */
    public long nextIdDirect(String biz) {
        Long value = redis.opsForValue().increment(segmentPrefix + biz + ":direct", 1);
        return value == null ? 0 : value;
    }

    /**
     * 【文章 27-2】对照路线二：Redisson RAtomicLong。
     * getAtomicLong(name).incrementAndGet()——底层同样是 INCR，
     * 但 Redisson 封装成对象 API（get/set/compareAndSet 一应俱全），
     * 与模板路线的差异在编程形态而非服务端命令。
     * 键 = 前缀 + "atomic:" + biz，落在同一命名空间便于测试清理。
     */
    public long nextIdAtomicLong(String biz) {
        RAtomicLong atomic = redisson.getAtomicLong(segmentPrefix + "atomic:" + biz);
        return atomic.incrementAndGet();
    }

    /**
     * 【文章 27-2】本地号段：cursor=已分发到的位置，max=段尾（含）。
     * 非 static 内部类无需——纯数据载体声明为 private static final，
     * 字段仅被 IdService 的 synchronized 方法访问，无需自身同步。
     */
    private static final class Segment {

        /** 分发游标：初始 = 段首-1，++cursor 即取下一个号 */
        private long cursor;

        /** 段尾（含）：cursor 到达 max 即耗尽，触发取新段 */
        private final long max;

        private Segment(long startExclusive, long max) {
            this.cursor = startExclusive;
            this.max = max;
        }
    }
}