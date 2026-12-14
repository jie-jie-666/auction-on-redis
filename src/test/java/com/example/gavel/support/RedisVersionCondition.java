package com.example.gavel.support;

import org.junit.jupiter.api.extension.ConditionEvaluationResult;
import org.junit.jupiter.api.extension.ExecutionCondition;
import org.junit.jupiter.api.extension.ExtensionContext;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 【文章 27-16】版本守卫执行条件：连上目标 Redis 取真实版本，低于要求即 skip。
 *
 * <p>业务作用：@RequiresRedisVersion("7.4") 的测试在 5.0.14 内嵌实例上
 * 自动跳过并写明原因（"需要 ≥7.4，实际 5.0.14"），在云端 7.x 上正常执行。
 * 跳过不是失败——报告里呈现为 skipped，读者能分清"没跑"与"跑挂了"。
 *
 * <p>语法机制：ExecutionCondition 是 JUnit5 的容器/测试级闸门，
 * evaluateExecutionCondition 返回 disabled 即跳过。版本经 INFO server
 * 的 redis_version 行解析；结果按 host:port 做 JVM 级缓存
 * （ConcurrentHashMap.computeIfAbsent 原子填充），同一实例只探测一次，
 * 几十个测试类不会反复发 INFO。
 *
 * <p>连不上也 skip（而非报错）：守卫语义是"环境不满足就不跑"，
 * 目标不可达属于环境不满足；原因里带上坐标与异常信息供排查。
 */
public class RedisVersionCondition implements ExecutionCondition {

    /** JVM 级版本缓存：key=host:port，value=redis_version 原文（如 5.0.14） */
    private static final Map<String, String> VERSION_CACHE = new ConcurrentHashMap<>();

    /** 从 INFO server 输出中提取版本号：redis_version:7.4.1 */
    private static final Pattern VERSION_PATTERN =
            Pattern.compile("redis_version:([0-9]+(?:\\.[0-9]+)*)");

    /**
     * 【文章 27-16】闸门主逻辑：找注解 → 探版本 → 比较 → 放行/跳过。
     * 未声明注解的元素默认放行（守卫是可选声明，不是全局强制）。
     */
    @Override
    public ConditionEvaluationResult evaluateExecutionCondition(ExtensionContext context) {
        RequiresRedisVersion requirement = context.getElement()
                .map(element -> element.getAnnotation(RequiresRedisVersion.class))
                .orElse(null);
        if (requirement == null) {
            return ConditionEvaluationResult.enabled("未声明 @RequiresRedisVersion，默认放行");
        }
        String required = requirement.value();
        String host = RedisCoordinates.host();
        int port = RedisCoordinates.port();
        String actual;
        try {
            actual = VERSION_CACHE.computeIfAbsent(host + ":" + port,
                    key -> fetchVersion(host, port));
        } catch (RuntimeException e) {
            return ConditionEvaluationResult.disabled(
                    "无法探测 Redis 版本（" + host + ":" + port + "）：" + e.getMessage() + "，跳过");
        }
        if (compareVersions(actual, required) >= 0) {
            return ConditionEvaluationResult.enabled(
                    "Redis " + actual + " 满足最低要求 " + required);
        }
        return ConditionEvaluationResult.disabled(
                "需要 Redis >= " + required + "，实际 " + actual
                        + "（" + host + ":" + port + "），跳过");
    }

    /**
     * 【文章 27-16】真实探测：INFO server → 正则提取 redis_version。
     * computeIfAbsent 的映射函数不允许抛受检异常，IOException 包装为
     * UncheckedIOException 上抛，由闸门统一转为 disabled。
     */
    private static String fetchVersion(String host, int port) {
        try (RespClient client = new RespClient(host, port, RedisCoordinates.password(), 0)) {
            String info = client.infoServer();
            Matcher matcher = VERSION_PATTERN.matcher(info);
            if (matcher.find()) {
                return matcher.group(1);
            }
            throw new IOException("INFO server 输出中未找到 redis_version");
        } catch (IOException e) {
            throw new UncheckedIOException("连接 " + host + ":" + port + " 失败: " + e.getMessage(), e);
        }
    }

    /**
     * 【文章 27-16】版本号比较：按点分段逐段数值比较，缺段补 0。
     * 返回正数=a 更新，0=相等，负数=a 更旧。
     * 不能用字符串 compareTo："10.0" 会排在 "9.0" 前面（字典序陷阱）。
     */
    public static int compareVersions(String a, String b) {
        String[] left = a.split("\\.");
        String[] right = b.split("\\.");
        int length = Math.max(left.length, right.length);
        for (int i = 0; i < length; i++) {
            int l = i < left.length ? Integer.parseInt(left[i]) : 0;
            int r = i < right.length ? Integer.parseInt(right[i]) : 0;
            if (l != r) {
                return Integer.compare(l, r);
            }
        }
        return 0;
    }
}