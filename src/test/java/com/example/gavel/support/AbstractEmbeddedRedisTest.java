package com.example.gavel.support;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.TestPropertySource;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * 【文章 27-16】Spring 集成测试基类：一行接入内嵌 Redis 的公共契约。
 *
 * <p>用法：模块的 @SpringBootTest 测试直接 {@code extends AbstractEmbeddedRedisTest}，
 * 不要再自写 @SpringBootTest——注解经 Spring 的注解查找机制沿父类继承，
 * 容器配置（initializers）同样继承。子类只管注入 Bean 写断言。
 *
 * <p>语法机制：@ContextConfiguration(initializers=...) 指定的初始化器
 * 在容器 refresh 前执行，把内嵌 Redis 坐标注入 Environment；
 * @SpringBootTest 默认 webEnvironment=MOCK（不起真实端口），
 * 需要真实 HTTP 的子类可自行叠加 @SpringBootTest(webEnvironment=RANDOM_PORT)
 * 覆盖（注解就近优先）。
 *
 * <p>为什么提供基类而不是让每个测试自写 initializer 引用：
 * 五个模块几十个测试类，接入方式必须收敛为一处——未来换内嵌实现
 * （如升级 Redis 7 二进制）只改 support 包，模块测试零改动。
 *
 * <p>external 可达性闸门（任务26 接线）：@ExtendWith 注册的
 * ExternalProfileCondition 沿继承树对全部子类生效——默认 profile
 * 恒放行（内嵌跑零变化）；external 模式云不可达时整类 skipped
 * 且容器不加载（评估时机早于 SpringExtension，避免容器启动期
 * 连接异常把“体面跳过”变成整类 error）。
 *
 * <p>★timeout=30s 统一超时预算（任务33 全测试类普查，云第6轮 3E 根因）：
 * 云无条件复跑（无 env override）时 HammerFallServiceTest 三例
 * QueryTimeoutException 5s——yml 默认命令超时只有 5s，而 WAN 链路
 * PING 实测 med113/max552/跨度447ms 尖峰，叠加首个 Spring 上下文类
 * Redisson 建 24 连接与 Lettuce 共用单条 ssh2 隧道的队头阻塞
 * （建连风暴挤占 forwardOut 通道，小 payload SET 也能超 5s）。
 * 第2-5轮被 env 注入 30s 掩盖，去 env 即暴露：超时预算必须固化进
 * 测试自身而非依赖运行环境。收敛到基类一处：@TestPropertySource 是
 * @Inherited，沿继承树对全部 Spring 测试子类生效（含 HammerFall/
 * DealStream/各 controller/service/demo），新增测试类继承即自动获得
 * 同款预算，杜绝「只修被点名类、下次尖峰命中另一未加固类」的遗漏。
 * inlined 属性优先级最高（&gt;环境变量&gt;yml），同时传导两条客户端：
 * Lettuce 经 RedisConfig 属性绑定、Redisson 经 starter 自动装配读
 * spring.data.redis.timeout（RedissonConfig 注释实证）——poller 线程
 * 的 RedisResponseTimeoutException 5000ms 一并消除。30s 只是上限：
 * 本地内嵌命令亚毫秒级，行为零变化；不改 yml、不动生产超时语义。
 * 普查边界：纯 JUnit 手动建 LettuceConnectionFactory 的类
 * （LuaScriptCacheDemoTest/LuaFunctionsDemoTest）不走 Spring 属性绑定，
 * 须显式 commandTimeout(30s) 同款固化；Pinned 强制内嵌类不走 WAN，
 * 且裸构造工厂默认 60s 命令超时本就高于预算，无需加固。
 */
@SpringBootTest
@ContextConfiguration(initializers = EmbeddedRedisContextInitializer.class)
@ExtendWith(ExternalProfileCondition.class)
@TestPropertySource(properties = "spring.data.redis.timeout=30s")
public abstract class AbstractEmbeddedRedisTest {
    // 纯契约基类：无字段无方法。职责只有"声明测试容器形态"，
    // 公共工具（清理/守卫）按需静态调用，不塞进继承树
}