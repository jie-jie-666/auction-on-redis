package com.example.gavel.demo.transaction;

import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.TestKeyCleanup;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 【文章 27-16】【复杂】WatchCasDemo 镜像测试：WATCH+MULTI/EXEC 乐观 CAS——被改即废弃，重读重试。
 *
 * <p>验证什么（与演进主代码注释一一对应）：
 * <ol>
 *   <li>无冲突一次提交：attempts==1，键值 "1"（不存在按 0 起步的自增语义）；</li>
 *   <li>冲突重试+重读最新值：首次读后被干扰改 "100"，EXEC 废弃、重试重读，
 *       attempts==2、终值 "101"——拿旧 base 重试等于覆盖别人的更新，必须重读；</li>
 *   <li>活锁兜底：每次尝试都被干扰，maxAttempts=3 耗尽抛 IllegalStateException
 *       （生产应转 Lua/锁路线或业务降级，而非无限重试）；</li>
 *   <li>已有值正确自增：预写 "5"，无干扰提交后 "6"（读-改-写基于真实当前值）。</li>
 * </ol>
 *
 * <p>三个必须讲清的细节（测试侧实证）：WATCH 必须在 GET 之前（监视覆盖读）；
 * EXEC 空回复=冲突而非错误（按重试处理，漏判会把冲突当成功）；
 * 重试必须重新 watch+重读（旧 base 已失效）。
 *
 * <p>隔离纪律：键全部 TestKeyCleanup 前缀；干扰钩子用注入模板走独立连接
 * （真实并发里别的客户端改键的等效模拟——WATCH 检测任何客户端的修改，
 * 包括自己）；SessionCallback 保证 watch/multi/exec 绑定同一连接会话。
 *
 * <p>【复杂】复杂点：①确定性冲突注入编排——干扰钩子在 get 之后 multi
 * 之前执行（最典型的事故窗口），用注入模板走独立连接模拟并发客户端
 * 改键（WATCH 检测任何客户端的修改包括自己），AtomicBoolean CAS 保证
 * 只干扰首次（一次性碰撞）；②三个必须讲清的细节——WATCH 必须在 GET
 * 之前（监视覆盖读）；EXEC 空回复=冲突而非错误（Lettuce 表现为空 List，
 * 漏判会把冲突当成功）；重试必须重新 watch+重读（拿旧 base 重试等于
 * 覆盖别人的更新，丢失更新回归）；③活锁兜底——每次都被干扰时
 * maxAttempts=3 耗尽抛 IllegalStateException（生产应转 Lua/锁路线或业务
 * 降级，而非无限重试；Lua"不被插队"悲观原子在高冲突场景更优——
 * 无重试风暴一次往返）。读者需注意：终值 101 而非 1 是"重读最新值"
 * 的硬证据；事务从未提交时键值停留在干扰者写的 999（废弃≠报错）。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：WATCH+MULTI/EXEC 乐观 CAS 的冲突检测/重读重试/
 *       活锁兜底完整语义，对应事务路线与 Lua 路线的选型边界：无冲突
 *       attempts==1 终值 "1"（不存在按 0 起步）；冲突后 attempts==2 终值
 *       "101"（重读最新值）；持续干扰预算耗尽抛异常；预写 "5" 提交后 "6"。</li>
 *   <li><b>②怎么测</b>：真实 Redis + 容器 demo；干扰钩子用注入模板走
 *       独立连接（真实并发里别的客户端改键的等效模拟）；SessionCallback
 *       绑定 watch/multi/exec 同一连接会话；attempts 计数 + 终值读回双
 *       断言；异常类型 + 消息含 maxAttempts=3 + 键值停留 999 三事实；
 *       键全 TestKeyCleanup 前缀 @AfterAll 定向 SCAN+UNLINK。</li>
 *   <li><b>③为什么可以这样测</b>：钩子注入把"读后写前"的竞态窗口从
 *       碰运气变成确定性必现（干扰时刻精确可控，无需真多线程碰撞）；
 *       WATCH 检测任何客户端修改是协议事实，独立连接注入等效真实并发；
 *       终值 101 钉死重读语义（若拿旧 base 重试会写 1 覆盖干扰者更新）；
 *       活锁兜底断言异常而非永久重试，不掩盖高频冲突下乐观路线的
 *       固有弱点。</li>
 * </ul>
 */
class WatchCasDemoTest extends AbstractEmbeddedRedisTest {

    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    /** 演进主角：WATCH 乐观 CAS 自增（冲突检测+重读重试） */
    private final WatchCasDemo demo;

    /** 字符串模板：预写值/干扰注入/读回终值（干扰走独立连接模拟并发客户端） */
    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 27-16】构造器注入：显式 @Autowired（测试构造器默认不自动装配） */
    @Autowired
    WatchCasDemoTest(WatchCasDemo demo, StringRedisTemplate stringRedisTemplate) {
        this.demo = demo;
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 27-16】无冲突一次提交：attempts==1，终值 "1"。
     * 语法点：键不存在按 0 起步（自增语义）；EXEC 顺序执行入队的 SET，
     * 返回非空 List 即提交成功。
     */
    @Test
    void noInterferenceCommitsOnFirstAttempt() {
        String key = CLEANUP.keyPrefix() + "watch:clean";

        int attempts = demo.casIncrement(key, () -> { }, 3);

        assertThat(attempts).as("无冲突必须一次提交").isEqualTo(1);
        assertThat(stringRedisTemplate.opsForValue().get(key))
                .as("不存在按 0 起步，自增后必须是 1").isEqualTo("1");
    }

    /**
     * 【文章 27-16】冲突重试+重读：首次读后被改 "100"，重试基于最新值提交 "101"。
     *
     * <p>语法点：干扰在 get 之后 multi 之前执行（最典型的事故窗口）——
     * WATCH 哨兵记下修改，EXEC 返回 nil（Lettuce 表现为空 List），事务废弃；
     * 第二轮重新 watch+get 读到 "100"，base=100，提交 "101"。
     * 若拿旧 base（0）重试会写 "1"，把干扰者的更新覆盖掉——丢失更新回归。
     * AtomicBoolean 保证只干扰首次（模拟一次性并发碰撞）。
     */
    @Test
    void interferenceAbortsFirstExecAndRetryRereadsLatest() {
        String key = CLEANUP.keyPrefix() + "watch:conflict";
        AtomicBoolean firstOnly = new AtomicBoolean(true);

        int attempts = demo.casIncrement(key, () -> {
            if (firstOnly.compareAndSet(true, false)) {
                // 模拟并发客户端在"读后写前"窗口改了键（独立连接，WATCH 必检测到）
                stringRedisTemplate.opsForValue().set(key, "100");
            }
        }, 3);

        assertThat(attempts).as("首次 EXEC 必须废弃，第二次重试提交").isEqualTo(2);
        assertThat(stringRedisTemplate.opsForValue().get(key))
                .as("重试必须重读最新值 100 再自增：终值 101（绝不覆盖成 1）")
                .isEqualTo("101");
    }

    /**
     * 【文章 27-16】活锁兜底：每次尝试都被干扰，重试预算耗尽必须抛异常。
     *
     * <p>语法点：冲突高频时 WATCH 路线会活锁（反复废弃反复重试），
     * maxAttempts 是兜底闸门——耗尽抛 IllegalStateException，
     * 生产应转 Lua/锁路线或业务降级。这正是 Lua"不被插队"悲观原子
     * 在高冲突场景更优的原因（无重试风暴，一次往返）。
     */
    @Test
    void constantInterferenceExhaustsBudgetAndThrows() {
        String key = CLEANUP.keyPrefix() + "watch:livelock";

        assertThatThrownBy(() -> demo.casIncrement(key,
                () -> stringRedisTemplate.opsForValue().set(key, "999"), 3))
                .as("每次都被干扰：3 次预算耗尽必须抛 IllegalStateException")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("maxAttempts=3");
        assertThat(stringRedisTemplate.opsForValue().get(key))
                .as("事务从未提交：键值停留在干扰者写的 999").isEqualTo("999");
    }

    /**
     * 【文章 27-16】已有值正确自增：预写 "5"，无干扰提交后 "6"。
     * 语法点：base 从 GET 读回的真实当前值解析（Long.parseLong），
     * 读-改-写全程被 WATCH 保护——与裸读改写（丢失更新）的本质区别。
     */
    @Test
    void existingValueIncrementedFromRealBase() {
        String key = CLEANUP.keyPrefix() + "watch:existing";
        stringRedisTemplate.opsForValue().set(key, "5");

        int attempts = demo.casIncrement(key, () -> { }, 3);

        assertThat(attempts).isEqualTo(1);
        assertThat(stringRedisTemplate.opsForValue().get(key))
                .as("必须基于真实当前值 5 自增到 6").isEqualTo("6");
    }

    /** 【文章 27-16】类级清场：SCAN 本 runId 前缀 + UNLINK 批删 */
    @AfterAll
    static void cleanupKeys() {
        CLEANUP.cleanup();
    }
}