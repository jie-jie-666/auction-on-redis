package com.example.gavel.ratelimit;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

/**
 * 【文章 27-12】【文章 27-16】【文章 29-8】滑动窗口限流器：ZSet 时刻序列，任意窗口严格限额。
 *
 * <p>═══ 类头四问 ═══
 *
 * <p><b>① 为什么用它（不用会怎样）</b>：固定窗口有临界双倍突发漏洞——限额
 * 5/秒时，跨窗口边界的 0.2 秒内可通过 10 个请求（两个窗口各自合法）。对"任意
 * 连续 1 秒内不得超过 5 次"的严格频率要求（防刷价脚本贴着窗口边界打），固定
 * 窗口不合格。滑动窗口把"窗口"从日历格子改成"以当前时刻为终点往回看一段"，
 * 任何时刻的窗口计数都精确，临界漏洞从定义上消失。
 *
 * <p><b>② 利用 Redis 的什么性质</b>：
 * <ul>
 *   <li><b>ZSet 有序集合</b>：score=请求时刻毫秒，member=请求唯一标识——
 *       按分数有序存储天然支持"按时间范围裁剪与计数"；</li>
 *   <li><b>ZREMRANGEBYSCORE 范围删除</b>：O(log N+M) 精准删掉窗口外的陈旧
 *       请求，窗口随时间"滑动"；</li>
 *   <li><b>ZCARD 常数计数</b>：O(1) 取窗口内请求数；</li>
 *   <li><b>EVAL 脚本原子性</b>：裁剪+计数+判断+写入+续期五步一个命令，
 *       并发请求不会同时看到"额度还剩 1"而双双放行。</li>
 * </ul>
 *
 * <p><b>③ 怎么实现</b>：Lua 内先 ZREMRANGEBYSCORE 删 [0, now-window] 陈旧成员，
 * ZCARD 数剩余；≥limit 拒绝；否则 ZADD 本次请求（score=now，member=UUID 保证
 * 唯一）并 EXPIRE 续期防冷键残留。键由调用方拼：RATE + 场景 + ":" + 维度。
 *
 * <p><b>④ 同等或更优替代（只列同等或更好，附边界）</b>：
 * <ul>
 *   <li><b>固定窗口（内存更省）</b>：O(1) 计数 vs 本方案 O(limit) 成员，
 *       容忍临界突发的粗粒度场景固定窗口更划算——FixedWindowRateLimiter；</li>
 *   <li><b>令牌桶（突发友好更优）</b>：滑动窗口严格匀速，令牌桶允许攒额度
 *       应对合理突发——TokenBucketRateLimiter；</li>
 *   <li><b>网关/Sentinel 集群限流（规则丰富度更优）</b>：熔断/降级/热点参数/
 *       动态规则，平台级治理更优；业务细粒度维度 Redis 手写更轻。
 *       四路线完整对照表见 FixedWindowRateLimiter 类注释。</li>
 * </ul>
 *
 * <p>═══ 三个必须讲清的细节 ═══
 * <ul>
 *   <li><b>member 必须每次唯一</b>：ZADD 同 member 只更新 score 不新增成员——
 *       若用固定 member（如 userId），ZCARD 永远是 1，限流彻底失效。
 *       本实现每次请求生成 UUID 作 member；</li>
 *   <li><b>时间源是调用方时钟</b>：now 取客户端 System.currentTimeMillis()，
 *       多实例时钟漂移会让窗口边界抖动。更严格的做法是脚本内 redis.call('TIME')
 *       取服务端统一时钟（代价：TIME 是非确定性命令，旧版复制模型下受限，
 *       Redis 5+ 效果复制下可用）；本平台实例均有 NTP 校时，毫秒级漂移可接受；</li>
 *   <li><b>EXPIRE 每次续期</b>：与固定窗口"只首设"相反——滑动窗口的键必须
 *       活得比窗口长，否则窗口还在计数键先没了。续期时长=窗口秒数+1 秒缓冲，
 *       冷用户的键在最后一次请求后一个窗口左右自动清理，不残留。</li>
 * </ul>
 *
 * <p>语法机制：ARGV 四参=nowMillis/windowMillis/limit/uniqueMember；
 * Lua 的 math.ceil 向上取整（窗口毫秒→秒，宁多勿少防提前删键）；
 * 脚本返回 Long 1 放行/0 拒绝；DefaultRedisScript 常量全局复用走 EVALSHA。
 */
@Component
public class SlidingWindowRateLimiter {

    /**
     * 【文章 27-12】【文章 27-16】【文章 29-8】滑动窗口限流脚本（返回 Long：1 放行 / 0 拒绝）。
     * KEYS[1]=ZSet 键；ARGV[1]=当前毫秒；ARGV[2]=窗口毫秒；ARGV[3]=限额；ARGV[4]=唯一成员。
     */
    private static final DefaultRedisScript<Long> SCRIPT;

    static {
        SCRIPT = new DefaultRedisScript<>();
        SCRIPT.setScriptText(
                // ARGV 全是字符串，tonumber 转数值后才能做算术/比大小。
                // 不这么写：字符串直接相减虽会隐式转换，但比大小走字典序（"9">"10"），限额判断错乱
                "local now = tonumber(ARGV[1])\n"
                + "local window = tonumber(ARGV[2])\n"
                + "local limit = tonumber(ARGV[3])\n"
                // 裁剪窗口外陈旧请求：删 score∈[0, now-window] 的成员。
                // 不这么写：陈旧请求永远计入，用户被历史请求永久限流
                + "redis.call('ZREMRANGEBYSCORE', KEYS[1], 0, now - window)\n"
                // 数窗口内剩余请求数（O(1)）。裁剪后 ZCARD 即"最近一个窗口"的精确计数
                + "local count = redis.call('ZCARD', KEYS[1])\n"
                // 额度已满拒绝：本次请求不写入 ZSet（拒绝不留痕，窗口只记放行请求）。
                // 不这么写（先 ZADD 再判断）：被拒请求也占窗口名额，正常请求被重试风暴挤掉
                + "if count >= limit then\n"
                + "    return 0\n"
                + "end\n"
                // 放行：记录本次请求时刻。member=ARGV[4] 必须每次唯一（UUID），
                // 同 member 的 ZADD 只更新 score 不新增——固定 member 会让计数永远是 1
                + "redis.call('ZADD', KEYS[1], now, ARGV[4])\n"
                // 续期键 TTL=窗口秒数+1 缓冲：键必须活得比窗口长。
                // 不这么写（不设 TTL）：冷用户的 ZSet 永久残留，键空间无限膨胀
                + "redis.call('EXPIRE', KEYS[1], math.ceil(window / 1000) + 1)\n"
                + "return 1");
        SCRIPT.setResultType(Long.class);
    }

    /** 唯一依赖：字符串模板（ZSet 的 member/score 以字符串读写） */
    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 27-16】构造器注入：final 不可变，显式可测试 */
    public SlidingWindowRateLimiter(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 27-12】【文章 27-16】【文章 29-8】尝试获取一次通行额度（滑动窗口）。
     *
     * <p>业务作用：严格频率控制——"最近 window 时长内最多 limit 次"在任意时刻
     * 成立，无临界突发。适合防刷价、防爬等对频率精确性敏感的场景。
     *
     * <p>语法机制：now 取本机当前毫秒；member 每次生成 UUID（唯一性是本方案
     * 正确性的前提，见类注释细节①）；window.toMillis() 支持亚秒窗口
     * （比固定窗口的秒粒度更细）。返回 null 安全判定按拒绝处理。
     *
     * @param key    限流键（RATE + 场景 + ":" + 维度，调用方拼好）
     * @param limit  窗口内最大通行次数（必须 ≥1）
     * @param window 滑动窗口时长（毫秒精度）
     * @return true=放行；false=最近一个窗口内额度已尽
     */
    public boolean tryAcquire(String key, long limit, Duration window) {
        long now = System.currentTimeMillis();
        // 每次请求唯一 member：ZADD 才会新增成员而非覆盖旧时刻
        String member = UUID.randomUUID().toString();
        Long result = stringRedisTemplate.execute(
                SCRIPT, List.of(key),
                String.valueOf(now), String.valueOf(window.toMillis()),
                String.valueOf(limit), member);
        return result != null && result == 1L;
    }
}