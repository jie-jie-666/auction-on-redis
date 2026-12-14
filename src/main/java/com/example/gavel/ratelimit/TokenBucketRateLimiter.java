package com.example.gavel.ratelimit;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 【文章 27-12】【文章 27-16】【文章 29-8】令牌桶限流器：Hash 存余量+上次补充时刻，惰性补充。
 *
 * <p>═══ 类头四问 ═══
 *
 * <p><b>① 为什么用它（不用会怎样）</b>：窗口类限流把请求"均匀化"，但真实业务
 * 有合理突发——竞买人看到心仪拍品会连续快速出价几次，只要长期平均速率受控，
 * 瞬时突发应被允许。令牌桶以"匀速发牌、攒牌可 burst"的模型精确表达这种语义：
 * 桶容量=允许的最大突发量，补充速率=长期平均速率。用窗口限流做这件事，要么
 * 误杀合理突发（窗口太紧），要么放过持续超速（窗口太松）。
 *
 * <p><b>② 利用 Redis 的什么性质</b>：
 * <ul>
 *   <li><b>Hash 多字段</b>：一个键存 tokens（当前余量）+ lastRefill（上次
 *       补充时刻）两个字段，HMGET/HSET 成对读写，状态内聚；</li>
 *   <li><b>EVAL 脚本原子性</b>：读状态→按时间差补牌→判断扣牌→写回，
 *       四步一个命令。并发请求不会同时看到"还剩 1 张牌"而双双扣走；</li>
 *   <li><b>TTL 自动清理</b>：冷用户的桶在"补满所需时长+缓冲"后自动删除，
 *       下次访问重建满桶——与"一直闲置后桶必然是满的"语义完全等价，
 *       无需后台线程逐桶补牌。</li>
 * </ul>
 *
 * <p><b>③ 怎么实现</b>：惰性补充（lazy refill）——不用定时任务，每次请求时
 * 用 (now-lastRefill)×速率 算出这段时间应补的牌，min(容量, 余量+应补) 封顶，
 * 够扣则扣牌放行并写回，不够则拒绝（不扣牌）。键由调用方拼：
 * RATE + 场景 + ":" + 维度。
 *
 * <p><b>④ 同等或更优替代（只列同等或更好，附边界）</b>：
 * <ul>
 *   <li><b>Redisson RRateLimiter（工程集成更优）</b>：内置令牌桶变体，
 *       trySetRate/tryAcquire 开箱即用，与 Redisson 生态（锁/信号量）统一客户端
 *       ——RedissonRateLimiter；手写版价值在把补牌算法摊开看清；</li>
 *   <li><b>滑动窗口（严格匀速更优）</b>：不允许任何突发、任意窗口精确限额的
 *       场景滑动窗口更合适——SlidingWindowRateLimiter；</li>
 *   <li><b>网关/Sentinel 集群限流（规则丰富度更优）</b>：熔断/降级/热点参数/
 *       动态规则更完备；业务细粒度维度 Redis 手写更轻。
 *       四路线完整对照表见 FixedWindowRateLimiter 类注释。</li>
 * </ul>
 *
 * <p>═══ 四个必须讲清的细节 ═══
 * <ul>
 *   <li><b>余量保留小数</b>：低速率（如 0.5 张/秒）下每次请求间隔补的牌不足 1，
 *       若取整丢弃，桶永远攒不满、请求永远被拒。tokens 字段存浮点字符串，
 *       tonumber 读回不丢精度（Lua number 是 double，金额级精度无虞——
 *       这里只是牌数不是钱）；</li>
 *   <li><b>math.max(0, now-lastRefill)</b>：防时钟回拨——NTP 校正可能让 now
 *       小于 lastRefill，负时间差会"倒扣牌"，钳到 0 只是不补，语义安全；</li>
 *   <li><b>拒绝不扣牌</b>：牌不够时原样写回（余量不变），被拒请求不消耗额度，
 *       与滑动窗口"拒绝不留痕"语义一致；</li>
 *   <li><b>lastRefill 每次都推进到 now</b>：即使本次没补牌也推进——小数余量
 *       已存进 tokens，时间差不会被重复计算（推进时刻与余量写回在同一脚本内
 *       原子完成，无"补了牌没记时刻"的重复补牌窗口）。</li>
 * </ul>
 *
 * <p>语法机制：ARGV 四参=capacity/refillPerSecond/nowMillis/requested；
 * HMGET 返回数组，缺失字段为 false，tonumber(false)=nil 触发"首次建桶"分支；
 * HSET 多字段一次写回；EXPIRE=ceil(capacity/rate)+1（补满一桶的秒数+缓冲）。
 */
@Component
public class TokenBucketRateLimiter {

    /**
     * 【文章 27-12】【文章 27-16】【文章 29-8】令牌桶限流脚本（返回 Long：1 放行 / 0 拒绝）。
     * KEYS[1]=桶 Hash 键；ARGV[1]=容量；ARGV[2]=每秒补充速率；ARGV[3]=当前毫秒；ARGV[4]=本次索取牌数。
     */
    private static final DefaultRedisScript<Long> SCRIPT;

    static {
        SCRIPT = new DefaultRedisScript<>();
        SCRIPT.setScriptText(
                // 参数转数值：ARGV 全是字符串，算术与比大小前必须 tonumber
                "local capacity = tonumber(ARGV[1])\n"
                + "local rate = tonumber(ARGV[2])\n"
                + "local now = tonumber(ARGV[3])\n"
                + "local requested = tonumber(ARGV[4])\n"
                // 一次读两个字段：余量与上次补充时刻。HMGET 缺失字段返回 false，
                // tonumber(false)=nil——下面据此识别"桶不存在/已过期"走初始化
                + "local bucket = redis.call('HMGET', KEYS[1], 'tokens', 'lastRefill')\n"
                + "local tokens = tonumber(bucket[1])\n"
                + "local lastRefill = tonumber(bucket[2])\n"
                // 首次访问：满桶起步、时刻记现在。
                // 不这么写（nil 直接参与算术）：Lua 对 nil 做加法直接抛错断脚本
                + "if tokens == nil then\n"
                + "    tokens = capacity\n"
                + "    lastRefill = now\n"
                + "end\n"
                // 惰性补牌：时间差×速率。math.max(0,...) 防时钟回拨倒扣牌；
                // 不这么写（后台线程定时补）：多实例重复补牌、冷桶空转，复杂度陡增
                + "local elapsed = math.max(0, now - lastRefill)\n"
                // 补牌封顶容量：桶满溢出丢弃——突发上限=容量，这是令牌桶的核心约束。
                // 不这么写（不封顶）：长期闲置攒出天量额度，一次突发打穿下游
                + "tokens = math.min(capacity, tokens + elapsed * rate / 1000)\n"
                + "local allowed = 0\n"
                // 够扣才扣：小数余量保留（低速率下取整会永远攒不满牌）
                + "if tokens >= requested then\n"
                + "    tokens = tokens - requested\n"
                + "    allowed = 1\n"
                + "end\n"
                // 写回两字段：余量+时刻同脚本原子落盘。拒绝时余量原样写回（不扣牌）。
                // 不这么写（只写余量不写时刻）：下次请求重复计算同一段时间差，重复补牌
                + "redis.call('HSET', KEYS[1], 'tokens', tokens, 'lastRefill', now)\n"
                // TTL=补满一桶的秒数+1 缓冲：冷桶自动清理，重建即满桶，语义等价。
                // 不这么写（不设 TTL）：海量冷用户桶键永久残留
                + "redis.call('EXPIRE', KEYS[1], math.ceil(capacity / rate) + 1)\n"
                + "return allowed");
        SCRIPT.setResultType(Long.class);
    }

    /** 唯一依赖：字符串模板（Hash 字段值是数字字符串） */
    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 27-16】构造器注入：final 不可变，显式可测试 */
    public TokenBucketRateLimiter(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 27-12】【文章 27-16】【文章 29-8】尝试索取令牌（默认一次 1 张）。
     *
     * <p>业务作用：允许合理突发的速率控制——capacity 张牌攒满可一次用尽
     * （瞬时突发），之后按 refillPerSecond 匀速恢复（长期平均速率）。
     *
     * <p>语法机制：参数校验在 Java 侧前置（capacity≥1、rate&gt;0——脚本内
     * capacity/rate 做除数，rate≤0 会产生 inf/nan 污染桶状态，必须拦在门外）；
     * now 取本机毫秒（时钟漂移边界同滑动窗口，见其类注释细节②）。
     *
     * @param key             限流键（RATE + 场景 + ":" + 维度，调用方拼好）
     * @param capacity        桶容量（最大突发量，≥1）
     * @param refillPerSecond 每秒补充牌数（&gt;0，可小数如 0.5）
     * @return true=扣牌成功放行；false=余量不足拒绝
     */
    public boolean tryAcquire(String key, long capacity, double refillPerSecond) {
        return tryAcquire(key, capacity, refillPerSecond, 1);
    }

    /**
     * 【文章 27-12】【文章 27-16】【文章 29-8】尝试索取指定数量令牌（批量扣牌）。
     *
     * <p>业务作用：一次请求消耗多份额度的场景（如批量出价按笔数扣牌）。
     * requested&gt;capacity 时永远不可能满足——直接拒绝，避免无谓脚本执行。
     *
     * @param key             限流键
     * @param capacity        桶容量（≥1）
     * @param refillPerSecond 每秒补充牌数（&gt;0）
     * @param requested       本次索取牌数（≥1）
     * @return true=扣牌成功；false=余量不足或参数非法
     */
    public boolean tryAcquire(String key, long capacity, double refillPerSecond, long requested) {
        // 前置校验：非法参数不进脚本（rate≤0 会让脚本内除法产生 inf/nan 污染桶）
        if (capacity < 1 || refillPerSecond <= 0 || requested < 1 || requested > capacity) {
            return false;
        }
        Long result = stringRedisTemplate.execute(
                SCRIPT, List.of(key),
                String.valueOf(capacity), String.valueOf(refillPerSecond),
                String.valueOf(System.currentTimeMillis()), String.valueOf(requested));
        return result != null && result == 1L;
    }
}