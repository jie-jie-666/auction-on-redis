package com.example.gavel.ratelimit;

import org.redisson.api.RRateLimiter;
import org.redisson.api.RateIntervalUnit;
import org.redisson.api.RateType;
import org.redisson.api.RedissonClient;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * 【文章 27-16】Redisson 限流器：RRateLimiter 内置令牌桶，OVERALL 全实例共享额度。
 * （本类不自写 Lua——限流脚本由 Redisson 内置并维护，故只标本篇标注；
 * 手写 Lua 三路线见 FixedWindow/SlidingWindow/TokenBucket 三个限流器）
 *
 * <p>═══ 类头四问 ═══
 *
 * <p><b>① 为什么用它（不用会怎样）</b>：手写令牌桶（TokenBucketRateLimiter）
 * 把补牌算法摊开看清，但工程上还要自己处理参数校验、时钟边界、脚本维护。
 * 项目已经引入 Redisson（锁/信号量/门闩都靠它），限流再手写一套就是重复造轮子：
 * RRateLimiter 开箱即用，与分布式对象共用一个客户端、一套连接与运维面。
 * 不用它的代价不是功能缺失，而是维护面扩大——两套限流实现并存，
 * 修 bug 要修两处，语义漂移风险翻倍。
 *
 * <p><b>② 利用 Redis 的什么性质</b>：
 * <ul>
 *   <li><b>内部 Lua 原子性</b>：RRateLimiter 的取牌/补牌/配置全是 Redisson
 *       内置 Lua 脚本，"读余量+按时间差补牌+判断扣牌+写回"一个命令原子完成，
 *       与手写令牌桶利用的是同一性质（单线程脚本不被插队）；</li>
 *   <li><b>Hash 存桶状态</b>：内部用 Hash 存余量与上次补充时刻，
 *       另有一个许可计数键——多字段状态内聚在一个键空间下；</li>
 *   <li><b>服务端统一时钟</b>：补牌时间差取 Redis 服务端 TIME（脚本内），
 *       多实例客户端时钟漂移不影响补牌精度——比手写版用客户端时钟更严谨。</li>
 * </ul>
 *
 * <p><b>③ 怎么实现</b>：trySetRate(RateType.OVERALL, rate, interval, SECONDS)
 * 配置"每 interval 秒发放 rate 张许可"，tryAcquire(permits) 非阻塞取牌。
 * trySetRate 是<b>只在不存在的时设置</b>的原子操作（内部 Lua 判断+写入），
 * 重复调用返回 false 且不覆盖已有配置——本类每次取牌前都调它，
 * 键过期后下一次访问自动按原参数重建（自愈），代价是每次多一个往返；
 * 生产高 QPS 场景应在服务启动/配置变更时初始化一次，取牌路径只 tryAcquire。
 *
 * <p><b>④ 同等或更优替代（只列同等或更好，附边界）</b>：
 * <ul>
 *   <li><b>手写令牌桶 Lua（同等，原理等价）</b>：TokenBucketRateLimiter 即此路线，
 *       无 Redisson 依赖、算法完全可控可审计；已有 Redisson 生态时本类更省维护；</li>
 *   <li><b>滑动窗口（严格匀速更优）</b>：RRateLimiter 是令牌桶语义，允许攒额度
 *       突发；要求"任意窗口严格≤限额"时 SlidingWindowRateLimiter 更合适；</li>
 *   <li><b>网关/Sentinel 集群限流（规则丰富度更优）</b>：熔断降级、热点参数、
 *       规则动态推送、控制台可视化，平台级治理更优；业务细粒度维度
 *       （每用户每拍品）Redis 限流更轻。四路线完整对照表见
 *       FixedWindowRateLimiter 类注释（本类即表中 RRateLimiter 行）。</li>
 * </ul>
 *
 * <p>═══ OVERALL 与 PER_CLIENT 的边界（选错=限流失效） ═══
 * RateType.OVERALL：所有客户端实例共享同一份额度——"全平台每秒 100 次"
 * 必须用它；RateType.PER_CLIENT：每个 RedissonClient 实例各有一份额度——
 * 多实例部署时总量=单机限额×实例数，与单机限流各自放行是同构的失效模式。
 * 本平台限流语义一律是总量控制，故固定 OVERALL。
 *
 * <p>语法机制：RRateLimiter 由 redisson.getRateLimiter(key) 取得，
 * 键由调用方拼（RedisKeyConstants.RATE + 场景 + ":" + 维度）；
 * tryAcquire() 无参=取 1 张、非阻塞、余量不足立即 false（不等待不排队）；
 * Duration.toSeconds() 转秒粒度间隔（RateIntervalUnit 支持到毫秒，
 * 本平台窗口均≥秒级，秒粒度足够）。
 */
@Component
public class RedissonRateLimiter {

    /** 唯一依赖：Redisson 客户端（限流器与锁/信号量共用同一客户端） */
    private final RedissonClient redisson;

    /** 【文章 27-16】构造器注入：final 不可变，显式可测试 */
    public RedissonRateLimiter(RedissonClient redisson) {
        this.redisson = redisson;
    }

    /**
     * 【文章 27-16】尝试获取一张通行许可（OVERALL 全实例共享）。
     *
     * <p>业务作用：与手写三路线可互换的第四路线——同一把限流键下，
     * 所有应用实例合计每 interval 时长最多 rate 次通行。
     *
     * @param key      限流键（RATE + 场景 + ":" + 维度，调用方拼好）
     * @param rate     每个间隔发放的许可数（≥1）
     * @param interval 发放间隔（秒粒度）
     * @return true=取牌成功放行；false=余量不足拒绝
     */
    public boolean tryAcquire(String key, long rate, Duration interval) {
        return tryAcquire(key, rate, interval, 1);
    }

    /**
     * 【文章 27-16】尝试获取指定数量许可（批量取牌）。
     *
     * <p>业务作用：一次请求消耗多份额度（批量操作按笔数扣牌）。
     *
     * <p>语法机制：trySetRate 幂等——已存在同配置时返回 false 不覆盖，
     * 键过期后重建即自愈；permits&gt;rate 时永远取不满，Redisson 直接返回
     * false（不会部分扣牌）。参数非法（rate&lt;1/间隔非正/permits&lt;1）
     * 前置拒绝，不进 Redis。
     *
     * @param key      限流键
     * @param rate     每个间隔发放的许可数（≥1）
     * @param interval 发放间隔（秒粒度，必须为正）
     * @param permits  本次索取许可数（≥1）
     * @return true=取牌成功；false=余量不足或参数非法
     */
    public boolean tryAcquire(String key, long rate, Duration interval, long permits) {
        // 前置校验：非法参数不进 Redis（与手写令牌桶同一纪律）
        if (rate < 1 || interval == null || interval.isZero() || interval.isNegative() || permits < 1) {
            return false;
        }
        RRateLimiter limiter = redisson.getRateLimiter(key);
        // 幂等初始化：只在不存在的时设置（内部 Lua 原子判断+写入）。
        // OVERALL=全实例共享总额度；PER_CLIENT 会让总量随实例数放大（见类注释边界）
        limiter.trySetRate(RateType.OVERALL, rate, interval.toSeconds(), RateIntervalUnit.SECONDS);
        // 非阻塞取牌：余量不足立即 false，不等待不排队（请求路径快速失败纪律）
        return limiter.tryAcquire(permits);
    }
}