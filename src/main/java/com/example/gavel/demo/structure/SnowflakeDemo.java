package com.example.gavel.demo.structure;

import java.util.function.LongSupplier;

/**
 * 【文章 27-2】雪花算法（Snowflake）对照演示：纯本地位运算发号 + 时钟回拨治理。
 *
 * <p>四问框架：
 * <ol>
 *   <li><b>解决什么问题</b>：全局唯一、趋势递增的 64 位 id，且
 *       ★零网络往返——IdService 的 Redis 号段每 1000 号仍有一次
 *       INCRBY 往返，雪花连这一次都不要：时间戳+机器位+序列号
 *       纯本地位运算拼装，纳秒级出号。</li>
 *   <li><b>不用会怎样</b>：UUID 无序（B+ 树插入页分裂、索引膨胀）
 *       且 36 字符太长；数据库自增暴露业务量且单点；纯时间戳
 *       同毫秒碰撞。雪花三段拼装同时解决唯一/有序/短小。</li>
 *   <li><b>替代方案（只列同等或更优）</b>：美团 Leaf 号段模式在
 *       持久性上更优（号段落库、双 buffer 预取、崩溃不丢段）；
 *       Leaf 雪花模式用 ZooKeeper 持久化工位分配，机器位治理
 *       更优。Redis 号段（IdService 主路径）在"无机器位治理
 *       负担"上更优——唯一性由服务端 INCRBY 原子仲裁，实例
 *       随便扩缩。雪花的代价正是机器位分配与时钟治理。</li>
 *   <li><b>利用 Redis 什么性质 / 适用边界</b>：本演示★不用 Redis
 *       （对照项：展示"离开 Redis 也能发号"的路线边界）。
 *       位布局：1 符号位 + 41 时间戳位（毫秒，自定义纪元起
 *       约 69 年）+ 10 机器位（1024 实例）+ 12 序列位（同毫秒
 *       4096 号）。趋势递增：高位是时间，id 随时间单调变大
 *       （B+ 树尾插友好）。边界：①时钟回拨——NTP 校时可能把
 *       系统时间拨回，直接发号会重复；②机器位必须全局不重复
 *       （容器化环境要治理分配）；③单机同毫秒上限 4096 号。</li>
 * </ol>
 *
 * <p>时钟回拨治理（本演示策略，测试可实证）：
 * 小幅回拨（≤5ms）——借用上次时间戳继续发号（序列号续增，
 * 不信任回拨中的时钟，也不阻塞业务）；大幅回拨（&gt;5ms）——
 * 直接抛 IllegalStateException 拒绝发号（宁可失败不可重号，
 * 人工介入校时）。生产更完备的方案：回拨等待追平 / 备用位
 * 扩展（Leaf 的做法），注释留升级接缝。
 *
 * <p>可测性设计：时钟经 LongSupplier 注入——测试用假时钟
 * 精确制造"同毫秒 4096 号""回拨 3ms""回拨 100ms"三个场景，
 * 不依赖真实时间流逝（确定性断言）。
 */
public class SnowflakeDemo {

    /** 自定义纪元：2024-01-01T00:00:00Z 的 epochMillis（41 位时间戳从它起算，延长可用年限） */
    public static final long EPOCH = 1704067200000L;

    /** 机器位上限：10 位 → 0~1023 共 1024 个实例位 */
    public static final long MAX_WORKER_ID = 1023L;

    /** 小幅回拨容忍阈值：≤5ms 借上次时间戳续发，>5ms 拒绝发号 */
    public static final long MAX_BACKWARD_MS = 5L;

    /** 序列位掩码：12 位 → 同毫秒 0~4095 */
    private static final long SEQUENCE_MASK = 4095L;

    /** 时间戳左移量：越过 10 机器位 + 12 序列位 = 22 */
    private static final int TIMESTAMP_SHIFT = 22;

    /** 机器位左移量：越过 12 序列位 */
    private static final int WORKER_SHIFT = 12;

    /** 本实例机器位：构造时校验范围，运行期不变 */
    private final long workerId;

    /** 时钟源：生产 System::currentTimeMillis，测试注入假时钟 */
    private final LongSupplier clock;

    /** 上次发号时间戳：回拨判定与同毫秒序列续增的基准 */
    private long lastTimestamp = -1L;

    /** 同毫秒序列号：每毫秒从 0 起，溢出则等下一毫秒 */
    private long sequence = 0L;

    /** 【文章 27-2】生产构造器：真实系统时钟 */
    public SnowflakeDemo(long workerId) {
        this(workerId, System::currentTimeMillis);
    }

    /** 【文章 27-2】全参构造器：测试注入假时钟（确定性回拨场景） */
    public SnowflakeDemo(long workerId, LongSupplier clock) {
        if (workerId < 0 || workerId > MAX_WORKER_ID) {
            throw new IllegalArgumentException("机器位越界（0~1023）：" + workerId);
        }
        this.workerId = workerId;
        this.clock = clock;
    }

    /**
     * 【文章 27-2】发号核心：synchronized 保证"读时钟-判回拨-续序列-
     * 拼位"单实例内原子（多线程并发 nextId 不重号）。
     * 逐行：①读时钟；②回拨判定——now < lastTimestamp 即回拨，
     * 小幅借上次时间戳（now=lastTimestamp，序列续增不重置），
     * 大幅抛异常拒绝；③同毫秒——序列 +1 与掩码（溢出归 0 则
     * tilNextMillis 自旋等下一毫秒）；异毫秒——序列归 0；
     * ④拼位：(now-EPOCH)<<22 | workerId<<12 | sequence。
     */
    public synchronized long nextId() {
        long now = clock.getAsLong();
        if (now < lastTimestamp) {
            long offset = lastTimestamp - now;
            if (offset > MAX_BACKWARD_MS) {
                throw new IllegalStateException(
                        "时钟大幅回拨 " + offset + "ms，拒绝发号（宁可失败不可重号）");
            }
            now = lastTimestamp; // 小幅回拨：借用上次时间戳续发，不信任回拨中的时钟
        }
        if (now == lastTimestamp) {
            sequence = (sequence + 1) & SEQUENCE_MASK;
            if (sequence == 0) {
                now = tilNextMillis(lastTimestamp); // 同毫秒 4096 号耗尽，等下一毫秒
            }
        } else {
            sequence = 0L;
        }
        lastTimestamp = now;
        return ((now - EPOCH) << TIMESTAMP_SHIFT) | (workerId << WORKER_SHIFT) | sequence;
    }

    /**
     * 【文章 27-2】自旋等待下一毫秒：时钟必须严格前进才返回。
     * ★假时钟测试注意：静态假时钟不会自行前进——测试只在
     * "回拨借时间戳"场景断言（不触发序列溢出），溢出等待场景
     * 用可推进的假时钟（AtomicLong::get 且测试手动 increment）。
     */
    private long tilNextMillis(long last) {
        long now = clock.getAsLong();
        while (now <= last) {
            now = clock.getAsLong();
        }
        return now;
    }

    /**
     * 【文章 27-2】反解时间戳（断言/审计用）：id >> 22 + EPOCH
     * 还原发号时刻——雪花 id 自带时间信息，客服可凭 id 定位
     * 下单时间（这也是"趋势递增"的可验证形态）。
     */
    public static long parseTimestamp(long id) {
        return (id >> TIMESTAMP_SHIFT) + EPOCH;
    }

    /** 【文章 27-2】反解机器位：(id >> 12) & 1023——审计 id 出自哪个实例 */
    public static long parseWorkerId(long id) {
        return (id >> WORKER_SHIFT) & MAX_WORKER_ID;
    }
}