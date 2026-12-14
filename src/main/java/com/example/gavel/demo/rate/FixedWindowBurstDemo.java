package com.example.gavel.demo.rate;

import com.example.gavel.ratelimit.FixedWindowRateLimiter;
import com.example.gavel.ratelimit.SlidingWindowRateLimiter;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * 【文章 27-16】反例 Demo：固定窗口临界双倍突发——跨窗口边界 0.6 秒内放行 2 倍限额。
 * （演进对照：SlidingWindowRateLimiter 同时间线最多放行限额+1，临界漏洞从定义上消失）
 *
 * <p>═══ 类头四问 ═══
 *
 * <p><b>① 为什么用它（不用会怎样）</b>：本类是<b>刻意保留的反例实测</b>。
 * 固定窗口限流的计数格子按"首次请求时刻+窗口时长"切分，两个相邻窗口各自
 * 合法，但贴着边界打请求可以在极短时间内通过 2 倍限额：限额 5/2 秒时，
 * 第 1 窗末尾 0.3 秒来 5 个、第 2 窗开头 0.3 秒再来 5 个——跨窗 0.6 秒
 * 实际放行 10 个。防刷价脚本只要贴着窗口边界打，固定窗口的"频率保护"
 * 就被合法地打穿。本 Demo 用确定性时间线把 10 vs ≤6 量化出来，
 * 与滑动窗口同时间线对照，读者一眼看懂临界问题不是理论而是实测。
 *
 * <p><b>② 利用 Redis 的什么性质</b>：
 * <ul>
 *   <li><b>TTL 自动关窗</b>（固定窗口的病灶来源）：计数键到期删除、
 *       下个请求重新开窗——窗口边界是"键的生死时刻"，边界两侧计数互不相认；</li>
 *   <li><b>ZSet 按分数裁剪</b>（滑动窗口的正例性质）：以"当前时刻往回看
 *       一个窗口"计数，窗口随请求时刻连续滑动，不存在互不相认的格子边界；</li>
 *   <li><b>EVAL 脚本原子性</b>（两路线共用）：计数+判断+写入一个命令，
 *       突发请求串行判定，放行数精确可断言。</li>
 * </ul>
 *
 * <p><b>③ 怎么实现（确定性时间线，限额 5/窗口 2 秒）</b>：
 * <pre>
 * t0        opener：两路线各放行 1（固定窗 count=1 并设 2s TTL；滑动窗记 t0 成员）
 * t0+1700   burst A 4 次：仍在第 1 窗内（count 2→5 全过；滑动窗成员 5 个全过）
 * t0+2000   固定窗计数键 TTL 到期删除（滑动窗无"关窗"概念，成员按时刻裁剪）
 * t0+2300   burst B 5 次：固定窗新键 count 1→5 全过（总 10）；
 *           滑动窗此刻往回看 2s：opener(t0) 已出窗，burst A(t0+1700) 4 个仍在窗内，
 *           只剩 1 个名额→B 仅第 1 次过（总 6）
 * </pre>
 * sleepUntil 用绝对时刻对齐（相对 sleep 累计会漂移），边界留 300ms 余量防调度抖动。
 *
 * <p><b>④ 同等或更优替代（只列同等或更好，附边界）</b>：
 * <ul>
 *   <li><b>滑动窗口（精度更优，正例）</b>：任意连续窗口严格≤限额，
 *       代价 O(limit) 成员内存——SlidingWindowRateLimiter；</li>
 *   <li><b>令牌桶（突发友好更优）</b>：允许攒额度应对合理突发、长期速率受控，
 *       语义上"突发"是受控的而非漏洞——TokenBucketRateLimiter；</li>
 *   <li><b>网关/Sentinel 集群限流（规则丰富度更优）</b>：平台级治理更完备；
 *       业务细粒度维度 Redis 手写更轻。四路线对照表见 FixedWindowRateLimiter。</li>
 * </ul>
 *
 * <p>语法机制：Duration.ofSeconds(2) 窗口——固定窗口 EXPIRE 秒粒度正好；
 * 滑动窗口毫秒精度（toMillis）同值传入，两路线窗口时长严格一致才可比。
 * InterruptedException 上抛由测试处理（演示编排被中断属测试环境异常）。
 */
@Component
public class FixedWindowBurstDemo {

    /** 窗口限额：5 次——临界突发的理论上限是 2×5=10 */
    private static final long LIMIT = 5;

    /** 窗口时长：2 秒——给时间线留足毫秒级编排余量 */
    private static final Duration WINDOW = Duration.ofSeconds(2);

    /** burst A 时刻偏移：t0+1700ms，第 1 窗末尾（距关窗 300ms 余量） */
    private static final long BURST_A_OFFSET_MILLIS = 1700;

    /** burst B 时刻偏移：t0+2300ms，第 2 窗开头（距开窗 300ms 余量） */
    private static final long BURST_B_OFFSET_MILLIS = 2300;

    /** 固定窗口限流器：反例路线（临界双倍突发病灶） */
    private final FixedWindowRateLimiter fixedWindowRateLimiter;

    /** 滑动窗口限流器：正例对照（同时间线严格限额） */
    private final SlidingWindowRateLimiter slidingWindowRateLimiter;

    /** 【文章 27-16】构造器注入：双依赖 final 不可变 */
    public FixedWindowBurstDemo(FixedWindowRateLimiter fixedWindowRateLimiter,
                                SlidingWindowRateLimiter slidingWindowRateLimiter) {
        this.fixedWindowRateLimiter = fixedWindowRateLimiter;
        this.slidingWindowRateLimiter = slidingWindowRateLimiter;
    }

    /**
     * 【文章 27-16】实测结果：同一时间线两路线的放行总数。
     * fixedAllowed=10（2 倍限额，临界漏洞实证）；
     * slidingAllowed≤6（限额+1，任意窗口严格受控实证）。
     */
    public static class Outcome {

        /** 固定窗口放行总数（opener+burstA+burstB 中通过的次数） */
        private final int fixedAllowed;

        /** 滑动窗口放行总数（同时间线） */
        private final int slidingAllowed;

        /** 【文章 27-16】全参构造：事实一次给齐，只读 */
        public Outcome(int fixedAllowed, int slidingAllowed) {
            this.fixedAllowed = fixedAllowed;
            this.slidingAllowed = slidingAllowed;
        }

        /** 【文章 27-16】固定窗口放行数访问器（断言==10） */
        public int getFixedAllowed() {
            return fixedAllowed;
        }

        /** 【文章 27-16】滑动窗口放行数访问器（断言≤6 且≥5） */
        public int getSlidingAllowed() {
            return slidingAllowed;
        }
    }

    /**
     * 【文章 27-16】反例主方法：按确定性时间线对两路线打同样的请求序列。
     *
     * <p>业务作用（反例演示）：模拟防刷价脚本贴窗口边界打请求——
     * 固定窗口放行 10 个（2 倍限额），滑动窗口最多 6 个。请求序列完全相同，
     * 差异只来自计数模型，对照结论无可辩驳。
     *
     * <p>语法机制：t0 取 System.currentTimeMillis 后所有burst用 sleepUntil
     * 绝对时刻对齐——若用相对 sleep(1700)+sleep(600)，每次调用的执行耗时
     * 会累计漂移，burst B 可能漂回第 1 窗内导致演示失真。两路线在同一个
     * 循环里交替调用（时刻几乎相同），保证时间线公平。
     *
     * @param fixedKey   固定窗口计数键（测试用 TestKeyCleanup 前缀键）
     * @param slidingKey 滑动窗口 ZSet 键（同前缀，独立键互不污染）
     * @return 两路线放行总数（测试断言 fixed==10、sliding≤6）
     * @throws InterruptedException 时间线等待被中断（上抛由测试处理）
     */
    public Outcome demonstrate(String fixedKey, String slidingKey) throws InterruptedException {
        long t0 = System.currentTimeMillis();
        // opener：两路线各记第 1 次。固定窗此刻设 2s TTL（t0+2000 关窗）
        int fixedAllowed = fixedWindowRateLimiter.tryAcquire(fixedKey, LIMIT, WINDOW) ? 1 : 0;
        int slidingAllowed = slidingWindowRateLimiter.tryAcquire(slidingKey, LIMIT, WINDOW) ? 1 : 0;

        // burst A：t0+1700，第 1 窗末尾 4 次——固定窗 count 2→5 全过；
        // 滑动窗窗口内成员 1→5 全过（此刻往回看 2s 只有 opener+burstA）
        sleepUntil(t0 + BURST_A_OFFSET_MILLIS);
        for (int i = 0; i < 4; i++) {
            if (fixedWindowRateLimiter.tryAcquire(fixedKey, LIMIT, WINDOW)) {
                fixedAllowed++;
            }
            if (slidingWindowRateLimiter.tryAcquire(slidingKey, LIMIT, WINDOW)) {
                slidingAllowed++;
            }
        }

        // burst B：t0+2300，固定窗已关窗重开（新键 count 1→5 全过，总 10）；
        // 滑动窗往回看 2s：opener(t0) 出窗、burstA(t0+1700) 4 个在窗内，
        // 只剩 1 名额→仅第 1 次过（总 6）。拒绝不留痕，后续 4 次不占名额
        sleepUntil(t0 + BURST_B_OFFSET_MILLIS);
        for (int i = 0; i < 5; i++) {
            if (fixedWindowRateLimiter.tryAcquire(fixedKey, LIMIT, WINDOW)) {
                fixedAllowed++;
            }
            if (slidingWindowRateLimiter.tryAcquire(slidingKey, LIMIT, WINDOW)) {
                slidingAllowed++;
            }
        }
        return new Outcome(fixedAllowed, slidingAllowed);
    }

    /**
     * 【文章 27-16】睡到绝对时刻：目标时刻已过则不睡（防负数 sleep 抛异常）。
     * 绝对时刻对齐是时间线确定性的关键——相对 sleep 会累计执行耗时漂移。
     */
    private static void sleepUntil(long epochMillis) throws InterruptedException {
        long wait = epochMillis - System.currentTimeMillis();
        if (wait > 0) {
            Thread.sleep(wait);
        }
    }
}