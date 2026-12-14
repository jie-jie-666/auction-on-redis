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

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【文章 27-16】【复杂】AuctionStartLatchService 镜像测试：RCountDownLatch 开拍闸门。
 *
 * <p>验证什么：
 * <ol>
 *   <li>未初始化降级敞开：await 立即 true 且不建键（冒烟/测试不卡死）；</li>
 *   <li>initCount 幂等：重复初始化不重置已 countDown 的进度；</li>
 *   <li>countDown 原子递减、归零后再减是 no-op（不会减成负数）；</li>
 *   <li>跨线程唤醒：后台 countDown 归零，主线程 await 被 Pub/Sub 通知唤醒；</li>
 *   <li>超时分支：未就绪时 await 限时返回 false（绝不无限等待）。</li>
 * </ol>
 *
 * <p>隔离纪律（leader 定向清理裁定）：sessionId 用 ≥900000 的 nanoTime
 * 派生唯一号；LATCH_START+sessionId 真实业务键登记 TestKeyLedger，
 * @AfterAll 精确 UNLINK。PER_CLASS 生命周期支持非静态 @AfterAll。
 *
 * <p>【复杂】复杂点：①跨线程 Pub/Sub 唤醒——后台线程 countDown 归零，
 * 主线程 awaitStart 被 Redisson 通知唤醒而非轮询（预热线程 sleep
 * 300ms 后递减，join(5s) 防挂死）；②超时预算双分支——降级敞开
 * await 立即 true（&lt;1000ms 断言证明没等待），未就绪 awaitStart(200ms)
 * 限时 false（&lt;2000ms 留调度余量），闸门绝不无限等待；③initCount
 * 幂等保进度——setCount 重置会抹掉已 countDown 的预热进度（开拍
 * 闸门被误重开）；④归零后再减是 no-op 绝不负。读者需注意：
 * LATCH_START 是真实业务键（无测试前缀），写入前必须登记
 * TestKeyLedger、@AfterAll 精确 UNLINK；PER_CLASS 让非静态清场
 * 访问实例字段。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：RCountDownLatch 开拍闸门全契约——未初始化降级
 *       敞开不建键、initCount 幂等不重置进度、countDown 原子递减
 *       归零 no-op、跨线程归零后主线程 await 被 Pub/Sub 唤醒、
 *       未就绪限时返回 false。</li>
 *   <li><b>②怎么测</b>：真实 Redis+Spring 上下文注入服务与 RedissonClient
 *       （isExists 直接观察键存在性——降级不建键的断言依据）；
 *       sessionId 用 900000+nanoTime 派生唯一号避开种子场次，
 *       LATCH_START 业务键登记 TestKeyLedger；跨线程唤醒用后台
 *       Thread+join(5s)，超时分支用耗时上界断言（&lt;1000ms/
 *       &lt;2000ms）；@AfterAll 精确 UNLINK 登记键。</li>
 *   <li><b>③为什么可以这样测</b>：降级敞开/归零 no-op/幂等是确定性
 *       契约精确断言；耗时上界是性质断言非精确计时——只钉「没等待/
 *       不无限等」语义，留调度余量不会假红；唯一 sessionId+Ledger
 *       登记保证业务键不跨类碰撞且清场精确（绝不 FLUSH/KEYS）。</li>
 * </ul>
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AuctionStartLatchServiceTest extends AbstractEmbeddedRedisTest {

    private final AuctionStartLatchService latchService;

    /** Redisson 客户端：直接观察门闩键存在性（降级不建键的断言依据） */
    private final RedissonClient redisson;

    /** 业务键登记清单：本类写入的全部 LATCH_START 键 */
    private final TestKeyLedger ledger;

    /** 【文章 27-16】构造器注入：显式 @Autowired；ledger 用注入模板构造（同库清理） */
    @Autowired
    AuctionStartLatchServiceTest(AuctionStartLatchService latchService,
                                 RedissonClient redisson,
                                 StringRedisTemplate stringRedisTemplate) {
        this.latchService = latchService;
        this.redisson = redisson;
        this.ledger = new TestKeyLedger(stringRedisTemplate);
    }

    /** 唯一 sessionId：900000 起步 + nanoTime 派生；登记门闩键供清场 */
    private long freshSessionId() {
        long sessionId = 900_000L + System.nanoTime() % 1_000_000L;
        ledger.register(RedisKeyConstants.LATCH_START + sessionId);
        return sessionId;
    }

    /**
     * 【文章 27-16】未初始化降级敞开：await 立即 true、remaining 读 0、不建键。
     * 闸门默认敞开保证预热未跑时链路可通（生产应强制初始化+告警）。
     */
    @Test
    void awaitReturnsTrueImmediatelyWhenNotInitialized() {
        long sessionId = freshSessionId();

        long start = System.currentTimeMillis();
        assertThat(latchService.awaitStart(sessionId, Duration.ofSeconds(5))).isTrue();
        assertThat(System.currentTimeMillis() - start)
                .as("降级敞开必须立即返回，不等待").isLessThan(1000L);
        assertThat(latchService.remaining(sessionId)).isZero();
        assertThat(redisson.getCountDownLatch(RedisKeyConstants.LATCH_START + sessionId).isExists())
                .as("降级路径绝不创建门闩键").isFalse();
    }

    /**
     * 【文章 27-16】幂等初始化保进度：设 3→countDown 一次→再设 5 必须 false，
     * 剩余仍是 2。若误用 setCount 运行中重置，已完成的预热进度被抹掉，
     * 开拍永远等不齐。
     */
    @Test
    void initCountIsIdempotentAndPreservesProgress() {
        long sessionId = freshSessionId();

        assertThat(latchService.initCount(sessionId, 3)).isTrue();
        latchService.countDown(sessionId);
        assertThat(latchService.initCount(sessionId, 5))
                .as("已初始化必须幂等跳过").isFalse();
        assertThat(latchService.remaining(sessionId))
                .as("已 countDown 的进度绝不被重置").isEqualTo(2L);
    }

    /**
     * 【文章 27-16】递减与归零 no-op：2→1→0→再减仍 0（不减成负数）。
     * 归零后再 countDown 是幂等空操作——多预热一次不会把闸门重新打开。
     */
    @Test
    void countDownDecrementsAndZeroStaysZero() {
        long sessionId = freshSessionId();
        assertThat(latchService.initCount(sessionId, 2)).isTrue();

        latchService.countDown(sessionId);
        assertThat(latchService.remaining(sessionId)).isEqualTo(1L);
        latchService.countDown(sessionId);
        assertThat(latchService.remaining(sessionId)).isZero();
        latchService.countDown(sessionId);
        assertThat(latchService.remaining(sessionId))
                .as("归零后再减是 no-op，绝不减成负数").isZero();
    }

    /**
     * 【文章 27-16】跨线程唤醒：后台线程 300ms 后 countDown 归零，
     * 主线程 awaitStart(5s) 被归零通知唤醒返回 true。
     * 分布式门闩的等待/通知由 Redisson Pub/Sub 工程化——不是轮询。
     */
    @Test
    void awaitUnblocksWhenBackgroundCountDownFinishes() throws InterruptedException {
        long sessionId = freshSessionId();
        assertThat(latchService.initCount(sessionId, 1)).isTrue();

        Thread warmer = new Thread(() -> {
            try {
                Thread.sleep(300);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            latchService.countDown(sessionId);
        }, "latch-warmer");
        warmer.start();

        assertThat(latchService.awaitStart(sessionId, Duration.ofSeconds(5)))
                .as("归零通知必须唤醒等待方").isTrue();
        warmer.join(5000);
        assertThat(latchService.remaining(sessionId)).isZero();
    }

    /**
     * 【文章 27-16】超时分支：计数未归零，awaitStart(200ms) 限时返回 false。
     * 开拍编排据此走"延迟开拍"分支，绝不无限等待拖死编排线程。
     */
    @Test
    void awaitTimesOutWhenNotReady() {
        long sessionId = freshSessionId();
        assertThat(latchService.initCount(sessionId, 1)).isTrue();

        long start = System.currentTimeMillis();
        assertThat(latchService.awaitStart(sessionId, Duration.ofMillis(200))).isFalse();
        assertThat(System.currentTimeMillis() - start)
                .as("超时必须按时返回（留调度余量）").isLessThan(2000L);
        assertThat(latchService.remaining(sessionId)).isEqualTo(1L);
    }

    /** 【文章 27-16】类级清场：登记清单精确 UNLINK（绝不 FLUSH/KEYS） */
    @AfterAll
    void cleanupKeys() {
        ledger.unlinkRegistered();
    }
}