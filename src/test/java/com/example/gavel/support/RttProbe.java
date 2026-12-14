package com.example.gavel.support;

import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.RedisTemplate;

import java.util.Arrays;

/**
 * 【任务30】RTT 探针：时序类断言的网络预算测量学基础。
 *
 * <p>═══ 为什么需要它（测量学根因） ═══
 * 客户端 System.nanoTime 测到的是「命令往返 + 服务端执行」，WAN 云实测
 * RTT≈101-110ms 且噪声跨度可达 57ms（证据报告 §8.6）。固定毫秒容差/固定
 * 计数下界在这种链路上必然假红：BigKey 的 10ms 容差只有噪声跨度的 1/5.7，
 * FixedWindow 的 300ms 关窗余量撑不下 burstA 4 迭代 × 2 次往返 ≈ 880ms。
 * 修法不是无脑放宽容差，而是<b>先实测当前链路的 RTT 基线与噪声跨度，
 * 再按测量学公式推算断言预算</b>——断言随环境自适应，性质不随环境漂移。
 *
 * <p>═══ 测量方法 ═══
 * PING 连发 5 次（最轻命令，服务端执行耗时可忽略，往返≈纯网络 RTT），
 * 毫秒截断后排序：中位数 samples[2] 作基线（抗单点尖峰），
 * 极差 samples[4]-samples[0] 作噪声跨度（容差必须≥它才不被抖动击穿）。
 *
 * <p>═══ 本地行为不变 ═══
 * 内嵌 Redis 亚毫秒往返截断为 0 → [0,0]，所有自适应公式退化为各自的
 * 固定 floor（10ms 容差 / 10s 期限 / 原始计数区间），默认 profile 断言
 * 强度与加固前完全一致。签名取 RedisTemplate&lt;?,?&gt;：StringRedisTemplate
 * 与 RedisTemplate&lt;String,Object&gt; 两种注入形态都能直接传入。
 */
public final class RttProbe {

    /** 【任务30】工具类禁实例化 */
    private RttProbe() {
    }

    /**
     * 【任务30】探测当前链路 RTT：返回 [中位数毫秒, 噪声跨度毫秒]。
     * PING 经 RedisCallback 走与业务命令相同的连接与序列化通道，
     * 测得的往返即业务命令的真实网络预算（含连接池取还连接开销）。
     */
    public static long[] probeMillis(RedisTemplate<?, ?> redis) {
        long[] samples = new long[5];
        for (int i = 0; i < 5; i++) {
            long start = System.nanoTime();
            redis.execute((RedisCallback<String>) RedisConnection::ping);
            samples[i] = (System.nanoTime() - start) / 1_000_000L;
        }
        Arrays.sort(samples);
        return new long[]{samples[2], samples[4] - samples[0]};
    }
}