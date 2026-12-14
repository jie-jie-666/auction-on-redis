package com.example.gavel.support;

import org.junit.jupiter.api.extension.ConditionEvaluationResult;
import org.junit.jupiter.api.extension.ExecutionCondition;
import org.junit.jupiter.api.extension.ExtensionContext;

/**
 * 【文章 27-16】external 可达性类级闸门：云不可达时整类跳过，容器根本不加载。
 *
 * <p>业务作用：为什么不能只在 @BeforeAll 里做可达性假设——SpringExtension
 * 的 beforeAll 回调先于用户 @BeforeAll 执行，测试容器那时已在加载：
 * Spring Session 启动即发 CONFIG SET（ConfigureNotifyKeyspaceEventsAction），
 * 云不可达会在容器 refresh 阶段抛连接异常，整类报 error 而非 skipped，
 * 恰好违背"不可达要体面跳过"的守卫语义。ExecutionCondition 的评估时机
 * 早于一切 BeforeAll 回调（包括 SpringExtension），在这里 disabled
 * 就能把容器加载整个拦下——这是本闸门必须存在的根本原因。
 *
 * <p>分工（三道闸门各司其职）：
 * <ol>
 *   <li>本闸门管"external 目标可达吗"——不可达整类 skipped；</li>
 *   <li>@RequiresRedisVersion 管"版本够吗"——读实际云版本决定守卫放行；</li>
 *   <li>默认（非 external）模式本闸门恒放行，内嵌跑行为零变化。</li>
 * </ol>
 *
 * <p>语法机制：经 AbstractEmbeddedRedisTest 基类 @ExtendWith 注册，
 * JUnit 沿继承树发现扩展——子类零改动自动获得闸门。可达性结论由
 * ExternalRedisGuard JVM 级缓存，全量跑只探一次 2s。
 */
public class ExternalProfileCondition implements ExecutionCondition {

    /**
     * 【文章 27-16】闸门主逻辑：非 external 放行；external 不可达 disabled
     * （原因带坐标供排查）；可达放行并输出版本横幅（证据按实际版本标注）。
     */
    @Override
    public ConditionEvaluationResult evaluateExecutionCondition(ExtensionContext context) {
        if (!ExternalRedisGuard.isExternalMode()) {
            return ConditionEvaluationResult.enabled("默认 profile：内嵌 Redis，external 闸门不干预");
        }
        if (!ExternalRedisGuard.externalReachable()) {
            return ConditionEvaluationResult.disabled(
                    "external 目标 Redis " + ExternalRedisGuard.redisHost() + ":"
                            + ExternalRedisGuard.redisPort()
                            + " 未配置或 2s 内不可达，整类跳过（容器不加载）");
        }
        ExternalRedisGuard.announceVersionOnce(
                ExternalRedisGuard.redisHost(), ExternalRedisGuard.redisPort());
        return ConditionEvaluationResult.enabled(
                "external 目标可达，放行（版本守卫按实际云版本另行评估）");
    }
}