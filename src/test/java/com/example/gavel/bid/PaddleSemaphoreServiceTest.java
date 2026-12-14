package com.example.gavel.bid;

import com.example.gavel.common.RedisKeyConstants;
import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.TestKeyLedger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【文章 27-16】【复杂】PaddleSemaphoreService 镜像测试：RSemaphore 号牌容量三态语义。
 *
 * <p>验证什么：
 * <ol>
 *   <li>未初始化降级 DEGRADED 且不建键（契约裁定路径）；</li>
 *   <li>initPermits 幂等：重复初始化不覆盖余量（严禁凭空超发号牌）；</li>
 *   <li>扣减/耗尽/归还全周期：ACQUIRED 扣 1、耗尽 REJECTED、release 恢复；</li>
 *   <li>对不存在键 release 不凭空建信号量（防御性 isExists 的价值）；</li>
 *   <li>并发 2 线程抢最后 1 张号牌：恰好 1 个 ACQUIRED（内部 Lua 原子性）。</li>
 * </ol>
 *
 * <p>隔离纪律（leader 定向清理裁定）：sessionId 用 ≥900000 的 nanoTime
 * 派生唯一号避开种子场次；SEMAPHORE_PADDLE+sessionId 是真实业务键，
 * 写入前登记 TestKeyLedger，@AfterAll 精确 UNLINK。PER_CLASS 生命周期
 * 让非静态 @AfterAll 访问实例字段。
 *
 * <p>【复杂】复杂点：①并发抢最后号牌——CyclicBarrier(2) 对齐两线程
 * 同抢 1 许可，恰 1 ACQUIRED/1 REJECTED 余 0 不为负：「读余量→
 * 判断→减 1」由 Redisson 内置 Lua 原子完成，无检查-扣减竞态
 * （单线程顺序测试暴露不了该窗口）；②三态语义——DEGRADED 降级
 * 放行不建键不扣减，调用方据此绝不 release（把降级当已获得会
 * 凭空归还许可）；③幂等初始化——setPermits 强制覆盖=运行中重置
 * 余量=凭空超发号牌；④release 防御——isExists 挡住裸 release 凭空
 * 建出 1 许可信号量污染容量语义。读者需注意：availablePermits
 * 键不存在读 0，监控须配合 isExists 区分耗尽与未初始化；
 * join(10s) 是防挂死预算不是性能断言。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：RSemaphore 号牌容量全生命周期——未初始化
 *       DEGRADED 不建键、initPermits 幂等不覆盖余量、ACQUIRED 扣减/
 *       REJECTED 快速失败/release 恢复的借还纪律（谁扣谁还、扣多少
 *       还多少）、不存在键 release 不凭空建、并发抢最后号牌恰一人赢。</li>
 *   <li><b>②怎么测</b>：真实 Redis+Spring 上下文注入服务与 RedissonClient
 *       （getSemaphore().isExists() 直接观察键存在性）；sessionId 用
 *       900000+nanoTime 派生唯一号，SEMAPHORE_PADDLE 业务键写入前
 *       登记 TestKeyLedger、@AfterAll 精确 UNLINK（PER_CLASS 支持
 *       非静态清场）；并发用 CyclicBarrier(2)+AtomicInteger 计数+
 *       join(10s) 预算。</li>
 *   <li><b>③为什么可以这样测</b>：「恰 1 ACQUIRED/1 REJECTED/余 0」是
 *       与调度无关的原子性不变量，性质断言在真实 Redis 上合法；
 *       幂等/三态/借还是确定性契约精确断言；唯一 sessionId+Ledger
 *       登记保证业务键不跨类碰撞、清场精确绝不 FLUSH/KEYS。</li>
 * </ul>
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PaddleSemaphoreServiceTest extends AbstractEmbeddedRedisTest {

    private final PaddleSemaphoreService paddleService;

    /** Redisson 客户端：直接观察信号量键存在性（降级不建键的断言依据） */
    private final RedissonClient redisson;

    /** 业务键登记清单：本类写入的全部 SEMAPHORE_PADDLE 键 */
    private final TestKeyLedger ledger;

    /** 【文章 27-16】构造器注入：显式 @Autowired；ledger 用注入模板构造（同库清理） */
    @Autowired
    PaddleSemaphoreServiceTest(PaddleSemaphoreService paddleService,
                               RedissonClient redisson,
                               StringRedisTemplate stringRedisTemplate) {
        this.paddleService = paddleService;
        this.redisson = redisson;
        this.ledger = new TestKeyLedger(stringRedisTemplate);
    }

    /** 唯一 sessionId：900000 起步 + nanoTime 派生；登记信号量键供清场 */
    private long freshSessionId() {
        long sessionId = 900_000L + System.nanoTime() % 1_000_000L;
        ledger.register(RedisKeyConstants.SEMAPHORE_PADDLE + sessionId);
        return sessionId;
    }

    /**
     * 【文章 27-16】未初始化降级：DEGRADED 放行且不创建键、余量读 0。
     * 降级不扣减任何许可——调用方据此绝不 release（三态设计的核心）。
     */
    @Test
    void degradedWhenNotInitializedAndCreatesNoKey() {
        long sessionId = freshSessionId();

        assertThat(paddleService.tryAcquire(sessionId))
                .isEqualTo(PaddleSemaphoreService.AcquireResult.DEGRADED);
        assertThat(redisson.getSemaphore(RedisKeyConstants.SEMAPHORE_PADDLE + sessionId).isExists())
                .as("降级放行绝不创建信号量键").isFalse();
        assertThat(paddleService.availablePermits(sessionId))
                .as("键不存在余量读 0（监控须配合 isExists 区分耗尽与未初始化）").isZero();
    }

    /**
     * 【文章 27-16】幂等初始化：首次 true、重复 false 且余量不被覆盖。
     * 若误用 setPermits 强制覆盖，运行中重置余量=凭空超发号牌。
     */
    @Test
    void initPermitsIsIdempotentAndNeverOverrides() {
        long sessionId = freshSessionId();

        assertThat(paddleService.initPermits(sessionId, 3)).isTrue();
        assertThat(paddleService.initPermits(sessionId, 99))
                .as("已初始化必须幂等跳过").isFalse();
        assertThat(paddleService.availablePermits(sessionId))
                .as("余量必须仍是首次设置的 3").isEqualTo(3);
    }

    /**
     * 【文章 27-16】扣减/耗尽/归还全周期：2 许可→两次 ACQUIRED 余 0→
     * REJECTED→两次 release 恢复 2。借还纪律：谁扣减谁归还、扣多少还多少。
     */
    @Test
    void acquireDecrementsAndReleaseRestores() {
        long sessionId = freshSessionId();
        assertThat(paddleService.initPermits(sessionId, 2)).isTrue();

        assertThat(paddleService.tryAcquire(sessionId))
                .isEqualTo(PaddleSemaphoreService.AcquireResult.ACQUIRED);
        assertThat(paddleService.availablePermits(sessionId)).isEqualTo(1);
        assertThat(paddleService.tryAcquire(sessionId))
                .isEqualTo(PaddleSemaphoreService.AcquireResult.ACQUIRED);
        assertThat(paddleService.availablePermits(sessionId)).isZero();

        assertThat(paddleService.tryAcquire(sessionId))
                .as("许可耗尽必须快速失败 REJECTED").isEqualTo(PaddleSemaphoreService.AcquireResult.REJECTED);
        assertThat(paddleService.availablePermits(sessionId))
                .as("拒绝不扣减：余量仍是 0 不是负数").isZero();

        paddleService.release(sessionId);
        paddleService.release(sessionId);
        assertThat(paddleService.availablePermits(sessionId)).isEqualTo(2);
    }

    /**
     * 【文章 27-16】对不存在键 release 防御：不凭空创建 1 许可的信号量。
     * 无防护的裸 release 会把键建出来——容量语义被污染，
     * 后续竞买人拿到本不存在的号牌。
     */
    @Test
    void releaseOnMissingKeyDoesNotCreateSemaphore() {
        long sessionId = freshSessionId();

        paddleService.release(sessionId);

        assertThat(redisson.getSemaphore(RedisKeyConstants.SEMAPHORE_PADDLE + sessionId).isExists())
                .as("防御性 isExists：不存在的键绝不凭空建出").isFalse();
    }

    /**
     * 【文章 27-16】并发抢最后一张号牌：1 许可 2 线程 barrier 对齐同抢，
     * 恰好 1 个 ACQUIRED、1 个 REJECTED，余量归 0 不为负。
     * "读余量→判断→减 1"由 Redisson 内置 Lua 原子完成，无检查-扣减竞态。
     */
    @Test
    void concurrentAcquireOfLastPermitExactlyOneWins() throws Exception {
        long sessionId = freshSessionId();
        assertThat(paddleService.initPermits(sessionId, 1)).isTrue();
        CyclicBarrier barrier = new CyclicBarrier(2);
        AtomicInteger acquired = new AtomicInteger();
        AtomicInteger rejected = new AtomicInteger();

        Runnable bidder = () -> {
            try {
                barrier.await(5, TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
            PaddleSemaphoreService.AcquireResult result = paddleService.tryAcquire(sessionId);
            if (result == PaddleSemaphoreService.AcquireResult.ACQUIRED) {
                acquired.incrementAndGet();
            } else if (result == PaddleSemaphoreService.AcquireResult.REJECTED) {
                rejected.incrementAndGet();
            }
        };
        Thread a = new Thread(bidder, "paddle-a");
        Thread b = new Thread(bidder, "paddle-b");
        a.start();
        b.start();
        a.join(10_000);
        b.join(10_000);

        assertThat(acquired.get()).as("最后一张号牌恰一人抢到").isEqualTo(1);
        assertThat(rejected.get()).isEqualTo(1);
        assertThat(paddleService.availablePermits(sessionId)).isZero();
    }

    /** 【文章 27-16】类级清场：登记清单精确 UNLINK（绝不 FLUSH/KEYS） */
    @AfterAll
    void cleanupKeys() {
        ledger.unlinkRegistered();
    }
}