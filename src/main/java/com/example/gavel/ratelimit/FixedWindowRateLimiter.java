package com.example.gavel.ratelimit;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;

/**
 * 【文章 27-12】【文章 27-16】【文章 29-8】固定窗口限流器：INCR+EXPIRE 原子 Lua。
 *
 * <p>═══ 类头四问 ═══
 *
 * <p><b>① 为什么用它（不用会怎样）</b>：出价接口暴露给所有竞买人，脚本小子
 * 高频刷价、前端失控重试都会把请求放大几十倍打向 DB。限流在入口把频率压到
 * 业务可承受范围（如每用户每分钟 10 次出价），保护下游。单机限流（Guava
 * RateLimiter）在多实例下各自放行，总量=单机限额×实例数，防不住总量。
 *
 * <p><b>② 利用 Redis 的什么性质</b>：
 * <ul>
 *   <li><b>INCR 单线程原子计数</b>：所有实例对同一键 INCR，计数全局精确，
 *       无"读-改-写"竞态；</li>
 *   <li><b>TTL 自动开窗关窗</b>：首个请求设 EXPIRE，窗口到期键自动删除，
 *       下个请求重新开窗——无需定时任务清理计数器；</li>
 *   <li><b>EVAL 脚本原子性</b>：INCR+判断+EXPIRE 多步压成一个命令。
 *       若 INCR 与 EXPIRE 分两条命令，中间崩溃会留下<b>永不过期</b>的计数器，
 *       该用户被永久限流（与 SET+EXPIRE 死锁同构的事故）。</li>
 * </ul>
 *
 * <p><b>③ 怎么实现</b>：一条 Lua——INCR 计数，首次（count==1）设窗口 TTL，
 * 超过限额返回 0 拒绝，否则返回 1 放行。键由调用方拼：
 * RedisKeyConstants.RATE + 场景 + ":" + 维度标识（如 "gavel:rate:bid:1001"）。
 *
 * <p><b>④ 同等或更优替代（只列同等或更好，附边界）</b>：
 * <ul>
 *   <li><b>滑动窗口（精度更优）</b>：消除固定窗口的临界双倍突发（见下表），
 *       代价是每键存 O(limit) 个成员，内存更大——SlidingWindowRateLimiter；</li>
 *   <li><b>令牌桶（突发友好更优）</b>：允许攒额度应对瞬时突发，长期速率仍受控
 *       ——TokenBucketRateLimiter；</li>
 *   <li><b>网关/Sentinel 集群限流（规则丰富度更优）</b>：熔断降级、热点参数、
 *       规则动态推送、控制台可视化，维度远多于手写限流；代价是引入额外组件。
 *       业务级细粒度（每用户每拍品）用 Redis 限流更轻，平台级治理上网关更优。</li>
 * </ul>
 *
 * <p>═══ 四路线语义对照表（本表为四者唯一对照来源，其余三类引用本表） ═══
 * <pre>
 * ┌────────────┬──────────────────┬──────────────────┬─────────────────┬──────────────────┐
 * │ 路线        │ 计数模型          │ 突发行为          │ 内存/键          │ 适用场景          │
 * ├────────────┼──────────────────┼──────────────────┼─────────────────┼──────────────────┤
 * │ 固定窗口    │ 每窗口一个计数器   │ 临界可 2 倍突发    │ O(1) 最省        │ 粗粒度总量控制     │
 * │ 滑动窗口    │ ZSet 存每次请求时刻│ 任意窗口严格≤限额  │ O(limit) 成员    │ 精确频率控制       │
 * │ 令牌桶      │ 余量+匀速补充      │ 允许攒额度突发     │ O(1) 两个字段    │ 平均速率+突发容忍  │
 * │ RRateLimiter│ Redisson 内置令牌桶│ 同令牌桶          │ O(1) 内部结构    │ 与 Redisson 生态集成│
 * └────────────┴──────────────────┴──────────────────┴─────────────────┴──────────────────┘
 * </pre>
 * 固定窗口临界问题：限额 5/秒，第 1 秒的最后 0.1 秒来 5 个、第 2 秒的最前 0.1 秒
 * 再来 5 个——两个窗口各自合法，但跨窗口的 0.2 秒内实际通过 10 个（2 倍突发）。
 * 实测见 demo.rate.FixedWindowBurstDemo；滑动窗口以"任意时刻往回看一个窗口"
 * 计数，从定义上消灭该问题。
 *
 * <p>═══ Lua 脚本逐行讲解（语法+作用+不这么写的后果） ═══
 * 脚本拼接处每一行 Lua 都配对应注释（见 static 块）：讲语法、讲作用、
 * 讲不这么写的后果；脚本文本本身保持纯净（不带 -- 注释），省带宽且
 * 文章引用时脚本与讲解分离清晰。
 *
 * <p>语法机制：DefaultRedisScript&lt;Long&gt; static final 常量——脚本对象
 * 线程安全全局复用，首次 EVAL 后自动走 EVALSHA；键走 KEYS[1]（Cluster 路由
 * 依据，严禁拼进脚本文本），参数走 ARGV（limit/windowSeconds 都是字符串，
 * Lua 内 tonumber 转数值——ARGV 永远是 string，直接比大小会犯字典序错误）。
 */
@Component
public class FixedWindowRateLimiter {

    /**
     * 【文章 27-12】【文章 27-16】【文章 29-8】固定窗口限流脚本（返回 Long：1 放行 / 0 拒绝）。
     * KEYS[1]=计数键；ARGV[1]=窗口限额；ARGV[2]=窗口秒数。
     */
    private static final DefaultRedisScript<Long> SCRIPT;

    static {
        SCRIPT = new DefaultRedisScript<>();
        SCRIPT.setScriptText(
                // INCR 原子+1 并返回新值；键不存在时先建 0 再+1（返回 1）。
                // 不这么写：GET 读值+1 再 SET 回三步走，并发下计数互相覆盖，限额失守
                "local count = redis.call('INCR', KEYS[1])\n"
                // 仅首个请求设窗口 TTL：窗口从第一次请求起算。
                // 不这么写（每次都 EXPIRE）：窗口被不断续期成"滑动过期"，永不关窗，用户被永久限流
                + "if count == 1 then\n"
                + "    redis.call('EXPIRE', KEYS[1], ARGV[2])\n"
                + "end\n"
                // 超限拒绝。注意：被拒请求也已计入 count（更严格语义）——
                // 重试风暴会持续占满计数，防止"拒绝不计数→无限重试挤占窗口"。
                // 不这么写（先 GET 判断再 INCR）：判断与计数之间并发插入，放行数超限
                + "if count > tonumber(ARGV[1]) then\n"
                + "    return 0\n"
                + "end\n"
                // 限额内放行。返回整数 1，客户端以 Long 接收
                + "return 1");
        SCRIPT.setResultType(Long.class);
    }

    /** 唯一依赖：字符串模板（计数键值是纯数字字符串） */
    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 27-16】构造器注入：final 不可变，显式可测试 */
    public FixedWindowRateLimiter(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 27-12】【文章 27-16】【文章 29-8】尝试获取一次通行额度（固定窗口）。
     *
     * <p>业务作用：出价入口第一道闸——每用户每窗口最多 limit 次，超出立即拒绝
     * （业务侧转 4290"操作过于频繁"）。窗口从该用户本窗口首次请求起算，
     * TTL 到期自动开新窗。
     *
     * <p>语法机制：execute(SCRIPT, List.of(key), limit, windowSeconds)——
     * 两个参数都转字符串传入（ARGV 本质是字符串，脚本内 tonumber 转换）；
     * 窗口秒数取 Duration.toSeconds()（EXPIRE 粒度为秒，亚秒窗口会被截断，
     * 需要毫秒级窗口应改用 PEXPIRE 变体）。返回 null 安全判定按拒绝处理。
     *
     * @param key    限流键（RATE + 场景 + ":" + 维度，调用方拼好）
     * @param limit  窗口内最大通行次数（必须 ≥1）
     * @param window 窗口时长（秒粒度）
     * @return true=放行；false=本窗口额度已尽
     */
    public boolean tryAcquire(String key, long limit, Duration window) {
        Long result = stringRedisTemplate.execute(
                SCRIPT, List.of(key), String.valueOf(limit), String.valueOf(window.toSeconds()));
        return result != null && result == 1L;
    }
}