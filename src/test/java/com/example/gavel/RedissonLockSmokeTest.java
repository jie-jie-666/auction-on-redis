package com.example.gavel;

import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.TestKeyCleanup;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【文章 27-16】【复杂】Redisson 集成冒烟：starter 自动装配 + RLock 全生命周期。
 *
 * <p>验证什么：
 * <ol>
 *   <li>RedissonClient 由 starter 读 spring.data.redis.* 自动装配成功
 *       （内嵌坐标经初始化器注入），RedissonConfig 定制器参数生效；</li>
 *   <li>tryLock 拿锁 → 持锁期间其他线程抢锁失败 → unlock 后锁释放——
 *       分布式互斥语义在真实服务端上成立。</li>
 * </ol>
 *
 * <p>这是 M2 锁/限流/幂等模块的地基冒烟：此处不过，模块开发免谈。
 *
 * <p>【复杂】复杂点：跨线程互斥验证——另起 Thread 无等待抢锁，结果经
 * AtomicBoolean 跨线程发布（保证可见性），join(5000) 是防御性预算而非
 * 测量窗口。为什么这样测：持锁期间无等待 tryLock 必败是 Redisson Lua
 * 原子性保证的性质（非概率事件），单次抢锁即确定性成立；显式
 * leaseTime=30s 不依赖看门狗续期时序，行为完全确定。读者需注意：
 * otherAcquired 初始值为 true——若 join 超时线程未跑完，断言读到 true
 * 直接红：超时不会静默通过，基础设施卡死必须响亮失败。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：RedissonClient 由 starter 读 spring.data.redis.*
 *       自动装配成功且 RedissonConfig 定制器生效（nettyThreads=8/
 *       watchdog=30000 精确值）；RLock 分布式互斥生命周期：拿锁→
 *       他线程抢锁失败→unlock 后释放。</li>
 *   <li><b>②怎么测</b>：继承 AbstractEmbeddedRedisTest 获完整容器+真实
 *       内嵌 Redis（坐标经初始化器注入，timeout=30s 基类继承）；
 *       tryLock(2s 等待, 30s 租期) 拿锁；另起 Thread 无等待 tryLock +
 *       join(5000) + AtomicBoolean 发布结果；unlock 后 isLocked=false；
 *       定制器断言直读 redisson.getConfig()；锁键走 runId 前缀，
 *       @AfterAll 兜底清残留。</li>
 *   <li><b>③为什么可以这样测</b>：互斥是性质断言——持锁期间无等待
 *       抢锁必败由服务端 Lua 原子性保证，不是概率事件，无需多轮抽样；
 *       定制器参数是冻结配置契约，精确值断言合法（防「注册了但没人
 *       消费」的静默失效）；显式 leaseTime 排除看门狗续期的时间不确定性，
 *       冒烟行为完全可复现；真实服务端而非桩：锁的互斥语义就在服务端
 *       Lua 里，桩只能测到客户端 API 调用序列。</li>
 * </ul>
 */
class RedissonLockSmokeTest extends AbstractEmbeddedRedisTest {

    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    private final RedissonClient redisson;

    /**
     * 【文章 27-16】构造器注入 RedissonClient：来自 starter 自动装配，非手写 Bean。
     * @Autowired 必须显式标注：Spring 测试构造器默认不自动装配
     * （除非全局开 spring.test.constructor.autowire.mode=all），
     * 漏标会报 No ParameterResolver registered（实测踩坑）。
     */
    @Autowired
    RedissonLockSmokeTest(RedissonClient redisson) {
        this.redisson = redisson;
    }

    /**
     * 【文章 27-16】锁生命周期：tryLock(waitTime=2s, leaseTime=30s) 成功；
     * 另一线程无等待抢锁必须失败（互斥）；unlock 后 isLocked=false。
     * leaseTime 显式给 30s：本冒烟不依赖看门狗续期，行为完全确定。
     */
    @Test
    void lockIsMutuallyExclusiveAcrossThreads() throws InterruptedException {
        RLock lock = redisson.getLock(CLEANUP.keyPrefix() + "lock:lot:1");
        assertThat(lock.tryLock(2, 30, TimeUnit.SECONDS)).isTrue();
        assertThat(lock.isLocked()).isTrue();

        AtomicBoolean otherAcquired = new AtomicBoolean(true);
        Thread other = new Thread(() -> otherAcquired.set(lock.tryLock()), "lock-contender");
        other.start();
        other.join(5000);
        assertThat(otherAcquired.get())
                .as("持锁期间其他线程不得拿到同一把锁")
                .isFalse();

        lock.unlock();
        assertThat(lock.isLocked()).isFalse();
    }

    /**
     * 【文章 27-16】定制器生效断言：nettyThreads/lockWatchdogTimeout
     * 必须等于 RedissonConfig 设定值——证明 starter 确实应用了定制器 Bean，
     * 而不是"注册了但没人消费"的静默失效。
     */
    @Test
    void starterAppliedTuningCustomizer() {
        assertThat(redisson.getConfig().getNettyThreads()).isEqualTo(8);
        assertThat(redisson.getConfig().getLockWatchdogTimeout()).isEqualTo(30_000L);
    }

    /** 【文章 27-16】类级清场：锁已 unlock，这里兜底清残留键 */
    @AfterAll
    static void cleanupKeys() {
        CLEANUP.cleanup();
    }
}