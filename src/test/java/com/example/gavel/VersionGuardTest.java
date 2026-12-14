package com.example.gavel;

import com.example.gavel.support.PinnedEmbeddedRedisExtension;
import com.example.gavel.support.RedisVersionCondition;
import com.example.gavel.support.RequiresRedisVersion;
import com.example.gavel.support.RespClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ConditionEvaluationResult;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.ExtensionContext;

import java.io.IOException;
import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.Method;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 【文章 27-16】【复杂】版本守卫行为验证：在 5.0.14 内嵌实例上实证"该跳就跳、该放就放"。
 *
 * <p>验证什么：
 * <ol>
 *   <li>要求 7.4 而实际 5.0.14.1（Windows 内置二进制自报版本）→ disabled，
 *       原因同时含要求值与实际值；</li>
 *   <li>要求 5.0 而实际 5.0.14.1 → enabled；</li>
 *   <li>版本比较按段数值而非字典序（10.0 &gt; 9.9）；</li>
 *   <li>内嵌二进制真实版本确为 5.0 线（INFO server 实证）。</li>
 * </ol>
 *
 * <p>手法：Mockito 伪造 ExtensionContext，把带注解的方法喂给
 * ExecutionCondition 直接求值——不依赖 JUnit 引擎真的跳过测试，
 * 守卫逻辑本身成为被测对象，断言精确到原因文案。
 *
 * <p>为什么强制内嵌（PinnedEmbeddedRedisExtension）：本类断言绑定
 * 内嵌 5.0 线版本（“7.4 守卫必跳、5.0 守卫必放”）——external 路由到
 * 云 8.2 后这些断言反而全错，故无论什么 profile 都起专属内嵌实例。
 *
 * <p>【复杂】复杂点：跨版本语义绑定 + 元测试（测的是「测试守卫」本身）。
 * 复杂在：①断言只在 5.0 线内嵌上成立（「7.4 必跳」在云 8.2 上反而错），
 * Pinned 路由覆写是正确性前提而非可选优化；②Mockito 伪造
 * ExtensionContext 把守卫逻辑本身变成被测对象，不依赖 JUnit 引擎真跳。
 * 读者需注意：版本是段序列非浮点数——字典序（"10.0"&lt;"9.9"）与
 * double 解析（7.10&lt;7.9）都有陷阱，逐段数值比较+缺段补 0 是唯一
 * 正确语义；本类也是 flaky 根因 B 类（external 口令未隔离）的修复
 * 见证者：Pinned 扩展写空串口令属性钉死属性层，防环境变量云口令
 * 回退污染无口令内嵌（ERR Client sent AUTH）。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：版本守卫机制本身——要求 7.4 而实际 5.0.14.1
 *       必 disabled（原因含要求值与实际值）；要求 5.0 必 enabled；
 *       比较算法逐段数值（10.0&gt;9.9、6.2==6.2.0）；内嵌二进制真实
 *       版本确为 5.0 线（INFO 实证）。</li>
 *   <li><b>②怎么测</b>：纯 JUnit + PinnedEmbeddedRedisExtension 强制
 *       专属内嵌；Mockito mock ExtensionContext，反射取带注解靶方法
 *       喂给 RedisVersionCondition 直接求值，断言精确到 disabled 原因
 *       文案；比较算法直调静态方法覆盖边界；RespClient 裸 INFO 实证
 *       二进制版本；坐标从系统属性取（扩展 BeforeAll 已写入）。</li>
 *   <li><b>③为什么可以这样测</b>：直接求值守卫比「观察某测试是否被跳」
 *       更精确——能断言原因文案、能覆盖比较算法边界，守卫逻辑成为
 *       可编程被测对象；mock 的只是 JUnit 上下文接口（纯数据载体），
 *       版本探测仍走真实 INFO——被测的核心判定链路未被桩掉；
 *       Pinned 是语义必需：断言绑定内嵌 5.0 线固有特性，路由到云属于
 *       测错对象；本地默认 512 绿中 37 skipped 正是这套守卫在 5.0.14
 *       内嵌上「该跳就跳」的宏观体现，云端 8.2 上同一套测试 0 skipped
 *       全放行——skip 不是失败，报告里分得清「没跑」与「跑挂了」。</li>
 * </ul>
 */
@ExtendWith(PinnedEmbeddedRedisExtension.class)
class VersionGuardTest {

    /** 守卫靶方法：要求 7.4（内嵌 5.0.14.1 必然不满足） */
    @RequiresRedisVersion("7.4")
    private static void requires74() {
    }

    /** 守卫靶方法：要求 5.0（内嵌 5.0.14.1 满足） */
    @RequiresRedisVersion("5.0")
    private static void requires50() {
    }

    /**
     * 【文章 27-16】低版本跳过：disabled=true，原因含 "7.4" 与 "5.0"，
     * 报告里读者能直接看懂为什么没跑。
     */
    @Test
    void guardSkipsWhenRequirementExceedsActualVersion() throws Exception {
        ExtensionContext context = mock(ExtensionContext.class);
        when(context.getElement()).thenReturn(Optional.<AnnotatedElement>of(method("requires74")));

        ConditionEvaluationResult result =
                new RedisVersionCondition().evaluateExecutionCondition(context);

        assertThat(result.isDisabled()).isTrue();
        // getReason() 返回 Optional<String>：先取值再断言文案
        assertThat(result.getReason().orElse("")).contains("7.4").contains("5.0");
    }

    /** 【文章 27-16】满足要求放行：enabled=true，同一守卫不误伤兼容测试 */
    @Test
    void guardAllowsWhenRequirementSatisfied() throws Exception {
        ExtensionContext context = mock(ExtensionContext.class);
        when(context.getElement()).thenReturn(Optional.<AnnotatedElement>of(method("requires50")));

        ConditionEvaluationResult result =
                new RedisVersionCondition().evaluateExecutionCondition(context);

        assertThat(result.isDisabled()).isFalse();
    }

    /**
     * 【文章 27-16】比较算法单测：逐段数值比较，缺段补 0。
     * 特别覆盖字典序陷阱（"10.0" 字符串比较会小于 "9.9"）。
     */
    @Test
    void versionComparisonIsNumericPerSegment() {
        assertThat(RedisVersionCondition.compareVersions("5.0.14", "7.4")).isNegative();
        assertThat(RedisVersionCondition.compareVersions("7.4.1", "7.4")).isPositive();
        assertThat(RedisVersionCondition.compareVersions("7.4", "7.4")).isZero();
        assertThat(RedisVersionCondition.compareVersions("10.0", "9.9")).isPositive();
        assertThat(RedisVersionCondition.compareVersions("6.2", "6.2.0")).isZero();
    }

    /** 【文章 27-16】内嵌版本实证：INFO server 必须报告 5.0 线版本 */
    @Test
    void embeddedBinaryIsRedis50() throws IOException {
        String host = System.getProperty("spring.data.redis.host");
        int port = Integer.parseInt(System.getProperty("spring.data.redis.port"));
        try (RespClient client = new RespClient(host, port, null, 0)) {
            assertThat(client.infoServer()).contains("redis_version:5.0");
        }
    }

    /** 【文章 27-16】反射取靶方法：注解声明在私有静态方法上，仅供守卫求值用 */
    private static Method method(String name) throws NoSuchMethodException {
        return VersionGuardTest.class.getDeclaredMethod(name);
    }
}