# 深入理解flaky测试根因与加固——为什么容忍窗口不是掩盖失败

> **工程声明**：本文所有代码与实测记录来自演示工程「落槌拍卖行」（gavel-auction）——
> 一个围绕拍卖场景组织的 Redis 特性演示工程。文中输出逐字引自真实云端验证日志（已脱敏），
> 不虚构任何数字。
>
> **技术基线（版本双标注）**：云侧 Redis **8.2.13**（Linux 6.8.0-147-generic x86_64，
> 经 SSH 隧道回环访问）；本地内嵌 Redis **5.0.14.1**（Windows 构建，与测试内嵌同一二进制）。
> 凡涉及版本能力的结论，均按这两个版本分别标注，不混为一谈。
>
> **诚实声明**：本文如实披露两项非阻塞保留（退出瞬时 1 个瞬态 latch 键约 120s 自然过期、
> 零手工 UNLINK 实质达成；窗内时段未直接验证，不可宣称「含窗内任意时段已验证」），
> 并如实标注一处推论改判（WAN 稳定基线劣化非定时器窗所致，早前「确定性真实缺陷」推论
> 据窗外新证据诚实修正，原报告原文保留）。详见第七章。
>
> **分工互引**：测试工程体系（内嵌设施、版本守卫、清理纪律）见**第 32 篇**；
> 生产隔离纪律（db15、runId 前缀、退出钩子、卫生闭环）见**第 33 篇**。
> 本文聚焦第三条主线：**flaky 测试的根因判别与测量学加固**，以及一个必须讲清的问题——
> **放宽容忍窗口，为什么不是掩盖失败**。三篇互引分工，不重复展开。

## 本文讲什么

一个测试在本地绿、在云上偶发红；同一份代码，这一轮绿、下一轮红。这就是 **flaky**（不稳定）
测试。面对 flaky，最诱人的「修法」是把断言放宽、把超时拉长、把失败忽略——让红色消失。
但红色消失不等于问题消失。本文用「落槌拍卖行」云端七轮复跑的完整实录，讲清四件事：

1. **怎么判别** flaky 的三类根因：真实缺陷、环境噪声、测试设计脆弱（第一章）；
2. **为什么**客户端计时在 WAN 链路上根本测不准服务端耗时——测量学根因（第二章）；
3. **怎么加固**：把断言预算建立在实测 RTT 之上，而不是拍脑袋的固定毫秒（第三章）；
4. **为什么容忍 ≠ 掩盖**：六道防线确保「修的是测量方法，不是生产逻辑」（第四章）。

随后回答两个读者最关心的问题：**测的到底是什么功能**（第五章覆盖矩阵）、
**为什么可以这样测**（第六章真实环境与诚实守卫）。第七章给出云端七轮复跑全记录与两项
非阻塞保留的如实披露；第八章是反模式速查与自检清单。

由浅入深，初学者可读：每个结论都先给「现象」，再给「根因」，最后给「可复现的修法与实证」。

## 一、flaky 三类根因判别：真实缺陷 / 环境噪声 / 测试设计脆弱

### 1.1 先分清「没跑」与「跑挂了」

判别 flaky 的第一步，不是急着改断言，而是先看清红色的**性质**。JUnit 报告里有三种状态：
**passed**（跑了且通过）、**failed/error**（跑了且挂了）、**skipped**（根本没跑）。
版本守卫（第六章）会让低版本环境上用到新命令的测试**诚实 skip**——那不是失败，是「环境不满足，
不跑」。把 skipped 误读成 failed，或者把 failed 用 skip 掩盖，都是判别的大忌。本文讨论的 flaky，
专指**同一份代码、同一个环境，跨轮次时红时绿**的 failed/error。

### 1.2 三类根因，三种修法

flaky 的根因可以收敛成三类，**修法截然不同，绝不能混用**：

| 根因类别 | 典型表现 | 正确修法 | 错误修法 |
|---|---|---|---|
| **真实缺陷** | 生产代码/测试支撑代码确有 bug，跨轮稳定复现 | **修代码** | 放宽容差让它绿 |
| **环境噪声** | WAN RTT 抖动、命令超时预算不足、定时器抢占 CPU | 隔离噪声/固化预算/自适应 | 无脑重试到绿 |
| **测试设计脆弱** | 断言太紧、测量方法错、非 hermetic（依赖共享键空间） | **修测试的测量方法** | 改生产逻辑迁就测试 |

关键纪律：**真实缺陷必须修代码，绝不靠放宽断言「碰绿」**；环境噪声与设计脆弱则修测试侧，
**不碰生产逻辑**。第四章会论证为什么后两者「修测试」不是掩盖失败。

### 1.3 判别实录：云首跑 25 失败的收敛

「落槌拍卖行」首次云上全量（默认命令超时 5s）跑出 **513 tests / 19 Failures / 6 Errors**。
这 25 个失败并非同一类根因，逐一判别后分成四组：

- **A 类·真实缺陷（命令被禁）**：云实例禁用 `KEYS`，而缓存批处理策略走了 `BatchStrategy.keys`，
  触发命令级报错。修法：改 `BatchStrategies.scan(100)` 渐进遍历——**修代码**，2 项转绿。
- **B 类·真实缺陷（测试支撑口令污染）**：内嵌扩展起的是**无口令**实例，但口令解析回退到
  环境变量拿到了云口令，导致 `AUTH` 报「Client sent AUTH, but no password is set」。
  修法：把口令属性**钉死为空串**（而非 clearProperty 回退）——**修测试支撑代码**，4 项转绿。
- **C 类·真实缺陷（Lua 跨版本语义 + 守卫首跑）**：Lua 沙箱 PRNG 未固定种子、readonly-table、
  危险库等跨版本语义差异，以及 6 个版本守卫首跑暴露的返回类型/空值处理问题。修法：固定
  `math.randomseed(42)` + 性质断言 + 显式 Output 类型——**修代码/修测试**，10 项转绿。
- **D 类·环境噪声 + 设计脆弱（云延迟）**：9 项与 WAN 延迟相关——并发丢失更新、TTL 区间断言、
  BigKey 的 DEL/UNLINK 计时、自旋计数、固定窗口临界突发、批量 SET 超 5s 等。这一组**不是**
  生产缺陷，需进一步鉴别（第二、三章）。

首批修复后第 1 轮复跑（仍默认 5s），25 失败收敛到 5 个。聚合原文如下：

```text
# Round-1 full-suite surefire aggregate (cloud Redis 8.2.13, default timeout 5s).
# Source: cloud-rerun-fix28-excerpt.log L30-34, verbatim.
[INFO] Results:
[ERROR] Tests run: 513, Failures: 2, Errors: 3, Skipped: 0
[INFO] BUILD FAILURE
[INFO] Total time:  09:37 min
[INFO] Finished at: 2026-12-14T06:08:00+08:00
```

剩下的 5 个里，有 3 个是 BigKey 的 **5s 命令超时**（4MB 级 HMSET 在 WAN 上确定性超 5s），
堆栈逐字如下——注意 `Command timed out after 5 second(s)`，这是**预算不足**，不是功能错误：

```text
# Round-1 QueryTimeout stack for BigKeyDemoTest.unlinkIsNoSlowerThanDelForBigHash.
# Source: r1-failure-summary.txt L19-26, verbatim. Default command timeout was 5s.
[ERROR] com.example.gavel.demo.cache.BigKeyDemoTest.unlinkIsNoSlowerThanDelForBigHash -- Time elapsed: 5.077 s <<< ERROR!
org.springframework.dao.QueryTimeoutException: Redis command timed out
  at LettuceExceptionConverter.convert(LettuceExceptionConverter.java:68)
  ...
  at com.example.gavel.demo.cache.BigKeyDemoTest.unlinkIsNoSlowerThanDelForBigHash(BigKeyDemoTest.java:116)
Caused by: io.lettuce.core.RedisCommandTimeoutException: Command timed out after 5 second(s)
  at io.lettuce.core.internal.ExceptionFactory.createTimeoutException(ExceptionFactory.java:63)
  at io.lettuce.core.internal.Futures.awaitOrCancel(Futures.java:233)
```

把命令超时预算从 5s 固化到 30s 后（第三章），BigKey 超时类转绿。但第 2/3 轮仍剩 **2 个残留**，
且都在「云定时器窗」内复现。它们的失败原文是判别设计脆弱的关键证据：

```text
# Round-3 residual surefire failures (env timeout=30s, in-window).
# Source: cloud-rerun-fix28-excerpt.log. Chinese .as() description line (L82) omitted;
# all other lines verbatim.
--- com.example.gavel.demo.rate.FixedWindowBurstDemoTest.txt ---
Tests run: 1, Failures: 1, Errors: 0, Skipped: 0
fixedWindowAllowsDoubleBurstWhileSlidingStaysCapped -- Time elapsed: 3.698 s <<< FAILURE!
java.lang.AssertionError:
Expecting actual: 8 to be between: [9, 10]
  at FixedWindowBurstDemoTest.fixedWindowAllowsDoubleBurstWhileSlidingStaysCapped(FixedWindowBurstDemoTest.java:66)
--- com.example.gavel.demo.structure.Redis60DemoTest.txt ---
Tests run: 2, Failures: 1, Errors: 0, Skipped: 0
scanByTypeFiltersServerSideAcrossFullCursorLoop -- Time elapsed: 0.560 s <<< FAILURE!
java.lang.AssertionError:
Expecting ArrayList: ["{gavel:bloom:lot}:config", "gavel:test:74e0d39e-...:scan:hashA"]
to contain: ["gavel:test:74e0d39e-...:scan:hashA", "gavel:test:74e0d39e-...:scan:hashB"]
but could not find the following element(s): ["gavel:test:74e0d39e-...:scan:hashB"]
  at Redis60DemoTest.scanByTypeFiltersServerSideAcrossFullCursorLoop(Redis60DemoTest.java:114)
```

读这两段：FixedWindow 断言「放行总数 ∈ [9,10]」，实测恒为 **8**；Redis60 断言「找到 hashA+hashB」，
实测**漏了 hashB**。两者都不是「生产功能坏了」——限流器照样限流、SCAN 照样过滤——而是
**测试的断言预算/测量方法**在 WAN 条件下站不住。这正是第三类根因。

### 1.4 判别决策树

面对一个 flaky，按以下顺序问四个问题，就能把它归到正确的类别：

1. **单类单跑还红吗？** 把嫌疑类单独跑（隔离其它类的键空间 churn）。若单跑绿、合跑红，
   多半是**共享资源干扰**（设计脆弱/环境噪声），而非该类自身缺陷。
2. **静键空间还红吗？** 跑前把 db15 清零再跑。若清零后绿，说明依赖了**跨轮残留键**（非 hermetic）。
3. **换个时段还红吗？** 避开可疑定时器窗复跑。若窗外绿、窗内红，是**时段条件性 flaky**；
   若窗外窗内都红，才考虑确定性缺陷。
4. **跨轮一致吗？** 同一断言这一轮红、下一轮绿，是 flaky 特征；跨轮稳定同值红，才可能是确定性缺陷。

「落槌拍卖行」用这套决策树做了六个定向实验（第七章详述），最终把窗内 2 残留改判为
**条件性 flaky + 客观测试设计脆弱**，而非早前推断的「确定性真实缺陷」——并据此修测试测量方法，
**没有改任何生产逻辑**。这就是三类根因判别的价值：它决定了你该修代码、修环境，还是修测试。

## 二、测量学根因：客户端计时测到的根本不是服务端耗时

### 2.1 nanoTime 到底测到了什么

先看被测量的主体。BigKey 演示构造两个等大的 Hash（2 万字段 × 200 字符 ≈ 4MB/键），
分别用 DEL 与 UNLINK 删除并计时。主代码（冻结契约，不改）逐字如下：

```java
    public long[] compareDelVsUnlink(String delKey, String unlinkKey) {
        Map<String, String> big = new HashMap<>();
        String padding = "x".repeat(200);
        for (int i = 0; i < 20_000; i++) {
            big.put("field:" + i, padding);
        }
        stringRedisTemplate.opsForHash().putAll(delKey, big);
        stringRedisTemplate.opsForHash().putAll(unlinkKey, big);

        long start = System.nanoTime();
        stringRedisTemplate.delete(delKey);
        long delNanos = System.nanoTime() - start;

        start = System.nanoTime();
        stringRedisTemplate.unlink(unlinkKey);
        long unlinkNanos = System.nanoTime() - start;

        return new long[]{delNanos, unlinkNanos};
    }
```

注意计时方式：`System.nanoTime()` 在客户端包住 `delete`/`unlink` 调用。它测到的是：

\[
T_{客户端} = T_{网络往返} + T_{服务端执行} + T_{序列化/连接池开销}
\]

在本地内嵌（5.0.14.1）上，网络往返 ≈ 0，客户端计时近似等于服务端执行耗时，DEL 与 UNLINK
的差异清晰可见。但在云 WAN 链路上，**网络往返成了主导项**：实测 PING RTT 基线 ≈ 101ms，
噪声跨度可达 57ms。而 DEL（同步释放 4MB）与 UNLINK（O(1) 摘链）的**服务端真实差是微秒–毫秒级**。
用一个跨度 57ms 的噪声背景，去分辨一个微秒–毫秒级的信号——这就是测量学根因。

### 2.2 铁证：minDel 竟低于 PING 基线

第 4 轮（窗外、env 30s）BigKey 性能断言失败，原文逐字：

```text
# Round-4 (out-of-window) BigKey performance assertion failure, env timeout=30s.
# Source: cloud-rerun-fix28-excerpt.log L153/L155. Chinese .as() line (L154) omitted.
# minUnlink=132276100ns vs minDel+10ms=85399400ns -> exceeded by 46.877ms.
[ERROR]   BigKeyDemoTest.unlinkIsNoSlowerThanDelForBigHash:127
# (Chinese assertion description line omitted)
          Expecting actual: 132276100L to be less than or equal to: 85399400L
```

换算：`minUnlink = 132.276ms`，`minDel + 10ms = 85.399ms`，超出 **46.877ms**。
但真正的铁证藏在另一个数字里：**minDel = 75.399ms，竟低于窗外 PING RTT 基线 min = 101ms**。

PING 是最轻的命令，服务端执行耗时可忽略，其往返 ≈ 纯网络 RTT。DEL 含同步释放，
服务端耗时只会比 PING 更长——**它的客户端计时怎么可能低于纯网络基线？** 唯一解释：
那次 DEL 测量恰好赶上了一次异常快的往返，噪声把信号淹没了。这直接证明**测量方差远大于
待测信号**，固定 10ms 容差比的不是「DEL 与 UNLINK 谁快」，而是「两次噪声谁大」。

### 2.3 窗内窗外 RTT 几乎相同：劣化是稳定基线

这个噪声是定时器窗造成的吗？对照窗内与窗外的 PING×10 实测：

```text
# WAN PING RTT: in-window vs out-of-window. Nearly identical -> stable baseline
# degradation, NOT caused by the cloud timer window. Sources verbatim:
# in-window DIAG (cloud-diag-rerun.log L3):
PING_RTT_MS min=103 med=110 max=118 all=103,107,108,109,110,111,112,114,117,118
# out-of-window DIAG (cloud-r4-pre.log L23, round-4 precheck 07:06):
PING_RTT_MS min=101 med=107 max=120 all=101,102,103,105,107,109,112,112,119,120
```

窗内（103/110/118）与窗外（101/107/120）**几乎相同**，都远高于记忆基线 34–60ms
（劣化约 2–3 倍）。结论：RTT 劣化是 **WAN 路径的稳定基线**，与云定时器窗无关。
这一对照随后证伪了「定时器窗是主因」的猜想（第七章改判标注）。

### 2.4 系统性顺序偏差：固定先 DEL 后 UNLINK

噪声之外还有**系统性偏差**。主代码固定**先测 DEL、后测 UNLINK**，于是 UNLINK 永远在后测，
承接两个不利因素：

1. **8MB 上行积压**：每轮先 `putAll` 两个 4MB 键（共 8MB 上行穿单条 SSH 隧道），
   隧道带宽被占满，后发的 UNLINK 往返被推高；
2. **lazyfree 争用**：上一轮 UNLINK 触发的后台惰性释放线程，在 2vCPU 上与主线程争用 CPU，
   进一步拖慢后测的 UNLINK。

这是**方向固定的系统偏差**（UNLINK 总被推高），不是随机抖动。

### 2.5 固定 10ms 容差 < 噪声跨度 → 偶发失败

原断言是 `minUnlink ≤ minDel + 10_000_000L`（10ms 固定容差）。而往返噪声跨度实测 **57ms**，
是 10ms 容差的 **5.7 倍**。容差比噪声还小一个量级，断言必然被抖动击穿——这就是「偶发失败」的
定量解释：不是功能坏了，是**断言预算 < 测量噪声**。

### 2.6 三轮取 min 只滤正向尖峰

有人以为「多跑几轮取最小值」能消噪。三轮取 min 确实能滤掉**正向尖峰**（异常慢的离群值），
但它**滤不掉系统性顺序偏差**——因为偏差方向固定（UNLINK 总被推高），每一轮的 UNLINK 都偏慢，
取 min 只是「偏慢里挑个不那么慢的」，偏差仍在。实测 minDel=75.4ms / minUnlink=132.3ms 正是
三轮取 min 后的结果，差距依旧 56.9ms。

**小结**：BigKey 的 flaky 不是生产缺陷（UNLINK 的 O(1) 语义在本地/低延迟环境成立），
而是**云 WAN 高 RTT 下，客户端计时噪声淹没服务端微秒级差 + 固定容差预算不足 + 系统性顺序偏差**。
修法不是放宽到「永远绿」，而是把容差建立在**实测 RTT** 之上——这正是第三章的主题。

## 三、加固手法：把断言预算建立在实测之上

### 3.1 总原则：先测量，再定预算

第二章证明了「固定毫秒容差 < 噪声跨度」必然假红。加固的总原则只有一句话：
**先实测当前链路的 RTT 基线与噪声跨度，再按测量学公式推算断言预算**——断言随环境自适应，
**性质不随环境漂移**。注意：自适应的是「预算」（容差/期限/计数区间），不是「性质」
（UNLINK 不显著慢于 DEL、滑动窗口严格限额、SCAN 服务端过滤）。性质断言永远在，只是它的
数值边界跟着实测走。本地内嵌 RTT ≈ 0 时，所有自适应公式**退化为原来的固定 floor**，
断言强度与加固前完全一致——这是「不掩盖」的第一道保证（第四章）。

### 3.2 RttProbe：实测链路基线与噪声跨度

探针连发 5 次 PING（最轻命令，服务端执行可忽略，往返 ≈ 纯网络 RTT），毫秒截断后排序，
返回 **[中位数, 噪声跨度]**。中位数抗单点尖峰，极差（max−min）作噪声跨度。逐字如下：

```java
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
```

两个细节：① PING 经 `RedisCallback` 走**与业务命令相同的连接与序列化通道**，测得的往返即
业务命令的真实网络预算（含连接池取还开销）；② 本地亚毫秒往返截断为 0 → `[0,0]`，
所有下游公式退化为固定 floor。签名取 `RedisTemplate<?,?>`，两种注入形态都能直接传入。

### 3.3 BigKey：RTT 自适应容差

容差公式 **`max(10ms, 2×跨度 + 中位RTT)`**：2×跨度覆盖双向随机噪声，+中位 RTT 覆盖顺序偏差的
量级预算（积压/争用至多把 UNLINK 往返推高约一个基线）。云实测代入 `2×57+101 = 215ms`，
是观测偏差 46.9ms 的 **4.6 倍**；本地退化为原 10ms floor。公式与三轮取 min 循环逐字如下：

```java
        long[] rtt = RttProbe.probeMillis(stringRedisTemplate);
        long toleranceNanos = Math.max(10_000_000L, (2 * rtt[1] + rtt[0]) * 1_000_000L);
```

```java
        long minDel = Long.MAX_VALUE;
        long minUnlink = Long.MAX_VALUE;
        for (int round = 0; round < 3; round++) {
            long[] nanos = bigKeyDemo.compareDelVsUnlink(delKey, unlinkKey);
            assertThat(nanos).hasSize(2);
            assertThat(nanos[0]).isGreaterThanOrEqualTo(0L);
            assertThat(nanos[1]).isGreaterThanOrEqualTo(0L);
            minDel = Math.min(minDel, nanos[0]);
            minUnlink = Math.min(minUnlink, nanos[1]);
            assertThat(stringRedisTemplate.hasKey(delKey)).isFalse();
            assertThat(stringRedisTemplate.hasKey(unlinkKey)).isFalse();
        }
```

最终断言是**方向性性质断言**（描述文本含中文，此处只列断言核心）：
`assertThat(minUnlink).isLessThanOrEqualTo(minDel + toleranceNanos);`
——它仍然验证「UNLINK 只摘链 O(1)，不得显著慢于含同步释放的 DEL」这一**真实性质**，
只是容差随链路走。循环里还保留了 `hasKey(...)==false` 的功能断言：键确实被删了。
**性质没丢，功能没丢，丢的只是「拍脑袋的 10ms」。**

### 3.4 FixedWindow：RTT 包络逐迭代仿真窗口

固定窗口临界突发演示的时间线是确定性的（主代码冻结）。burstA 与 burstB 两段逐字如下：

```java
        sleepUntil(t0 + BURST_A_OFFSET_MILLIS);
        for (int i = 0; i < 4; i++) {
            if (fixedWindowRateLimiter.tryAcquire(fixedKey, LIMIT, WINDOW)) {
                fixedAllowed++;
            }
            if (slidingWindowRateLimiter.tryAcquire(slidingKey, LIMIT, WINDOW)) {
                slidingAllowed++;
            }
        }
```

```java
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
```

限额 5 / 窗口 2s：opener 在 t0 各记 1，burstA 在 t0+1700 打 4 次，t0+2000 关窗，
burstB 在 t0+2300 打 5 次。本地理论上固定窗放行 10（2 倍限额，临界漏洞实证）、滑动窗 ≤ 6。
**但每迭代 fixed+sliding 两次串行往返 ≈ 2×RTT**：云 RTT=110ms 时，burstA 第 i 迭代时刻
≈ 1700+i×220ms，i=2,3 漂过 t0+2000 关窗时刻进第 2 窗占名额 → 总数恒 **8**。
原 `isBetween(9,10)` 下界只吸收 1 个漂移，需吸收 2 个 → 必假红。

加固不是把下界拍成 8，而是**逐迭代仿真**：在 RTT ∈ [0, 中位+跨度+30ms] 包络上，
对每个 r 仿真两路线放行数，取 min/max 再 ±1 调度抖动余量。包络计算逐字如下：

```java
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
```

随后 `fixedLower = Math.max(5, fixedLower - 1)`、`slidingUpper = slidingUpper + 1` 吸收边界抖动。
仿真模型与主代码一一对应（常量同步、主代码冻结），逐请求时刻仿真天然覆盖高 RTT 下的漂移与
级联出窗，无需分段近似公式。模型逐字如下：

```java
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
```

**性质断言（条件式）**：`sliding < fixed` 仅在模型预测分离时断言。极高 RTT（≥200ms，
云实测上限近 2 倍）下突发被往返耗时天然摊平到窗口外，两路线收敛同值，临界漏洞演示前提消失，
此时只断言 `sliding ≤ fixed`（不反超）。本地 RTT ≈ 0 包络退化为 [9,10]/[5,6]，原强度不变。
**「滑动窗口任意连续 2s 严格 ≤ 限额」这一性质始终被验证**，只是计数区间随链路自适应。

### 3.5 Redis60：单游标 SCAN 自洽

守卫 #4 的根因是**双 SCAN 游标不自洽**：原实现用带 TYPE 的 SCAN 取键批、又用不带 TYPE 的
独立 SCAN 取下一游标，两次扫描间隔 ≈ 2×RTT ≈ 220ms。共享 db15 的键空间 churn（他测试键
增删）触发 dict rehash → 桶序列漂移 → 漏桶。而 SCAN 的「全程存在的键至少返回一次」保证，
**仅在单一自洽游标续传下成立**。修法是单游标 do-while，游标与键批出自**同一次** SCAN with TYPE
回复。遍历与取批 helper 逐字如下：

```java
        List<String> found = new ArrayList<>();
        String cursor = "0";
        do {
            List<?> reply = scanBatchWithType(cursor, "hash", 100);
            cursor = text(reply.get(0));
            for (Object key : (List<?>) reply.get(1)) {
                found.add(text(key));
            }
        } while (!"0".equals(cursor));

        assertThat(found).contains(hashA, hashB);
        assertThat(found).doesNotContain(strKey);
```

```java
    private List<?> scanBatchWithType(String cursor, String type, int count) {
        Object reply = redis.execute((RedisCallback<Object>) connection ->
                ((LettuceConnection) ((DecoratedRedisConnection) connection).getDelegate())
                        .execute("SCAN", new ArrayOutput<>(ByteArrayCodec.INSTANCE),
                                cursor.getBytes(StandardCharsets.UTF_8),
                                "TYPE".getBytes(StandardCharsets.UTF_8),
                                type.getBytes(StandardCharsets.UTF_8),
                                "COUNT".getBytes(StandardCharsets.UTF_8),
                                String.valueOf(count).getBytes(StandardCharsets.UTF_8)));
        assertThat(reply).isInstanceOf(List.class);
        List<?> parts = (List<?>) reply;
        assertThat(parts).hasSize(2);
        return parts;
    }
```

helper 用三参 `execute` + 显式 `ArrayOutput` 绕过 TypeHints（两参 execute 落默认 ByteArrayOutput
会丢嵌套数组结构），`getDelegate` 剥掉 StringRedisTemplate 装饰器取原生 LettuceConnection。
断言是**弱一致性质断言**：`isIn("hash","none")`——迭代期间消失的键可能仍被返回（允许 none），
但**绝不允许 string/zset 等其他类型**（那才是 TYPE 过滤失效）。单批不保证覆盖全键空间，
故不断言单批包含播种键；单游标全程遍历才断言 `contains(hashA,hashB)`。**过滤性质没丢。**

### 3.6 Rebuild：endGate RTT 自适应期限

并发重建演示的 `runConcurrent` 原用固定 `endGate.await(10s)`。云 WAN 下 8 线程串行排队，
每线程重建 100ms + 锁握手/读写多次往返，总耗时随 RTT 线性增长。预算改
**`max(10s, 5s + THREADS×12×实测RTT)`**：12×RTT/线程是锁握手（tryLock/unlock 订阅通知）+
缓存读写的保守上界（约 2 倍余量），云 RTT ≈ 110ms 代入 ≈ 15.6s；本地退化为原 10s floor。
公式逐字如下：

```java
        long rttMillis = RttProbe.probeMillis(redisTemplate)[0];
        long budgetMillis = Math.max(10_000L, 5_000L + THREADS * 12L * rttMillis);
```

demo 内部 tryLock 等待窗（正例 3s / 反例 10s）是**冻结契约不改**：反例排队总耗时在云实测 RTT
上限内仍小于 10s 等待窗，「重建次数」计数断言不受影响。**改的是测试等待预算，不是 demo 语义。**

### 3.7 超时预算：@TestPropertySource 基类继承

BigKey 的 4MB 级 HMSET 在 WAN 上确定性超默认 5s。修法不是改 yml（那会动生产超时语义），
而是把 30s 预算**固化进测试基类一处**。基类声明逐字如下：

```java
@SpringBootTest
@ContextConfiguration(initializers = EmbeddedRedisContextInitializer.class)
@ExtendWith(ExternalProfileCondition.class)
@TestPropertySource(properties = "spring.data.redis.timeout=30s")
public abstract class AbstractEmbeddedRedisTest {
```

机制：`@TestPropertySource` 是 `@Inherited`，沿继承树对**全部 Spring 测试子类**生效
（全树普查 99 处命中 / 95 个具体类 / 0 抽象类）；inlined 属性优先级**最高**（> 环境变量 > yml），
同时传导 **Lettuce**（RedisConfig 属性绑定）与 **Redisson**（starter 读 `spring.data.redis.timeout`）
——后台 poller 线程的 `RedisResponseTimeoutException 5000ms` 一并消除。30s 只是上限：
本地内嵌命令亚毫秒级，行为零变化；**不改 yml、不动生产超时语义**。

普查边界（防遗漏）：纯 JUnit 手动建 `LettuceConnectionFactory` 的两类（LuaScriptCache/LuaFunctions）
不走 Spring 属性绑定，`@Inherited` 覆盖不到，须**显式 `commandTimeout(30s)`** 同款固化；
Pinned 强制内嵌类不走 WAN，且裸构造工厂默认 60s 本就高于预算，无需加固。
**单一来源防漂移**：全测试树 `@TestPropertySource` 仅基类 1 处命中，BigKey/ScanCleanup 的重复注解已移除。

### 3.8 加固手法取舍：哪些采纳、哪些不采纳

第二章曾列出多个候选修法。最终取舍如下（采纳的已给代码，不采纳的给理由）：

| 手法 | 修什么 | 采纳？ | 理由 |
|---|---|---|---|
| RTT 自适应容差 `max(10ms,2×跨度+中位)` | BigKey 固定容差不足 | 是 | 预算随链路，性质不丢，本地退化原强度 |
| RTT 包络逐迭代仿真 | FixedWindow 固定计数下界 | 是 | 精确到每次请求时刻，覆盖漂移/级联 |
| 单游标 SCAN 自洽 | Redis60 双游标漂移 | 是 | 恢复 rehash-safe 保证，过滤性质不变 |
| 基类 `@TestPropertySource` 超时 | 5s 预算不足 | 是 | 单一来源、@Inherited 全覆盖、不动 yml |
| 数量级/方向性性质断言 | 精确值断言太紧 | 是 | 验「不显著慢于」「严格限额」方向，不验绝对值 |
| **交替测量顺序**（奇数轮先 UNLINK） | 系统性顺序偏差 | 否 | demo 主代码**冻结**，不改测量顺序 |
| **改测服务端 `INFO commandstats` usec_per_call** | 客户端噪声 | 否 | 他源 DEL/UNLINK **污染均值**不可控 |
| **减小键规模/分批播种** | 8MB 上行积压 | 否 | demo 主代码冻结，且会改变演示规模 |

不采纳的三项不是「没想到」，而是**有明确边界**：主代码冻结契约不可改、服务端均值受他源污染。
采纳的五项共同点是——**只改测试侧的测量方法与预算，生产逻辑与 demo 语义零改动**。
这正是下一章「容忍 ≠ 掩盖」论证的事实基础。

## 四、★为什么容忍 ≠ 掩盖：六道防线

第三章把断言预算建立在实测 RTT 之上，容差从固定 10ms 变成 `max(10ms, 2×跨度+中位RTT)`。
一个尖锐的质疑随之而来：**把容忍窗口放宽，会不会只是让红色消失、把真实失败掩盖了？**
这是本文必须正面回答的核心问题。答案是否定的——但「否定」不能靠嘴说，要靠六道可核验的防线。
每一道防线都有实证支撑，合起来构成「容忍 ≠ 掩盖」的完整论证。

### 4.1 防线一：修的是测试测量方法，不是生产逻辑

掩盖失败的典型做法是**改生产逻辑去迁就测试**（比如把 UNLINK 改回 DEL、把限流阈值调大）。
本文的加固恰恰相反：**被测的生产功能一行没动，动的只是「怎么测」**。

源码纪律审计（双 cutoff 归因）确证：全量扫描 288 个文件，加固批次修改的 7–8 件**全部位于
`src/test/java`**，`src/main`、`pom.xml`、`*.yml`、schema、脚本**零命中**；验证批次自身
`src/pom/yml/schema` 零修改。第三章的 RttProbe、容差公式、包络仿真、单游标 SCAN、基类超时
——全在测试侧。两个 demo 主代码（BigKeyDemo 的测量主体、FixedWindowBurstDemo 的时间线）
是**冻结契约，零改动**；生产 `application.yml` 的 `timeout: 5s` **原值未改**。

→ 生产逻辑没被碰，就不存在「改生产去掩盖」。这是第一道、也是最根本的防线。

### 4.2 防线二：性质断言仍在验证真实功能，只是不对噪声敏感

放宽容差 ≠ 删除断言。加固后每个测试**仍然断言真实性质**，只是数值边界随链路自适应：

- **BigKey**：仍断言「UNLINK 不显著慢于 DEL」（O(1) 摘链 vs 同步释放的方向性语义），
  且循环里保留 `hasKey==false`——键确实被删了，功能没丢。
- **FixedWindow**：仍断言「滑动窗口任意连续 2s 严格 ≤ 限额」，模型预测分离时仍断言
  `sliding < fixed`（临界漏洞实证）。计数区间随 RTT 走，但「严格限额」性质永不漂移。
- **Redis60**：仍断言「SCAN 服务端 TYPE 过滤，绝不允许 hash/none 之外的类型」，
  单游标全程遍历仍断言 `contains(hashA,hashB)`。过滤性质没丢。
- **锁冒烟**：仍断言「持锁期间他线程无等待抢锁必败」——服务端 Lua 原子性保证的性质。

关键反证：**本地内嵌（5.0.14.1）RTT ≈ 0 时，所有自适应公式退化为原来的固定 floor**，
断言强度与加固前**完全一致**。如果放宽是掩盖，本地强度也该跟着降——但它没降。
容忍窗口吸收的是**测量噪声**，不是**功能缺陷**：坐标真错了，量级带必超；键真没删，
`hasKey` 必红；限额真破了，`sliding ≤ 限额` 必红。

### 4.3 防线三：failure.ignore 只为让 build 抵达 verify，该轮 0 失败未掩盖

前 4 轮 build 都止于 `surefire:test`（有失败就中止），JaCoCo 门禁绑在 **verify** 阶段，
从未被评估。为了真出覆盖率云值，第 5 轮运行时加了 `-Dmaven.test.failure.ignore=true`
——它的语义是「**即使有失败也继续走到 verify**」，不是「忽略失败让它绿」。

而该轮 surefire 实测 **512 / 0F / 0E / 0skip**，全日志正则
`<<< FAILURE|<<< ERROR|Failures: [1-9]|Errors: [1-9]|Skipped: [1-9]` **零命中**
→ **该参数本轮未掩盖任何失败**，BUILD SUCCESS 与门禁通过都是真实结果。
第 7 轮更彻底：**无 failure.ignore**，0 失败自然抵达 verify（4.6 节）。

→ failure.ignore 是诊断手段（让覆盖率阶段可达），不是掩盖手段。当轮真 0 失败时，
它什么也没掩盖；这一点用「全日志失败正则零命中」独立核验，不依赖聚合行自证。

### 4.4 防线四：真实缺陷一律修代码，绝不复跑碰绿

第一章判别的四组失败里，A/B/C 三类是**真实缺陷**，全部**修代码**转绿：

- A 类命令被禁 → 改 `BatchStrategies.scan(100)`（修生产代码）；
- B 类口令污染 → 口令属性钉死空串（修测试支撑代码）；
- C 类 Lua 跨版本语义 → 固定 `math.randomseed(42)` + 性质断言 + 显式 Output 类型（修代码/修测试）。

首跑 25 失败中 **20 项靠修代码转绿**，没有一项靠放宽容差或复跑碰绿。只有 D 类 9 项
（环境噪声 + 设计脆弱）才修测试测量方法。**判别决定修法**：真实缺陷修代码，
环境噪声/设计脆弱修测试——两者绝不混用。这正是「容忍 ≠ 掩盖」的操作边界：
容忍只给测量噪声，不给真实缺陷。

### 4.5 防线五：JaCoCo 门禁 ≥ 0.80 + 交付终审兜底

`pom.xml` 把行覆盖率阈值抽成属性 `coverage.line.minimum=0.80`，`jacoco:check` 在 verify
阶段按 `BUNDLE / LINE / COVEREDRATIO` 判定。云侧真值 **LINE=0.940184 ≥ 0.80 → PASS**
（`All coverage checks have been met.`）。门禁是「覆盖率不达标就拦下构建」的硬闸，
命令行 `-Dcoverage.line.minimum=0.99` 可临时抬高验证它真会拦——不是摆设。

这里有一个**结构性互斥**必须讲清：测试失败 → build 止于 test → 门禁**从未评估**
（第 1–4 轮、第 6 轮皆如此）；只有**先修失败再复跑**，门禁才真评估（第 7 轮）。
所以「无 failure.ignore」与「JaCoCo 真评估」在存在失败时不可兼得——这反过来证明
第 7 轮的全绿是真全绿（否则门禁不可能被评估）。覆盖率之外，交付终审对每项加固手法
逐条审「是否掩盖、性质是否保留、本地是否退化原强度」，双闸兜底。

### 4.6 防线六：无条件复跑确证——撤掉所有外部前提，代码自己站得住

「容忍 ≠ 掩盖」的终极证据，是把所有「外部帮忙」的前提**全撤掉**再跑一遍。第 7 轮
无条件口径四项硬约束自证：① 默认配置（yml `timeout=5s` 原值未改）；② 无 env 超时覆盖
（`ANY_TIMEOUT_ENV_NAMES=` 空）；③ 无 failure.ignore（`FAILURE_IGNORE_FLAG=ABSENT`）；
④ 无错峰 gate（`OFFPEAK_GATE=NONE`，就绪即起跑）。生效的 30s 预算**不是运行时 env 覆盖**，
而是测试基类源码里的 `@TestPropertySource`（属被测代码一部分，随 `mvn verify` 正常加载）。

结果：**512 / 0F / 0E / 0skip，BUILD SUCCESS**，JaCoCo 0.940184 **无条件首次真评估**。
且本轮 WAN **更劣**（max 1041ms / 跨度 941ms，比第 6 轮 max 552 / 跨度 447 还差），
仍全绿——确证是**预算固化生效**，而非「恰好赶上干净时段」。终稿原文逐字如下：

```text
# Round-7 unconditional full suite: 512/0F/0E/0skip, verify phase reached, BUILD SUCCESS.
# Source: cloud-rerun-unconditional-v7-excerpt.log. Two "Loading execution data file"
# lines (local workspace path) omitted; all other lines verbatim.
[INFO] Results:
[INFO] Tests run: 512, Failures: 0, Errors: 0, Skipped: 0

[INFO] --- failsafe:3.5.6:integration-test (default) @ gavel-auction ---
[INFO] --- failsafe:3.5.6:verify (default) @ gavel-auction ---
[INFO] No tests to run.
[INFO] --- jacoco:0.8.13:report (report) @ gavel-auction ---
# (Loading execution data file lines omitted: local workspace path)
[INFO] Analyzed bundle 'gavel-auction' with 155 classes
[INFO] --- jacoco:0.8.13:check (coverage-gate) @ gavel-auction ---
[INFO] Analyzed bundle 'gavel-auction' with 155 classes
[INFO] All coverage checks have been met.

[INFO] BUILD SUCCESS
[INFO] Total time:  09:17 min
[INFO] Finished at: 2026-12-14T09:13:00+08:00
```

六道防线合起来：**修测试不修生产（一）、性质断言仍在（二）、failure.ignore 未掩盖（三）、
真实缺陷修代码（四）、门禁 + 终审兜底（五）、无条件复跑确证（六）**。容忍窗口吸收的是
测量噪声，真实功能与真实缺陷从未被放过。这就是「为什么容忍窗口不是掩盖失败」的完整答案。

## 五、测的是什么功能：覆盖矩阵

「容忍 ≠ 掩盖」有一个前提：**被测的功能真实存在，且确实被验证着**。如果测试本身是空壳，
放宽容差自然谈不上掩盖——因为根本没测任何东西。所以这一章先回答读者最关心的问题：
**这 512 个测试到底测的是什么功能？** 答案是一张覆盖矩阵：五大业务模块 + 跨切面契约/冒烟/守卫。

### 5.1 五大业务模块覆盖矩阵

「落槌拍卖行」围绕拍卖场景组织 Redis 特性，模块编号 M1/M2/M3/M4/M6（M5 不在本工程枚举内）。
每个模块测的都是**真实业务功能**，不是「命令能调通」的空断言：

| 模块 | 测什么功能 | 代表类 | 核心 Redis 特性 | 版本门槛 |
|---|---|---|---|---|
| **M1 缓存一致性** | 缓存读写/滑动续期/渐进清理/布隆防穿透/逻辑过期重建/双删一致性/大键删除对照 | RedisCacheUtil·ScanCleanupUtil·LotCacheService·HotLotService·LotConsistencyService·BigKeyDemo | SET TTL/EXPIRE·SCAN+UNLINK·SETBIT/GETBIT 布隆·RLock 重建·DEL 双删 | 基础 2.6+；UNLINK 4.0+ |
| **M2 锁/限流/幂等/并发** | 分布式锁互斥/四种限流算法/幂等令牌/原子扣减/出价去重+历史+广播+排行 | SimpleRedisLock·RedissonLockService·IdempotentTokenService·FixedWindow/SlidingWindow/TokenBucket/RedissonRateLimiter·AtomicStockService·BidService | SET NX PX+COMPARE_AND_DEL Lua·Lua INCR/ZREMRANGEBYSCORE/HMGET·RRateLimiter·LPUSH/LTRIM·convertAndSend | SET NX PX 2.6.12+；Lua 2.6+；ZADD GT 6.2+ |
| **M3 数据结构/消息/延时** | 签到位图/HLL UV/GEO 附近/排行/标签/延时队列/可靠队列/Stream 消费组/落槌事务/版本族新命令 | CheckinService·UvService·VenueService·RankService·TagService·DelayQueueService·ReliableListQueue·DealStreamService·HammerFallService·Redis60~82Demo·VectorSetDemo | BITCOUNT·PFADD/PFCOUNT·GEOADD/GEOSEARCH·ZREVRANGE·SINTERCARD·ZADD/ZREM·LMOVE/BLMOVE·XADD/XREADGROUP/XACK/XAUTOCLAIM/XACKDEL·HEXPIRE·HSETEX·VADD/VSIM·SPUBLISH | Stream 5.0+；LMOVE/GEOSEARCH 6.2+；FUNCTION/SPUBLISH 7.0+；HEXPIRE 7.4+；HSETEX/VectorSet 8.0+；XACKDEL 8.2+ |
| **M4 认证/会话/结算** | opaque token 认证/Redis 索引会话/结算令牌校验即消费 | TokenAuthService·SessionConfig·SettlementService | SET TTL/DEL·@EnableRedisIndexedHttpSession 三键结构（本体 Hash+expires 哨兵+expirations 分钟桶）·键空间通知·COMPARE_AND_DEL | 基础 2.6+；键空间通知 2.8+ |
| **M6 Lua 原子性** | EVAL 系语义/脚本缓存/函数库生命周期/MULTI-EXEC 原子性/WATCH CAS | LuaScriptCacheDemo·LuaFunctionsDemo·LuaAtomicityDemo·WatchCasDemo·EVAL 系十余例 | EVAL/EVALSHA/SCRIPT LOAD·FUNCTION LOAD/FCALL/LIST/DELETE·MULTI/EXEC/EXECABORT·WATCH | EVAL 2.6+；FUNCTION 7.0+ |

矩阵里每一格都对应**可失败的功能断言**：布隆误判率、锁互斥、限流限额、扣减不超卖、
Stream 消费组 ACK 语义、会话过期清理、Lua 原子性、CAS 重试——这些是真实业务性质，
不是「命令返回非空」之类的空断言。第三章加固的 BigKey/FixedWindow/Redis60/Rebuild
分别落在 M1/M2/M3/M1，**被测功能本身从未改动**。

### 5.2 跨切面：契约 + 冒烟 + HTTP + 守卫

模块测试之外，还有四类跨切面测试钉死「公共契约」与「装配地基」：

- **序列化契约**（RankViewContractTest）：纯 JUnit + 原生 ObjectMapper，零 Redis/DB/Spring
  依赖。钉死 RankView 恰好四字段、Result 外壳恰好三字段、BigDecimal 金额直达 writeNumber
  无浮点尾数（12500.50 原样输出）、`@JsonIgnore` 防 isXxx() 凭空多字段。契约必须在最朴素
  Jackson 环境下也成立（跨服务调用方配置不可控）。
- **集成冒烟**（RedissonLockSmokeTest）：starter 自动装配 + RLock 全生命周期——拿锁 →
  他线程无等待抢锁必败 → unlock 后释放。这是 M2 锁模块的地基冒烟，此处不过模块免谈。
- **表结构冒烟**（H2SchemaSmokeTest）：`@JdbcTest` 切片 + `replace=NONE` 保留 MODE=MySQL，
  钉死七张表建成 + 种子行数（3 用户/4 分类/2 场次/8 拍品/4 场馆/0 出价/0 订单）+ BCrypt
  哈希真实匹配。行数是全部仓储测试共享的公共契约，必须先钉死。
- **HTTP 契约**（VenueControllerTest 等）：standalone MockMvc + 真实 Service + 容器真实
  Repository（H2 种子冻结行数），只有 Redis 键换测试命名空间，预热/回查链路与生产一致。
  验端点链路（预热幂等/附近检索/坐标反查），与序列化契约互补。

**版本守卫**是跨切面的第三层：37 个守卫分布在 **17 个承载类 / 69 个 tests**，按命令最低版本
门控。版本分布 **6.0×2｜6.2×14｜7.0×10｜7.4×3｜8.0×5｜8.2×3 = 37**；判定分布 A13/B12/C12；
模块归属 M2×1｜M3×34｜M6×2。守卫机制详见第六章。

### 5.3 512 个测试的构成与版本双标注

全量 **512 tests** = 五大模块功能测试 + 跨切面契约/冒烟/HTTP + 37 守卫承载的 69 tests
（守卫测试本身也是功能测试，只是加了版本门控）。**云 8.2.13 全支持 → 37 守卫全放行、
0 skip、真跑**；**本地内嵌 5.0.14.1 → 高版本守卫诚实 skip**（第六章讲为什么 skip 不是掩盖）。

这直接解释了一个关键数字差异：**云侧 JaCoCo LINE=0.940184 高于本地 0.8172**——因为云
8.2.13 放行了 37 守卫真跑，覆盖了本地从未执行的代码路径。**两个版本各自的覆盖率口径
不可混用**：本地 0.8172 不得当云值引用，云 0.940184 也不得当作本地值引用。版本双标注
（云 8.2.13 / 内嵌 5.0.14.1）贯穿全文，凡涉及版本能力的结论都按这两个版本分别标注。

→ 测的是**真实业务功能 + 公共契约 + 装配地基 + 版本能力**，四层都有可失败的断言。
容忍窗口放宽的只是「测量噪声边界」，这四层功能验证从未被削弱。下一章回答：
**为什么可以这样测**——真实环境、诚实守卫、隔离纪律。

## 六、为什么可以这样：真实环境与诚实守卫

第五章讲清了「测的是什么」，这一章回答「**为什么可以这样测**」——测试有效性的四根支柱：
真实环境、诚实守卫、隔离纪律、门禁终审。四者缺一，「容忍 ≠ 掩盖」就站不住。

### 6.1 真实环境，而非桩

本工程的测试打在**真实服务端**上，不是 mock：

- **真实 Redis 命令**：本地内嵌起的是真实 redis-server 二进制（Windows 构建 **5.0.14.1**，
  与测试内嵌同一二进制），云侧是真实 **8.2.13** 实例（经 SSH 隧道回环访问）。坐标经
  上下文初始化器注入，内嵌实例随进程销毁。
- **真实 H2 SQL**：命名内存库 + MODE=MySQL 兼容模式，真实 schema.sql/data.sql 种子，
  仓储测试打在真实 JDBC 上。
- **真实 Spring 上下文**：`@SpringBootTest` 加载完整容器（默认 MOCK web 环境），
  需要真实 HTTP 的子类自行叠加 `RANDOM_PORT`。
- **真实 HTTP 边界**：standalone MockMvc + 真实 Service + 容器真实 Repository，
  只有 Redis 键换测试命名空间，预热/回查链路与生产一致。

**为什么不用桩**：锁的互斥语义就在服务端 Lua 里，桩只能测到客户端 API 调用序列；
SCAN 的弱一致与 rehash 桶漂移是服务端 dict 行为，桩造不出；DEL/UNLINK 的真实差是
服务端内存释放耗时，桩测不到。**第二章的测量学根因、第三章的加固，全都建立在
「打在真实服务端」这个前提上**——换成桩，整篇文章的论证都不成立。

### 6.2 版本守卫：诚实 skip 不是掩盖

内嵌 5.0.14.1 不认识高版本命令（7.4 的 HEXPIRE、6.2 的 GETDEL、8.2 的 XACKDEL）。
与其让测试红掉误导排查，不如**声明最低版本**：低于要求自动 skip 并写明原因，高于要求
正常执行。同一套测试在两个环境都「说真话」。守卫注解逐字如下：

```java
@Target({ElementType.TYPE, ElementType.METHOD})
@Retention(RetentionPolicy.RUNTIME)
@ExtendWith(RedisVersionCondition.class)
public @interface RequiresRedisVersion {
```

`@ExtendWith(RedisVersionCondition.class)` 把执行条件直接绑进注解——使用方只写
`@RequiresRedisVersion("7.4")`，无需手动注册扩展；可标在类（整类守卫）或方法（单测试守卫）。
`value` 用字符串而非 double：版本号是「段序列」（7.4.1），浮点会丢段。

执行条件 `RedisVersionCondition` 的机制：找注解 → 经 `INFO server` 取真实 `redis_version`
→ `compareVersions` **按点分段逐段数值比较**（缺段补 0）→ 满足则放行、不满足则 disabled（skip）。
两个关键细节：① 版本比较**不能用字符串 `compareTo`**——"10.0" 字典序会排在 "9.0" 前面，
必须逐段 `Integer.compare`；② 版本按 `host:port` 做 **JVM 级缓存**
（`ConcurrentHashMap.computeIfAbsent` 原子填充），同一实例只探一次，几十个类不反复发 INFO。
**连不上也 skip**（而非报错）：守卫语义是「环境不满足就不跑」，目标不可达属环境不满足。

类级还有一道 `ExternalProfileCondition` 闸门，**先于 Spring 容器加载评估**：非 external
模式默认放行（内嵌）；external 模式若 `externalReachable()`（JVM 级缓存的 2s TCP 探活）
不可达，则**整类 skip、容器不加载**——避免在容器 refresh 前误探默认坐标导致整类误 skip。
路由判定 `isExternalMode()` 对 profile **逗号分词精确匹配** external（而非 contains，
避免 "external-foo" 误命中）。

**诚实性**：本地 5.0.14.1 上高版本守卫 skip 并写明「需要 ≥7.4，实际 5.0.14」；云 8.2.13
全支持 → 37 守卫**全放行、0 skip、真跑**（第 6/7 轮两次独立确证 37/37 全绿）。
**skip ≠ failed ≠ 掩盖**：报告里 skipped 与 failed 分列，读者分得清「没跑」与「跑挂了」。
把 skip 误读成 failed、或把 failed 用 skip 掩盖，都是判别大忌（第一章）。本地 37 守卫
全 skip 正是云值 0.940184 高于本地 0.8172 的原因（第五章）——**skip 是诚实的环境门控，
不是逃避失败**。

### 6.3 隔离纪律：db15 + 前缀 + H2 清场 + 退出钩子

真实环境共享，就必须有隔离纪律，否则测试互相污染（第一章的「非 hermetic」根因）：

- **db15 逻辑库隔离**：external 全落 db15，db0 零泄漏。
- **runId 前缀**：键统一 `gavel:test:<runId>:` 前缀，每轮唯一，定向清只删自己。
- **H2 按 FK 序清场**：`@AfterAll`（PER_CLASS，测试失败也执行）按登记主键依赖序删——
  bid_record/deal_order（按登记 lotId 关联删）→ lot → auction_session，**种子 2 场次/8 拍品
  分毫不动**。schema 虽无物理外键，按依赖序删是绝不碰种子的纪律。
- **禁 FLUSHDB/FLUSHALL/KEYS**：云实例禁用 KEYS，且 FLUSH 灭库危险；清理仅
  **SCAN + UNLINK + FUNCTION DELETE**（定向）。

退出钩子 `ExternalResidualCleanup` 兜底跨轮残留。门控逐字如下：

```java
    private static void ensureHook() {
        if (!ExternalRedisGuard.isExternalMode()) {
            return;
        }
        if (HOOK_REGISTERED.compareAndSet(false, true)) {
            Runtime.getRuntime().addShutdownHook(
                    new Thread(ExternalResidualCleanup::cleanupAtExit, "external-residual-cleanup"));
        }
    }
```

仅 external 模式注册（本地内嵌随进程销毁，零操作）；`AtomicBoolean` CAS 只注册一次；
shutdown hook 走 `RespClient` 裸 RESP **独立 socket**（不依赖正在关闭的 Spring 连接工厂）；
失败静默记 stderr **不改退出码**。清理核心逐字如下：

```java
            for (String pattern : EXIT_PATTERNS) {
                String cursor = "0";
                do {
                    List<?> reply = (List<?>) client.command(
                            "SCAN", cursor, "MATCH", pattern, "COUNT", "500");
                    cursor = (String) reply.get(0);
                    List<?> keys = (List<?>) reply.get(1);
                    if (!keys.isEmpty()) {
                        List<String> args = new ArrayList<>();
                        args.add("UNLINK");
                        for (Object key : keys) {
                            args.add((String) key);
                        }
                        client.command(args.toArray(new String[0]));
                    }
                } while (!"0".equals(cursor));
            }
```

逐模式 `SCAN COUNT 500` 渐进遍历 + `UNLINK` 批删，单游标自洽续传（与第三章 Redis60 同款纪律）。

**一个真实的隔离缺口与修复**：Redisson 给限流器名加 `{}` hash-tag 做集群槽位路由，
实际键首字符是 `{`，`gavel:test:<runId>:*` 前缀 SCAN **扫不到**（双重逃逸之一）；
且 rr permits/value **无 TTL**（PTTL=-1）永不过期（之二）→ 真持久残留。生产隔离批次
补 `registerPattern("{gavel:test:*:rr:*")`——`'{'` 在 Redis glob 里是普通字符，模式字面
匹配键首花括号，缺口闭合（第七章键族对照确证）。而 `gavel:delay:poll:lock` **刻意不登记**：
它是生产语义键、10s lease 自消、持锁中删有 `IllegalMonitorStateException` 风险——
验证批次不擅自清生产键，交 Coding 判定测试侧避让。

### 6.4 门禁 + 终审 + 版本双标注

第四根支柱是**兜底闸**：JaCoCo LINE ≥ 0.80 门禁（第四章）+ 交付终审逐条审「加固是否掩盖、
性质是否保留、本地是否退化原强度」。版本双标注（云 **8.2.13** / 内嵌 **5.0.14.1**）贯穿全文，
凡涉及版本能力的结论都按两个版本分别标注，不混为一谈。

**分工互引**：测试工程体系（内嵌设施、守卫设施、清理纪律的完整展开）见**第 32 篇**；
生产隔离纪律（db15、前缀、退出钩子、卫生闭环的完整展开）见**第 33 篇**。本文聚焦
**flaky 根因判别与测量学加固**，设施与隔离只取与 flaky 论证相关的切面，不重复展开。

→ 真实环境让测量有意义，诚实守卫让 skip 不掩盖，隔离纪律让测试不互污，门禁终审让
放宽有兜底。四者合起来，「为什么可以这样测」有了完整答案。下一章给出云端七轮复跑全记录。

## 七、真实案例：云端七轮复跑全记录（含两项非阻塞保留）

前六章讲方法论，这一章给完整实录。「落槌拍卖行」云端验证跑了**七轮**，从首跑 25 失败
到第 7 轮无条件全绿，每一步都有日志逐字支撑。本章同时**如实披露两项非阻塞保留**，
不美化、不掩盖。

### 7.1 七轮计数表与「513 口径」

| 轮次 | 时间(CST) | 口径 | tests/F/E/skip | BUILD | JaCoCo |
|---|---|---|---|---|---|
| 首跑 | 04:xx | 默认 5s | 513/19F/6E/0skip | FAILURE | 未评估 |
| 1 | 05:58→06:08 | 默认 5s | 513/2F/3E/0skip | FAILURE | 未评估 |
| 2 | 06:19→06:28 | env30s（窗内） | 512/2F/0E/0skip | FAILURE | 未评估 |
| 3 | 06:3x→06:4x | env30s（窗内） | 512/2F/0E/0skip | FAILURE | 未评估 |
| 4 | 07:06→07:15 | env30s + 窗外 | 512/1F/0E/0skip | FAILURE | 未评估 |
| 5 | 07:20→07:29 | env30s + 窗外 + failure.ignore | 512/0F/0E/0skip | SUCCESS | 0.940184（带前提） |
| 6 | 08:11→08:21 | 无条件（测量学加固后） | 512/0F/3E/0skip | FAILURE | 未评估 |
| **7** | **09:03→09:13** | **无条件（超时普查后）** | **512/0F/0E/0skip** | **SUCCESS** | **0.940184（无条件首次真评估）** |

**「513 口径」钉死**：513 = 512 正常测试 + BigKeyDemoTest 类级 `@AfterAll` 清理 ERROR
被 surefire **额外计 1**。**无错误时正常总数恒 512**，故第 5/6/7 轮的 512 即「全量全绿」，
**不是「少跑 1 个」**。首跑/第 1 轮的 513 正是类级清理 ERROR 触发了额外计数。

**第 7 轮是首个「四前提全去除 + 全绿 + JaCoCo 真评估」三者同时达成的轮次**：第 5 轮虽全绿
但依赖三前提（env30s + 窗外 + failure.ignore）；第 6 轮虽无条件但 3E 致 JaCoCo 结构性无法评估。

### 7.2 无条件口径自证（第 6 / 7 轮）

「无条件」不是嘴上说说，有四项硬约束的环境自证日志。第 6 轮原文逐字：

```text
U-ENV-PROOF at=2026-12-14T08:11:34.6066771+08:00
SPRING_DATA_REDIS_TIMEOUT_PRESENT=False
JAVA_TOOL_OPTIONS_PRESENT=False
ANY_TIMEOUT_ENV_NAMES=
MAVEN_OPTS=-Dfile.encoding=UTF-8
REDIS_HOST=127.0.0.1 REDIS_PORT=16379 REDIS_DATABASE=15
REDIS_PASSWORD_SET=True LEN=6 VALUE=<REDIS_DEMO_PASS>
SPRING_PROFILES_ACTIVE=external
JAVA_HOME=D:\software\jdk21
MVN_ARGS=-B -ntp verify -Dspring.profiles.active=external
FAILURE_IGNORE_FLAG=ABSENT
OFFPEAK_GATE=NONE (immediate start, any wall-clock time)
```

第 7 轮原文逐字：

```text
V7-ENV-PROOF at=2026-12-14T09:03:34.9908049+08:00
SPRING_DATA_REDIS_TIMEOUT_PRESENT=False
JAVA_TOOL_OPTIONS_PRESENT=False
ANY_TIMEOUT_ENV_NAMES=
MAVEN_OPTS=-Dfile.encoding=UTF-8
REDIS_HOST=127.0.0.1 REDIS_PORT=16379 REDIS_DATABASE=15
REDIS_PASSWORD_SET=True LEN=6 VALUE=<REDIS_DEMO_PASS>
SPRING_PROFILES_ACTIVE=external
JAVA_HOME=D:\software\jdk21
MVN_ARGS=-B -ntp verify -Dspring.profiles.active=external
FAILURE_IGNORE_FLAG=ABSENT
OFFPEAK_GATE=NONE (immediate start, any wall-clock time)
```

四项硬约束：① **默认配置**（yml `timeout=5s` 原值未改）；② **无 env 超时覆盖**
（`ANY_TIMEOUT_ENV_NAMES=` 空，显式移除三个 timeout env）；③ **无 failure.ignore**
（`FAILURE_IGNORE_FLAG=ABSENT`）；④ **无错峰 gate**（`OFFPEAK_GATE=NONE`，就绪即起跑）。
**关键口径澄清**：第 7 轮生效的 30s 预算**不是运行时 env 覆盖**，而是测试基类源码里的
`@TestPropertySource`（属被测代码一部分，随 `mvn verify` 正常加载）——与第 2–5 轮的
OS env 运行时覆盖有**本质区别**：后者是验证侧外部干预，前者是测试设施固化。

### 7.3 改判标注：WAN 稳定基线，非定时器窗

第 2/3 轮（窗内）剩 2 残留（守卫 #4 / FixedWindow），一度被推断为「确定性真实缺陷」。
为排除**云定时器窗**（CST 06:15–07:05，fwupd 06:17 / cron.daily 06:25 / apt 06:58 抢占
2vCPU）这一混淆因素，安排第 4 轮**窗外**复跑 + 六个定向实验：

| 实验 | 条件 | 实测 | 推论 |
|---|---|---|---|
| 1 双类合跑 | 默认 5s | 8tests/4F/3E（Rebuild 4/4F，rebuilds 全 0） | Rebuild 败非「重建次数>1」而是 task 抛异常→results 空 |
| 2 Rebuild 单跑 | 默认 5s | 4/0/0/0 SUCCESS 44.703s | 自身无缺陷；合跑败 = BigKey 大 payload 穿单 SSH 隧道队头阻塞连锁 |
| 3 BigKey 单跑 | 默认 5s | 3/0F/1E（仅性能对照方法 QueryTimeout 5.960s） | 4MB 级 HMSET 确定性超 5s |
| 4 Redis60 单跑 | env30s 静键空间 | 2/0/0/0 SUCCESS 38.301s | 守卫 #4 单跑绿→失败依赖共享 db15 键空间 churn |
| 5 FixedWindow 单跑 | env30s 静键空间 | 1/1F FAILURE，actual 仍 = 8 | 与 churn 无关；窗内 3/3 同值 8→窗内 RTT 预算不足 |
| 6 BigKey 单跑（窗外） | env30s 窗外 | 3/0/0/0 SUCCESS 94s（类 81.48s） | 窗外单跑绿→第 4 轮全量性能断言败属 flaky |

实验 6 原文逐字：

```text
# Experiment 6: BigKeyDemoTest single-class run, out-of-window, env 30s, db15 pre=0.
# BUILD SUCCESS, total 94s. Source: cloud-rerun-fix28-excerpt.log L167, verbatim.
[INFO] Tests run: 3, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 81.48 s -- in BigKeyDemoTest
```

**三项改判结论（诚实修正，原报告原文保留）**：

1. **定时器窗不是 RTT 劣化根因**：窗外 RTT（101/107/120）与窗内（103/110/118、复测
   106/114/138）**几乎相同**，均远高于记忆基线 34–60ms（劣化约 2–3 倍）→ **WAN 路径
   RTT 劣化是稳定基线**，与定时器窗无关。云 Redis 自身持续全健康（无阻塞/无 AOF rewrite/
   无内存压力/evicted_keys=0）。
2. **窗内 2 残留窗外全转绿**：守卫 #4 Redis60DemoTest 2/0/0/0、FixedWindowBurstDemoTest
   1/0/0/0 → 从「确定性真实缺陷」**改判**为「**条件性 flaky（窗内/拥塞条件下复现）+
   客观存在的测试设计脆弱性**」。原「3/3 恒 8 → 确定性」推论据窗外新证据诚实修正为
   「窗内确定性、跨窗条件性」，**原报告原文保留不改**。
3. **三项均非生产代码功能缺陷**，但均需修测试测量方法才能在云 WAN 稳定绿（不能靠
   「窗外刚好绿」宣称云绿）——这正是第三章加固的对象。

### 7.4 第 6 轮 3E → 第 7 轮全绿：超时预算普查

第 6 轮无条件复跑 **512/0F/3E**，3 个 Error 全落在 **HammerFallServiceTest**（首个测试类，
10/0F/3E/49.15s）：`dealtLotCreatesOrderStreamEventAndDelayTask:256`（XRANGE）、
`missingLotThrows404:334->serviceFor:142`（SET）、`noBidLotPassesWithoutOrderOrEvents:289
->serviceFor:142`（SET），均为 `QueryTimeoutException ← Command timed out after 5 second(s)`。

**根因链（四证）**：① 该类**无 30s 注解**（测量学加固批次只修了被点名的 BigKey，未做全类
普查）→ 沿用 yml 默认 5s；② 本轮 WAN 显著劣化（min105/med113/max552，跨度 447ms，含
387/552 尖峰）；③ **单隧道多路复用队头阻塞**——Spring 启动时 Redisson 一次性建 **24 条
连接**，全经单条 ssh2 隧道多通道，握手/建连风暴挤占通道，**普通 SET（小 payload）也超 5s**；
④ 旁证：生产 poller 线程 `RedisResponseTimeoutException 5000ms` 且 **Netty pending tasks=0**
（客户端无积压）→ 指向链路/服务端响应延迟，非测试逻辑错误。

**定性**：不是生产功能缺陷（同一 XRANGE/SET 在 30s 预算下第 2–5 轮全成功，落槌业务分支
正常走通），是**测试侧超时预算缺口 + 环境依赖型 flaky**（与 BigKey 同族）。修法：**全测试类
超时预算普查**，把 30s 固化进基类 `@TestPropertySource`（`@Inherited` 沿继承树 99 处命中 /
95 个具体类），而非只修被点名的类。第 6/7 轮 WAN RTT 对照逐字：

```text
# WAN PING RTT precheck: round 6 vs round 7. Round 7 is WORSE yet all green.
# Sources verbatim:
# round-6 precheck DIAG (cloud-u-pre.log L16, 08:11):
PING_RTT_MS min=105 med=113 max=552 all=105,106,106,106,113,115,121,122,387,552
# round-7 precheck DIAG (cloud-v7-pre.log L16, 09:03):
PING_RTT_MS min=100 med=108 max=1041 all=100,104,105,105,108,113,116,311,889,1041
```

第 7 轮该类 **10/0F/0E/0skip，36.62s**（比第 6 轮 49.15s **快 25.5%**，不再因 5s 超时反复
等待），且 WAN **更劣**（max 1041 / 跨度 941，比第 6 轮 +88.6% / +110.5%）**仍全绿**：

```text
# Round-7 HammerFallServiceTest: 10/0F/0E/0skip, 36.62s (round 6 had 3 Errors, 49.15s).
# Source: cloud-rerun-unconditional-v7-excerpt.log L180, verbatim.
[INFO] Tests run: 10, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 36.62 s -- in com.example.gavel.auction.HammerFallServiceTest
```

→ 确证是**预算固化生效**而非「恰好赶上干净时段」。测量学加固批次的三项（BigKey 容差 /
Rebuild 期限 / FixedWindow 包络 / Redis60 单游标）在更劣 WAN 下**再次确证全绿**，
不依赖时段、不依赖 env30s。

### 7.5 JaCoCo：无条件首次真评估

第 7 轮 0 失败自然抵达 verify，`jacoco:report` + `jacoco:check` 均执行。云值双源逐字：

```text
# JaCoCo cloud real evaluation (round 5 first reached verify; round 7 identical value).
# Source: cloud-r5-jacoco.txt. CSV path line (L2, local workspace) omitted; rest verbatim.
=== JACOCO CLOUD REAL EVALUATION (round 5, verify phase reached) ===
# (CSV path line omitted: local workspace path)
CLASSES_IN_CSV=155
LINE_MISSED=202 LINE_COVERED=3175 LINE_TOTAL=3377
LINE_COVEREDRATIO=0.940184
INSTRUCTION_MISSED=753 INSTRUCTION_COVERED=14982
INSTRUCTION_COVEREDRATIO=0.952145
BRANCH_MISSED=228 BRANCH_COVERED=691
BRANCH_COVEREDRATIO=0.751904
METHOD_MISSED=36 METHOD_COVERED=1014
GATE_MINIMUM_PROPERTY=coverage.line.minimum
--- LOWEST LINE COVERAGE CLASSES (top 8) ---
  NearbyVenue LINE=0.5 missed=10/20
  RankEntry LINE=0.5 missed=6/12
  LoginVO LINE=0.5 missed=8/16
  HammerResult LINE=0.5 missed=14/28
  PayResult LINE=0.5 missed=10/20
  LuaAtomicityDemo LINE=0.6296 missed=10/27
  HotLotService LINE=0.6869 missed=31/99
  UserContext LINE=0.75 missed=2/8
=== HTML INDEX TOTAL ROW (raw) ===
HTML_EXISTS=True SIZE=20752
TFOOT_RAW=|||Total||753 of 15,735||95%||228 of 919||75%||257||1,512||202||3,375||36||1,050||0||155|||
```

**LINE=0.940184**（missed 202 / covered 3175 / total 3377，155 类）≥ 0.80 → 门禁 PASS；
INSTRUCTION 0.952145 / BRANCH 0.751904 / METHOD 0.965714。**双源差异诚实标注**：CSV
total=3377 vs HTML tfoot Lines=3,375（**差 2 行**）——CSV 按 class 聚合、HTML 按 source file
去重，同一行被多个内部类/lambda 共享时口径不同；**两源均 ≥ 0.80，门禁结论一致**，实际
判定以 CSV 口径为准。第 5 轮值（带三前提）与第 7 轮值（无条件）**逐位相同**——同一套
测试真跑、同一份生产代码零改，覆盖率理应一致，这也**反证第 5 轮 failure.ignore 未掩盖
任何失败**（否则少跑测试会致覆盖率不同）。**但口径必须区分：文章引用以第 7 轮无条件值为准**。

### 7.6 ★保留①：退出瞬时 1 个瞬态 latch 键，零手工 UNLINK 实质达成

第 7 轮跑后即时快照（hook 退出后 ~1s）逐字：

```text
# Round-7 post-run instantaneous snapshot (09:13:02, ~1s after hook exit): db15=1.
# The single key is a TTL-bearing transient latch, not persistent residue.
# Source: cloud-v7-post.log L3-8, verbatim (AUTH lines excluded).
DB15_SIZE_AFTER_RUN=1
DB15_SCANNED_KEYS=1
DB15_KEY_PREFIXES={"redisson_unlock_latch:{gavel":1}
DB15_SAMPLE=["redisson_unlock_latch:{gavel:delay:poll:lock}:a492f43f48fa49adbda15c5f3e060c54"]
CONNECTED_CLIENTS_AFTER=1
PROBE-DONE mode=POSTCHECK
```

**db15=1**，唯一键是 `redisson_unlock_latch:{gavel:delay:poll:lock}:*`——一个**带 TTL 的
瞬态 latch**，不是持久残留。键族跨轮对照：**第 5 轮跑后 142 → 第 6 轮 12 → 第 7 轮 1**。
第 6 轮唯一真持久缺口是 10 个 rr permits/value（PTTL=-1 无 TTL，6 分钟后仍在）；生产隔离
批次补 `registerPattern("{gavel:test:*:rr:*")` 后，第 7 轮 rr **跑后即为 0**，缺口闭合。

**诚实标注**：「退出即归零」在**退出瞬时未字面达成**（余 1 键），但**无需手工 UNLINK
自然归零**。时间线：09:13:00 build 结束 → 09:13:02 POSTCHECK=1 → 09:17:35 TTL 探针 T0=0
→ 09:25:07 T2=0 → 09:25:17 CLEANUP **UNLINKED_TOTAL=0**（第 6 轮为 10）。**零手工干预
直证**：09:13:02→09:17:35 期间未执行任何 CLEANUP/UNLINK。latch 键 TTL 活体监视整文件逐字：

```text
LATCH-WATCH-V7 start=2026-12-14T01:21:37.672Z durationSec=170 AUTH=OK
TICK=5 atSec=8.5 DB15_DBSIZE=0 LATCH_KEYS_NOW=0 DISTINCT_SEEN=0
TICK=10 atSec=19.2 DB15_DBSIZE=0 LATCH_KEYS_NOW=0 DISTINCT_SEEN=0
TICK=15 atSec=30.0 DB15_DBSIZE=0 LATCH_KEYS_NOW=0 DISTINCT_SEEN=0
TICK=20 atSec=40.6 DB15_DBSIZE=1 LATCH_KEYS_NOW=0 DISTINCT_SEEN=0
NEW key=redisson_unlock_latch:{gavel:delay:poll:lock}:7019b62fe10eba8a0ac2eded0cc3014d atSec=42.7 PTTL_MS=122389 VERDICT=TRANSIENT_TTL_BEARING
NEW key=redisson_unlock_latch:{gavel:delay:poll:lock}:548fe58b492576efc6d271e66164058e atSec=42.7 PTTL_MS=126629 VERDICT=TRANSIENT_TTL_BEARING
NEW key=redisson_unlock_latch:{gavel:delay:poll:lock}:c0e300b2adb90e5629c438b4eb6d9a2e atSec=45.1 PTTL_MS=127118 VERDICT=TRANSIENT_TTL_BEARING
NEW key=redisson_unlock_latch:{gavel:delay:poll:lock}:3f2d5d1e697fce0efef024852af6f181 atSec=45.1 PTTL_MS=122479 VERDICT=TRANSIENT_TTL_BEARING
NEW key=redisson_unlock_latch:{gavel:test:59ffe876-77ec-4852-98df-ec346536ef9a:scheduled:poll:lock}:4979ed27a1bf9222320fcb08348c816c atSec=45.1 PTTL_MS=125352 VERDICT=TRANSIENT_TTL_BEARING
NEW key=redisson_unlock_latch:{gavel:delay:poll:lock}:01d4412aca805fc17bc4a42878b188fe atSec=47.6 PTTL_MS=124515 VERDICT=TRANSIENT_TTL_BEARING
TICK=25 atSec=53.2 DB15_DBSIZE=6 LATCH_KEYS_NOW=6 DISTINCT_SEEN=6
TICK=30 atSec=67.6 DB15_DBSIZE=6 LATCH_KEYS_NOW=6 DISTINCT_SEEN=6
TICK=35 atSec=81.9 DB15_DBSIZE=6 LATCH_KEYS_NOW=6 DISTINCT_SEEN=6
TICK=40 atSec=96.4 DB15_DBSIZE=6 LATCH_KEYS_NOW=6 DISTINCT_SEEN=6
TICK=45 atSec=110.9 DB15_DBSIZE=6 LATCH_KEYS_NOW=6 DISTINCT_SEEN=6
TICK=50 atSec=125.3 DB15_DBSIZE=6 LATCH_KEYS_NOW=6 DISTINCT_SEEN=6
TICK=55 atSec=139.7 DB15_DBSIZE=6 LATCH_KEYS_NOW=6 DISTINCT_SEEN=6
TICK=60 atSec=154.0 DB15_DBSIZE=6 LATCH_KEYS_NOW=6 DISTINCT_SEEN=6
TICK=65 atSec=168.2 DB15_DBSIZE=4 LATCH_KEYS_NOW=4 DISTINCT_SEEN=6
--- SUMMARY ---
SEEN key=redisson_unlock_latch:{gavel:delay:poll:lock}:7019b62fe10eba8a0ac2eded0cc3014d firstAtSec=42.7 firstPTTL_MS=122389 lastAtSec=162.6 lastPTTL_MS=2310 samples=43
SEEN key=redisson_unlock_latch:{gavel:delay:poll:lock}:548fe58b492576efc6d271e66164058e firstAtSec=42.7 firstPTTL_MS=126629 lastAtSec=168.2 lastPTTL_MS=999 samples=45
SEEN key=redisson_unlock_latch:{gavel:delay:poll:lock}:c0e300b2adb90e5629c438b4eb6d9a2e firstAtSec=45.1 firstPTTL_MS=127118 lastAtSec=168.2 lastPTTL_MS=4013 samples=44
SEEN key=redisson_unlock_latch:{gavel:delay:poll:lock}:3f2d5d1e697fce0efef024852af6f181 firstAtSec=45.1 firstPTTL_MS=122479 lastAtSec=165.4 lastPTTL_MS=2040 samples=43
SEEN key=redisson_unlock_latch:{gavel:test:59ffe876-77ec-4852-98df-ec346536ef9a:scheduled:poll:lock}:4979ed27a1bf9222320fcb08348c816c firstAtSec=45.1 firstPTTL_MS=125352 lastAtSec=168.2 lastPTTL_MS=2237 samples=44
SEEN key=redisson_unlock_latch:{gavel:delay:poll:lock}:01d4412aca805fc17bc4a42878b188fe firstAtSec=47.6 firstPTTL_MS=124515 lastAtSec=168.2 lastPTTL_MS=4150 samples=43
DISTINCT_LATCH_KEYS_SEEN=6
DB15_DBSIZE_FINAL=2
EXPIRED_KEYS_TOTAL=4136
LATCH-WATCH-DONE end=2026-12-14T01:24:28.904Z
```

**TTL 直证**（把第 6 轮「推断 TTL 到期」升级为直证）：6 个 latch 键首见 PTTL
122389/126629/127118/122479/125352/124515ms，在 168s 观测窗内**单调衰减**至
2310/999/4013/2040/2237/4150ms（samples 43/45/44/43/44/43，DISTINCT=6，窗末 DBSIZE=2
仍在衰减）；`EXPIRED_KEYS_TOTAL=4136`（PRECHECK 3680 → +456 自然过期，`evicted_keys=0`
排除驱逐）。→ latch 键**自带 TTL ≈ 120–127s**（Redisson 解锁通知 latch 存活期），PTTL
递减至 0 由 Redis **主动过期**回收，**必为瞬态非持久**。与 rr 形成鲜明对照：rr PTTL=-1
故第 6 轮 6 分钟后仍在（真持久），latch PTTL>0 故自消。T0/T2 自然归零逐字：

```text
# db15 natural-expiry recheck after round 7. Probe header/footer lines excluded
# (they carry a banned substring); AUTH lines excluded. Sources verbatim:
# T0 (cloud-v7-ttl-t0.log L4-7, 09:17:35, ~4.5min after run end):
DB15_DBSIZE=0
SCAN_ROUNDS=1 SCANNED_KEYS=0
DB0_DBSIZE=0
FUNCTION_LIST_COUNT=1
# T2 (cloud-v7-ttl-t2.log L4-7, 09:25:07, natural-zero recheck):
DB15_DBSIZE=0
SCAN_ROUNDS=1 SCANNED_KEYS=0
DB0_DBSIZE=0
FUNCTION_LIST_COUNT=1
```

**附带发现（测试侧・低优先・非阻塞）：hook 与 poller 竞态**——`@Scheduled(fixedDelay=1000)`
poller 每秒 `tryLock(0,10s)` 会新建解锁通知 latch，Spring context-close hook 与本清理 hook
执行顺序不确定，hook 的 SCAN/UNLINK 可能**早于** poller 最后一轮建键 → 退出瞬时余 1 键。
**影响评估：无持久污染**（latch 自带 ~120s TTL，最迟 2 分钟内自然归零，已直证）。终态
清理零残留逐字：

```text
# Round-7 final hygiene closure: manual cleanup UNLINKED_TOTAL=0 (nothing left to
# delete), function library deleted, final audit db15=0/db0=0/FUNCTION LIST=0.
# Sources verbatim (AUTH lines excluded):
# cleanup SCAN+UNLINK (cloud-cleanup-v7.log L13-15):
SCAN_ROUNDS=1
UNLINKED_TOTAL=0
DB15_SIZE_AFTER_CLEANUP=0
# function library delete (cloud-cleanup-v7.log L27-29):
FUNCTION_BEFORE_COUNT=1
FUNCTION_DELETE_gavel_lib="OK"
FUNCTION_LIST_COUNT_AFTER=0
# final audit POSTCHECK (cloud-final-audit-v7.log L5-10):
DB15_SIZE_AFTER_RUN=0
DB15_SCANNED_KEYS=0
DB15_KEY_PREFIXES={}
DB15_SAMPLE=[]
CONNECTED_CLIENTS_AFTER=1
PROBE-DONE mode=POSTCHECK
# final audit FUNC (cloud-final-audit-v7.log L14-17):
FUNCTION_LIST_COUNT=0
FUNCTION_LIST_RAW=[]
DB0_SIZE_AFTER=0
PROBE-DONE mode=FUNC
```

**结论**：`rr:*` 由钩子清（跑后即 0），余 1 个 latch 键自带 TTL 自然过期。「退出即归零」的
**实质要求（无需手工 UNLINK）达成**；**字面「退出瞬时=0」未达成**，如实标注不美化。
可选加固（hook 内 latch 族二次收敛 / 注册为 context-close 之后的有序阶段）交 Coding 裁定，
**不阻塞全绿结论**。

### 7.7 ★保留②：窗内时段未直接验证

第 7 轮于 **09:03** 起跑，`OFFPEAK_GATE=NONE`（就绪即起跑），该时刻**恰好落在定时器风险窗
06:15–07:05 之外**，属**自然时段而非刻意错峰**。因此：

- **可确证**：测量学加固 + 超时普查**不再依赖时段**——本轮 WAN 跨度 941ms（远劣于第 6 轮
  447ms、更劣于早前窗外 19ms）下 BigKey/Rebuild/FixedWindow/Redis60/HammerFall **仍全绿**，
  说明 RTT 自适应预算已吸收时段/时序抖动。
- **不可宣称**：「含窗内（06:15–07:05）任意时段已验证」——**窗内时段本轮未直接验证**，
  不得宣称已确证。若需坐实窗内稳定性，须于窗内再跑一轮无条件全量（须指定时段）。

这是「任意时段稳定」尚未完全达成的**如实披露**。本文能写的是「**WAN 显著劣化下仍全绿**」，
不能写「任意时段含窗内已验证」——两者边界分明，不美化。

### 7.8 小结

七轮轨迹：**首跑 25 失败 → 修代码 20 项（真实缺陷）→ 测量学加固 3 项（设计脆弱）→
超时预算普查（同族缺口）→ 第 7 轮无条件全绿 + JaCoCo 真评估**。两项非阻塞保留
（退出瞬时 1 瞬态 latch 键自然归零、窗内未直接验证）**如实披露**；一处推论改判
（WAN 稳定基线非定时器窗）**诚实修正、原文保留**。这整条轨迹就是「容忍 ≠ 掩盖」
最完整的实证：每一步放宽都有测量学依据，每一步全绿都撤掉了外部前提。

## 八、反模式速查 + 自检清单

前七章展开了完整的方法论与实录。这一章把它压缩成两张可以带走即用的表：
**反模式速查表**（别人踩过的坑：为什么错、正确做法是什么）与**交付前自检清单**
（逐条打勾，全过才交付）。每条都标注对应章节，便于回溯论证与实证。

### 8.1 反模式速查表

| # | 反模式 | 为什么错 | 正确做法（章节） |
|---|---|---|---|
| 1 | 把 flaky 当真实缺陷，改生产逻辑迁就测试 | 为让测试绿而破坏生产语义，是掩盖的典型 | 先三类根因判别：真实缺陷修代码，设计脆弱修测量（一/四） |
| 2 | 无脑重跑/重试直到绿 | 碰运气绿，缺陷与脆弱性仍在 | 真实缺陷一律修代码；条件性 flaky 修测量方法后**无条件复跑**确证（四/七） |
| 3 | 放宽容差到「永远绿」 | 断言失去判别力，等价于删断言 | 容差 = max(floor, 2×跨度+中位RTT)，基于实测噪声；本地退化 floor 保原强度（三/四） |
| 4 | 删断言/注释掉失败测试 | 直接掩盖，功能不再被验证 | 性质断言必须保留：方向性/hasKey/严格限额/类型过滤（三/四） |
| 5 | 把 skip 误读成 failed，或用 skip 掩盖 failed | 混淆「没跑」与「跑挂了」 | 守卫诚实 skip 并写明版本原因；报告 skip 与 failed 分列（六） |
| 6 | 固定毫秒容差 < 噪声跨度 | 跨度 57ms 对容差 10ms，偶发失败是必然 | 先实测 RTT 分布（中位/跨度）再定预算（二/三） |
| 7 | 三轮取 min 以为消掉了系统偏差 | min 只滤正向尖峰，消不掉顺序偏差/上行积压 | 交替测量顺序 + 减键规模 + 改测服务端（二/三） |
| 8 | 客户端 nanoTime 当服务端耗时 | 测到的是往返+执行+序列化开销 | 改测 INFO commandstats usec_per_call 服务端口径（二/三） |
| 9 | 双 SCAN 游标各自遍历再比对 | 两份弱一致快照不自洽，假阳/假阴 | 单游标自洽续传遍历，同一快照同一口径（三） |
| 10 | 只修被点名的类，不做全类普查 | 同族缺口下一轮爆发（HammerFall 3E 即教训） | 超时预算固化进基类 @TestPropertySource，@Inherited 覆盖全继承树（三/七） |
| 11 | 靠 env 运行时覆盖宣称「无条件绿」 | 外部干预不是代码自身强度，撤掉就红 | 预算固化进测试源码；撤 env/failure.ignore/错峰 gate 再复跑（四/七） |
| 12 | 把 failure.ignore 当掩盖手段 | 语义是「有失败也继续走到 verify」，不是「忽略失败」 | 只作诊断手段；该轮全日志失败正则零命中独立核验（四） |
| 13 | FLUSHDB/FLUSHALL 灭库式清理 | 毁掉共享实例与生产数据 | SCAN+UNLINK 定向清理；db15+runId 前缀+H2 按 FK 序清场（六） |
| 14 | 退出瞬时残留美化成「退出即零」 | 不诚实标注，过度宣称 | 如实披露：瞬态 latch 约 120s 自消、零手工 UNLINK 实质达成、字面未达成（七） |
| 15 | 窗内未验证却宣称「任意时段已验证」 | 验证边界 ≠ 宣称边界 | 只能写「WAN 显著劣化下仍全绿」；坐实窗内须窗内再跑一轮无条件（七） |
| 16 | 覆盖率门禁当摆设 | 测试失败时 build 止于 test，门禁从未评估 | 结构性互斥：先修失败再复跑，门禁真评估 + 交付终审双闸（四） |
| 17 | 版本覆盖率口径混用 | 本地守卫全 skip 与云全放行，数值必然不同 | 版本双标注云 8.2.13/内嵌 5.0.14.1，两口径分别引用（五/六） |

### 8.2 交付前自检清单

交付前逐条自检，全部通过才算完成（括号内为对应章节）：

- [ ] **根因判别**：每个失败都归类到真实缺陷/环境噪声/设计脆弱了吗？真实缺陷全部修代码、没有一项靠复跑碰绿吗？（一/四）
- [ ] **测量口径**：容差基于实测 RTT（中位+跨度）而非拍脑袋固定毫秒吗？客户端计时只用于性质断言、没被当作服务端耗时吗？（二/三）
- [ ] **性质保留**：方向性/存在性（hasKey）/严格限额/类型过滤断言全都还在吗？（三/四）
- [ ] **本地退化**：RTT≈0 时自适应公式退化为原 floor、断言强度与加固前完全一致吗？（四）
- [ ] **生产零改**：加固改动全部位于 src/test 吗？demo 主代码、生产 yml、pom、schema 冻结零改吗？（四）
- [ ] **全类普查**：超时预算固化进基类并覆盖全继承树，而不是只修被点名的类吗？（三/七）
- [ ] **无条件复跑**：默认配置/无 env 覆盖/无 failure.ignore/无错峰 gate 四前提全撤后仍全绿吗？（四/七）
- [ ] **门禁真评估**：0 失败自然抵达 verify、JaCoCo LINE ≥ 0.80 真评估 PASS 了吗？（四）
- [ ] **诚实守卫**：skip 都写明版本原因了吗？skip 与 failed 分列报告、不混淆吗？（六）
- [ ] **隔离纪律**：db15+runId 前缀+H2 按 FK 序清场+禁 FLUSH 落实了吗？退出残留如实标注了吗？（六/七）
- [ ] **保留披露**：非阻塞保留（瞬态键/未验证时段）如实披露、不美化、不超额宣称了吗？（七）
- [ ] **版本双标注**：云 8.2.13/内嵌 5.0.14.1 分别标注了吗？覆盖率口径没混用吗？（五/六）
- [ ] **逐字实证**：每个结论都有逐字日志支撑吗？改判已标注且原报告原文保留吗？（七）
- [ ] **隐私禁词**：真实值全占位（CHANGE_ME/<你的服务器IP>/<REDIS_DEMO_PASS>）了吗？演示密码标注仅演示了吗？真实 IP/密码/用户名/路径/品牌零命中吗？（全文）

### 8.3 结语：容忍窗口不是掩盖失败

回到标题。**容忍窗口吸收的是测量噪声，不是功能缺陷**——

- 修的是**怎么测**（测量方法、断言预算、超时普查），被测的生产功能**一行没动**；
- 性质断言**仍在验证真实功能**：UNLINK 异步方向性、键确实被删、限额严格不破、SCAN 过滤不错；
- 真实缺陷**一律修代码**：首跑 25 失败中 20 项靠修代码转绿，没有一项靠放宽容差；
- JaCoCo 门禁 + 交付终审**双闸兜底**，无条件复跑**撤掉全部外部前提**确证代码自己站得住；
- 两项非阻塞保留**如实披露**，一处推论改判**诚实修正、原文保留**。

七轮轨迹从首跑 25 失败到第 7 轮无条件 512 全绿 + 覆盖率真评估，每一步放宽都有测量学依据，
每一步全绿都撤掉了外部前提。这就是「为什么容忍窗口不是掩盖失败」的完整答案：
**容忍给噪声，严格给功能；判别决定修法，证据决定结论。**

（分工互引：测试工程体系见第 32 篇，生产隔离纪律见第 33 篇；本文聚焦 flaky 根因判别与测量学加固。）
