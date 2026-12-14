package com.example.gavel.demo.cache;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 【文章 27-10】KeysBlockingDemo 纯单元测试：阻塞推演模型 + 平台禁手拒绝。
 *
 * <p>★纪律：本测试<b>全程零 Redis 交互</b>——被测类本身不持有任何
 * Redis 客户端句柄（无参构造），测试只断言纯算术推演与异常拒绝行为，
 * 绝不发起 KEYS 命令（云侧已禁用，内嵌实例上也不触发）。
 * 这正是反例测试的正确形态：危险命令的"讲解"不需要真实执行。
 *
 * <p>验证什么：
 * <ol>
 *   <li>数量级模型：10 万键 ≈ 20ms、100 万键 ≈ 200ms、1000 万键 ≈ 2s——
 *       把"KEYS 会卡多久"从模糊恐惧变成可计算的数量级；</li>
 *   <li>向上取整：不足 1ms 也按 1ms 报（阻塞不存在零成本，宁可高估）；</li>
 *   <li>防御分支：0/负数键数按 0 处理，不抛异常不产生负时长；</li>
 *   <li>禁手拒绝：keysCommandIsForbidden 抛 UnsupportedOperationException
 *       且提示文案指路 SCAN——把平台纪律做成可测的代码行为。</li>
 * </ol>
 *
 * <p>为什么纯 JUnit 而非 Spring 集成：被测类零依赖，起容器纯属浪费；
 * 也不需要 EmbeddedRedisExtension——没有 Redis 交互就没有共享实例的生命周期问题。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：KEYS 阻塞推演模型 + 平台禁手拒绝，对应"KEYS 是
 *       生产禁手"的量化依据：10 万键≈20ms/100 万≈200ms/1000 万≈2s，
 *       把"卡多久"从模糊恐惧变可计算数量级；向上取整不足 1ms 按 1ms 报；
 *       0/负数归零防御；keysCommandIsForbidden 抛 UnsupportedOperationException
 *       且文案指路 SCAN。</li>
 *   <li><b>②怎么测</b>：纯 JUnit 零 Redis 交互——被测类无参构造零依赖直接
 *       new；模型常量 KEYS_PER_MILLI=5000 三档精确断言；ceil 边界
 *       1→1/5000→1/5001→2；Long.MIN_VALUE 归零；异常类型 + 消息含
 *       SCAN/禁手双断言。无容器、无内嵌实例、无清场需求。</li>
 *   <li><b>③为什么可以这样测</b>：★纪律——全程零 Redis 交互绝不发起 KEYS
 *       （云已禁、内嵌也不触发），危险命令的"讲解"不需真实执行，这是
 *       反例测试的正确形态；纯算术确定性（(n+d-1)/d 整数 ceil）可精确
 *       断言无需容忍；宁可高估（阻塞不存在零成本）；garbage in 不产生
 *       garbage out（负时长）；拒绝而指路才能把纪律转化为正确行为。</li>
 * </ul>
 */
class KeysBlockingDemoTest {

    /** 被测类无参构造零依赖：直接 new，无需容器（这本身就是纪律的体现） */
    private final KeysBlockingDemo demo = new KeysBlockingDemo();

    /**
     * 【文章 27-10】数量级推演：三档键规模的阻塞时长估算。
     *
     * <p>模型常量 KEYS_PER_MILLI=5000（每键约 0.2 微秒）：
     * 10 万键 → 20ms、100 万键 → 200ms、1000 万键 → 2000ms。
     * 对"平均命令耗时微秒级"的 Redis，200ms 全局停顿意味着
     * 数万条排队请求超时——这就是 KEYS 成为生产禁手的量化依据。
     */
    @Test
    void estimatesBlockingMillisByOrderOfMagnitude() {
        assertThat(demo.estimateKeysBlockingMillis(100_000L)).isEqualTo(20L);
        assertThat(demo.estimateKeysBlockingMillis(1_000_000L)).isEqualTo(200L);
        assertThat(demo.estimateKeysBlockingMillis(10_000_000L)).isEqualTo(2000L);
    }

    /**
     * 【文章 27-10】向上取整边界：(n + d - 1) / d 整数 ceil 的标准写法。
     *
     * <p>1 键 → 1ms（不足 1ms 按 1ms 报）；恰好 5000 键 → 1ms；
     * 5001 键 → 2ms（多一键进下一毫秒档）。安全估算宁可高估不可低估。
     */
    @Test
    void roundsUpSubMillisecondCost() {
        assertThat(demo.estimateKeysBlockingMillis(1L)).isEqualTo(1L);
        assertThat(demo.estimateKeysBlockingMillis(5_000L)).isEqualTo(1L);
        assertThat(demo.estimateKeysBlockingMillis(5_001L)).isEqualTo(2L);
    }

    /**
     * 【文章 27-10】防御分支：非正键数按 0 处理。
     * 空键空间没有遍历成本；负数是非法输入，模型不抛异常而是归零——
     * 估算工具的容错纪律： garbage in 不产生 garbage out（负时长）。
     */
    @Test
    void nonPositiveKeyCountEstimatesZero() {
        assertThat(demo.estimateKeysBlockingMillis(0L)).isZero();
        assertThat(demo.estimateKeysBlockingMillis(-1L)).isZero();
        assertThat(demo.estimateKeysBlockingMillis(Long.MIN_VALUE)).isZero();
    }

    /**
     * 【文章 27-10】平台禁手拒绝：异常类型 + 指路文案双断言。
     *
     * <p>UnsupportedOperationException 表达"此路不通"；消息必须含 SCAN
     * 指引——拒绝而不指路的异常只会让调用方迷茫，指路才能把纪律
     * 转化为正确行为。全程零 Redis 交互，KEYS 从未被发起。
     */
    @Test
    void keysCommandIsRejectedWithScanGuidance() {
        assertThatThrownBy(demo::keysCommandIsForbidden)
                .isInstanceOf(UnsupportedOperationException.class)
                .hasMessageContaining("SCAN")
                .hasMessageContaining("禁手");
    }
}