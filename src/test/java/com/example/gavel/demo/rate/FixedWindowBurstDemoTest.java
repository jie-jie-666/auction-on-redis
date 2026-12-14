package com.example.gavel.demo.rate;

import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.RttProbe;
import com.example.gavel.support.TestKeyCleanup;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【文章 27-16】【复杂】FixedWindowBurstDemo 镜像测试：固定窗口临界双倍突发 vs 滑动窗口严格限额。
 *
 * <p>验证什么（与反例主代码的确定性时间线一一对应，限额 5/窗口 2s）：
 * <ol>
 *   <li>固定窗口临界漏洞：opener(t0)+burstA(t0+1700,4次)+burstB(t0+2300,5次)
 *       本地总数∈[9,10]——跨窗 0.6 秒实际通过近 2 倍限额，贴边界打请求
 *       就能合法打穿"频率保护"；云高 RTT 下 burstA 尾部漂过 t0+2000
 *       关窗时刻进第 2 窗占名额，总数按漂移模型递减（漏洞性质不变）；</li>
 *   <li>滑动窗口同时间线：本地总数∈[5,6]——opener+burstA 5 个必过，burstB
 *       时刻往回看 2s 只剩 1 个名额；高 RTT 下 burstA 成员逐个出窗腾名额，
 *       放行数按出窗模型递增（任意连续 2s 内仍严格≤5，拒绝不留痕）。</li>
 * </ol>
 *
 * <p>★断言口径（任务30 测量学加固）：固定区间 [9,10]/[5,6] 只在亚毫秒
 * RTT 下成立——云 RTT≈110ms 时 burstA 4 迭代×2 次往返≈880ms 远超 300ms
 * 关窗余量，后 2 迭代恒漂入第 2 窗，fixed 恒 8（3/3 轮同败，证据 §8.6）。
 * 改为 RTT 自适应：探针实测 RTT 后按主代码时间线逐迭代仿真两路线计数，
 * 在 [0, 实测+跨度+30ms] 包络上取 min/max 再±1 调度抖动余量作断言区间
 * ——模型精确到每次请求时刻（含高 RTT 下滑动窗的级联出窗），区间随
 * 链路自适应，本地退化为原 [9,10]/[5,6] 强度不变。
 *
 * <p>隔离纪律：两路线独立键（TestKeyCleanup 前缀），互不污染；
 * 时间线由主代码 sleepUntil 绝对时刻对齐（边界留 300ms 余量防调度抖动），
 * 测试只断言终态计数，不重复编排时间。整个演示约 2.3s（高 RTT 下顺延）。
 *
 * <p>【复杂】复杂点：①测量学/RTT 包络逐迭代仿真（修复类，任务30，
 * 既有★断言口径段与★测量学根因段保留）——固定区间 [9,10]/[5,6] 只在
 * 亚毫秒 RTT 下成立，云 RTT≈110ms 时 burstA 后 2 迭代恒漂入第 2 窗，
 * fixed 恒 8（3/3 轮同败）；simulateAtRtt 按主代码时间线逐迭代仿真两路线
 * 计数（精确到每次请求时刻，含高 RTT 下滑动窗级联出窗），在
 * [0, 实测中位+跨度+30ms] 包络上取 min/max 再±1 调度抖动余量作断言区间，
 * 本地退化为原 [9,10]/[5,6] 强度不变；②跨版本/跨链路语义——极高 RTT
 * （≥200ms）下突发被往返耗时天然摊平到窗口外，两路线收敛同值，临界
 * 漏洞演示前提消失，sliding&lt;fixed 仅在模型预测分离时断言，否则只断言
 * sliding≤fixed；③时间线由主代码 sleepUntil 绝对时刻对齐（边界留 300ms
 * 余量防调度抖动），测试只断言终态计数不重复编排时间。读者需注意：
 * 仿真模型常量同步自主代码（主代码冻结），模型漂移即断言失真；
 * 漏洞性质（跨窗双倍突发）不随 RTT 漂移消失，只是计数按漂移模型递减。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：固定窗口临界双倍突发漏洞与滑动窗口严格限额对照，
 *       对应限流算法的窗口语义：同一时间线（opener+burstA 4 次+burstB
 *       5 次，限额 5/窗口 2s）固定窗口跨窗 0.6s 通过近 2 倍限额；滑动
 *       窗口任意连续 2s 内严格≤5（拒绝不留痕）。</li>
 *   <li><b>②怎么测</b>：真实 Redis + 容器 demo；RttProbe 实测 [中位, 跨度]；
 *       simulateAtRtt 在 RTT 包络上逐毫秒仿真取 min/max ±1 作断言区间；
 *       两路线独立键（TestKeyCleanup 前缀）互不污染；模型预测分离时
 *       额外断言 sliding&lt;fixed，否则 sliding≤fixed；@AfterAll 定向
 *       SCAN+UNLINK（计数键/ZSet 键同前缀）；超时预算基类继承。</li>
 *   <li><b>③为什么可以这样测</b>：逐迭代仿真把"请求时刻漂移"从不可控
 *       噪声变成可计算模型（每迭代两次串行往返≈2×RTT，关窗/出窗判定
 *       与主代码一一对应），包络+±1 覆盖演示期间链路波动与边界调度
 *       抖动——是测量学预算非掩盖（本地退化为原强口径）；云首跑假红
 *       属 flaky D 类（云延迟）非生产缺陷，修测量不修绿不碰冻结主代码；
 *       极高 RTT 下性质断言降级为不反超是诚实口径（演示前提消失时
 *       不强断言分离）。</li>
 * </ul>
 */
class FixedWindowBurstDemoTest extends AbstractEmbeddedRedisTest {

    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    /** 反例主角：同一时间线对固定/滑动两路线打相同请求序列 */
    private final FixedWindowBurstDemo demo;

    /** RTT 探针用模板：时序断言的网络预算测量（任务30） */
    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 27-16】构造器注入：显式 @Autowired（测试构造器默认不自动装配） */
    @Autowired
    FixedWindowBurstDemoTest(FixedWindowBurstDemo demo, StringRedisTemplate stringRedisTemplate) {
        this.demo = demo;
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 27-16】临界双倍突发实证：固定窗口近 2×限额，滑动窗口严格受控。
     *
     * <p>语法点：固定窗口的格子按"首次请求时刻+窗口时长"切分，TTL 到期关窗、
     * 下个请求重新开窗——边界两侧计数互不相认，burstA（第 1 窗末尾 5 个）
     * 与 burstB（第 2 窗开头 5 个）各自合法，合计 10 个挤在 0.6s 内通过。
     *
     * <p>★测量学根因与自适应模型（云 RTT≈110ms 下 fixed 恒 8 的推导，
     * 证据 §8.6）：每迭代 fixed+sliding 两次串行往返≈2×RTT，burstA 第 i
     * 迭代的 fixed 请求时刻≈1700+i×2×RTT；i×2×RTT&gt;300 即漂过 t0+2000
     * 关窗时刻进第 2 窗占名额。RTT=110 时 i=2,3 漂移（drifted=2）：第 1 窗
     * 只过 opener+burstA 前 2 迭代=3，第 2 窗 2 漂移+5 burstB 共 7 请求争
     * 5 名额过 5，总 8——固定下界 9 必假红。滑动侧同理：burstB 实际开始
     * 时刻=max(2300, 1700+8×RTT)，burstA 成员逐个出窗腾名额，高 RTT 下
     * 甚至级联（早期 burstB 成员自己也出窗），固定上界 6 同样必破。
     * 故用 {@link #simulateAtRtt} 逐迭代仿真两路线（精确到每次请求时刻），
     * 在 RTT∈[0, 实测中位+噪声跨度+30ms] 包络上取 min/max 再±1 调度抖动
     * 余量——覆盖演示期间 RTT 波动，断言区间随链路自适应。
     * 本地 RTT≈0 包络退化为 [9,10]/[5,6]，原强度不变。
     *
     * <p>性质断言：sliding&lt;fixed 仅在模型预测分离时断言——极高 RTT
     * （≥200ms，云实测上限的近 2 倍）下突发被往返耗时天然摊平到窗口外，
     * 两路线收敛同值，临界漏洞演示前提消失，此时只断言 sliding≤fixed。
     */
    @Test
    void fixedWindowAllowsDoubleBurstWhileSlidingStaysCapped() throws InterruptedException {
        String fixedKey = CLEANUP.keyPrefix() + "burst:fixed";
        String slidingKey = CLEANUP.keyPrefix() + "burst:sliding";

        // RTT 探针：[中位基线, 噪声跨度]；包络上界=中位+跨度+30ms 调度余量，
        // 覆盖演示期间链路波动（云实测 40-110ms，包络宽度近 2 倍余量）
        long[] rtt = RttProbe.probeMillis(stringRedisTemplate);
        long rttHi = rtt[0] + rtt[1] + 30;
        int fixedLower = Integer.MAX_VALUE;
        int fixedUpper = 0;
        int slidingLower = Integer.MAX_VALUE;
        int slidingUpper = 0;
        for (long r = 0; r <= rttHi; r++) {
            int[] sim = simulateAtRtt(r);
            fixedLower = Math.min(fixedLower, sim[0]);
            fixedUpper = Math.max(fixedUpper, sim[0]);
            slidingLower = Math.min(slidingLower, sim[1]);
            slidingUpper = Math.max(slidingUpper, sim[1]);
        }
        // ±1 吸收关窗/出窗边界上的调度抖动（请求恰落在 2000ms 边界两侧）
        fixedLower = Math.max(5, fixedLower - 1);
        slidingUpper = slidingUpper + 1;

        FixedWindowBurstDemo.Outcome outcome = demo.demonstrate(fixedKey, slidingKey);

        assertThat(outcome.getFixedAllowed())
                .as("固定窗口临界漏洞：放行总数∈[%d,%d]（RTT 包络仿真，本地 [9,10] 近 2 倍限额；高 RTT 漂移递减但漏洞性质不变）",
                        fixedLower, fixedUpper)
                .isBetween(fixedLower, fixedUpper);
        assertThat(outcome.getSlidingAllowed())
                .as("滑动窗口同时间线：放行总数∈[%d,%d]（RTT 包络仿真，任意连续 2s 内严格≤5）",
                        Math.max(5, slidingLower - 1), slidingUpper)
                .isBetween(Math.max(5, slidingLower - 1), slidingUpper);
        int[] atMeasured = simulateAtRtt(rtt[0]);
        if (atMeasured[1] < atMeasured[0]) {
            assertThat(outcome.getSlidingAllowed())
                    .as("模型预测分离时：滑动窗口放行数必须严格小于固定窗口（临界漏洞从定义上消失）")
                    .isLessThan(outcome.getFixedAllowed());
        } else {
            // 极高 RTT 下突发被往返耗时摊平到窗口外，两路线收敛——只断言不反超
            assertThat(outcome.getSlidingAllowed())
                    .as("极高 RTT 突发摊平：滑动窗口放行数不得反超固定窗口")
                    .isLessThanOrEqualTo(outcome.getFixedAllowed());
        }
    }

    /**
     * 【任务30】按给定 RTT 逐迭代仿真主代码时间线，返回 [fixedAllowed, slidingAllowed]。
     *
     * <p>模型与主代码一一对应（常量同步自 FixedWindowBurstDemo，主代码冻结）：
     * opener 在 t≈0 两路线各记 1；burstA 从 1700ms 起 4 迭代、burstB 从
     * max(2300, burstA 结束) 起 5 迭代，每迭代 fixed+sliding 两次串行往返
     * ≈2×rtt，请求时刻≈迭代起点（服务端在往返前半段处理命令）。
     * 固定窗：t0+2000 关窗，计数重置；滑动窗：每次请求前裁剪 2000ms 之前
     * 的已放行成员，窗内&lt;5 才放行（拒绝不留痕）。逐请求时刻仿真天然
     * 覆盖高 RTT 下的漂移与级联出窗，无需分段近似公式。
     */
    private static int[] simulateAtRtt(long rtt) {
        long step = 2 * rtt;
        int fixed = 1;
        int sliding = 1;
        long windowClose = 2000;
        int fixedCount = 1;
        List<Long> slidingMembers = new ArrayList<>();
        slidingMembers.add(0L);
        long t = 1700;
        for (int i = 0; i < 4; i++, t += step) {
            if (t >= windowClose) {
                fixedCount = 0;
                windowClose = t + 2000;
            }
            if (fixedCount < 5) {
                fixedCount++;
                fixed++;
            }
            while (!slidingMembers.isEmpty() && t - slidingMembers.get(0) >= 2000) {
                slidingMembers.remove(0);
            }
            if (slidingMembers.size() < 5) {
                slidingMembers.add(t);
                sliding++;
            }
        }
        t = Math.max(2300, t);
        for (int i = 0; i < 5; i++, t += step) {
            if (t >= windowClose) {
                fixedCount = 0;
                windowClose = t + 2000;
            }
            if (fixedCount < 5) {
                fixedCount++;
                fixed++;
            }
            while (!slidingMembers.isEmpty() && t - slidingMembers.get(0) >= 2000) {
                slidingMembers.remove(0);
            }
            if (slidingMembers.size() < 5) {
                slidingMembers.add(t);
                sliding++;
            }
        }
        return new int[]{fixed, sliding};
    }

    /** 【文章 27-16】类级清场：SCAN 本 runId 前缀 + UNLINK 批删（计数键/ZSet 键同前缀） */
    @AfterAll
    static void cleanupKeys() {
        CLEANUP.cleanup();
    }
}