package com.example.gavel.bid;

import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.TestKeyCleanup;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【文章 27-16】【复杂】AtomicStockService 镜像测试：Lua check-and-decr 三态原子扣减。
 *
 * <p>验证什么（与主代码超卖时间线一一对应）：
 * <ol>
 *   <li>initStock 幂等：setIfAbsent 不覆盖运行中库存（覆盖=凭空补货）；</li>
 *   <li>三态返回：1 扣减成功 / 0 余量不足（不扣）/ -1 键不存在未初始化；</li>
 *   <li>n&lt;1 前置拒绝（扣 0/负数无业务意义，负数会变补货）；</li>
 *   <li>currentStock 监控读：键不存在返回 null；</li>
 *   <li>并发 20 线程扣库存 10：恰好 10 个成功、余量归 0 绝不为负——
 *       比较+扣减同脚本原子，GET+DECRBY 两步走的超卖窗口为零。</li>
 * </ol>
 *
 * <p>隔离纪律：库存键由调用方拼，测试一律 TestKeyCleanup 前缀
 * （主链路约定 RATE+"stock:"+业务id，本测试用前缀键验证同一服务逻辑）。
 *
 * <p>【复杂】复杂点：①并发超卖窗口——20 线程 CyclicBarrier 对齐同抢
 * 库存 10，「恰 10 成功、10 拒绝、余 0 绝不为负」是与调度无关的原子性
 * 不变量：比较+扣减同一 Lua 脚本原子完成，GET+DECRBY 两步走的
 * 检查-扣减竞态窗口为零；②三态语义——未初始化 -1 与售罄 0 严格区分
 * （调用方降级/告警分支不失真），n&lt;1 前置拒绝（负数 DECRBY 会变
 * INCRBY 补货）；③幂等初始化——setIfAbsent 绝不覆盖运行中库存
 * （覆盖=已扣减份额凭空恢复=超卖事故）。为什么这样测：单线程顺序
 * 扣减暴露不了竞态，barrier 对齐让 20 线程同一瞬间撞同一键，总量
 * 不变量在任何调度下都必须成立。读者需注意：join(10s) 是防挂死
 * 预算不是性能断言；currentStock 键不存在返回 null 而非 0（监控须
 * 区分未初始化与售罄）。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：AtomicStockService Lua check-and-decr 原子扣减
 *       契约——initStock 幂等不覆盖、三态返回（1 成功/0 不足不扣/
 *       -1 未初始化）、n&lt;1 前置拒绝、currentStock 监控读、并发 20
 *       线程扣库存 10 恰 10 成功余 0 不为负（与主代码超卖时间线
 *       一一对应）。</li>
 *   <li><b>②怎么测</b>：真实 Redis（共享内嵌/external 云 db15）+Spring
 *       上下文注入服务与 StringRedisTemplate（直接读键值断言 Redis
 *       端事实）；库存键一律 TestKeyCleanup runId 前缀；并发用
 *       CyclicBarrier(20) 对齐+AtomicInteger 计数成功/耗尽+join(10s)
 *       预算；@AfterAll SCAN+UNLINK 清场。</li>
 *   <li><b>③为什么可以这样测</b>：「恰 10 成功/10 拒绝/余 0」是原子性的
 *       必要不变量——与谁先成功无关，性质断言在真实 Redis 上合法；
 *       三态/幂等/前置拒绝是确定性冻结契约，精确断言；runId 前缀键
 *       天然隔离不触生产库存，清场定向绝不 KEYS/FLUSH。</li>
 * </ul>
 */
class AtomicStockServiceTest extends AbstractEmbeddedRedisTest {

    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    private final AtomicStockService stockService;

    /** 字符串模板：直接读库存键值（断言 Redis 端事实） */
    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 27-16】构造器注入：显式 @Autowired（测试构造器默认不自动装配） */
    @Autowired
    AtomicStockServiceTest(AtomicStockService stockService, StringRedisTemplate stringRedisTemplate) {
        this.stockService = stockService;
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 27-16】幂等初始化：首次 true、重复 false 且余量不被覆盖。
     * 运行中覆盖库存=已扣减份额凭空恢复=超卖事故，setIfAbsent 从根上堵死。
     */
    @Test
    void initStockIsIdempotentAndNeverOverrides() {
        String key = CLEANUP.keyPrefix() + "stock:init";

        assertThat(stockService.initStock(key, 10)).isTrue();
        assertThat(stockService.initStock(key, 99)).isFalse();
        assertThat(stockService.currentStock(key))
                .as("余量必须仍是首次灌入的 10").isEqualTo(10L);
    }

    /**
     * 【文章 27-16】三态全谱：未初始化 -1→灌 5→扣 3 成功（余 2）→
     * 再扣 3 不足返回 0（余量不动）→扣 2 成功（余 0）→扣 1 售罄 0。
     * "未初始化 -1"与"售罄 0"严格区分——调用方降级/告警分支不失真。
     */
    @Test
    void tryDecrementReturnsThreeStates() {
        String key = CLEANUP.keyPrefix() + "stock:three-states";

        assertThat(stockService.tryDecrement(key, 1))
                .as("键不存在必须返回 -1（未初始化）").isEqualTo(-1L);

        assertThat(stockService.initStock(key, 5)).isTrue();
        assertThat(stockService.tryDecrement(key, 3)).isEqualTo(1L);
        assertThat(stockService.currentStock(key)).isEqualTo(2L);

        assertThat(stockService.tryDecrement(key, 3))
                .as("余 2 不足扣 3 必须返回 0").isEqualTo(0L);
        assertThat(stockService.currentStock(key))
                .as("拒绝不扣减：余量原样 2").isEqualTo(2L);

        assertThat(stockService.tryDecrement(key, 2)).isEqualTo(1L);
        assertThat(stockService.currentStock(key)).isZero();
        assertThat(stockService.tryDecrement(key, 1))
                .as("售罄返回 0（与未初始化 -1 区分）").isEqualTo(0L);
    }

    /**
     * 【文章 27-16】非法扣减量前置拒绝：n=0/-3 都返回 -1 且库存分毫不动。
     * 负数若进脚本，DECRBY 负数=INCRBY 补货，配额语义被反向破坏。
     */
    @Test
    void invalidQuantityRejectedWithoutTouchingStock() {
        String key = CLEANUP.keyPrefix() + "stock:invalid-n";
        assertThat(stockService.initStock(key, 5)).isTrue();

        assertThat(stockService.tryDecrement(key, 0)).isEqualTo(-1L);
        assertThat(stockService.tryDecrement(key, -3)).isEqualTo(-1L);
        assertThat(stockService.currentStock(key)).isEqualTo(5L);
    }

    /**
     * 【文章 27-16】监控读：键不存在 currentStock 返回 null（不是 0）——
     * "没有库存记录"与"库存为 0"是两种业务事实，读取端必须可区分。
     */
    @Test
    void currentStockNullWhenMissing() {
        String key = CLEANUP.keyPrefix() + "stock:missing";

        assertThat(stockService.currentStock(key)).isNull();
        assertThat(stringRedisTemplate.hasKey(key)).isFalse();
    }

    /**
     * 【文章 27-16】并发绝不超卖：库存 10，20 线程 barrier 对齐各扣 1，
     * 恰好 10 个返回 1、10 个返回 0，最终余量 0 绝不为负。
     * 若先 GET 判断再 DECRBY 两步走，多线程同时读到"余量足够"双双扣减，
     * 余量会被扣成负数（主代码超卖时间线的测试侧实证）。
     */
    @Test
    void concurrentDecrementNeverOversells() throws Exception {
        String key = CLEANUP.keyPrefix() + "stock:concurrent";
        assertThat(stockService.initStock(key, 10)).isTrue();
        CyclicBarrier barrier = new CyclicBarrier(20);
        AtomicInteger successes = new AtomicInteger();
        AtomicInteger exhausted = new AtomicInteger();

        Runnable decrementer = () -> {
            try {
                barrier.await(5, TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
            long result = stockService.tryDecrement(key, 1);
            if (result == 1L) {
                successes.incrementAndGet();
            } else if (result == 0L) {
                exhausted.incrementAndGet();
            }
        };
        Thread[] threads = new Thread[20];
        for (int i = 0; i < 20; i++) {
            threads[i] = new Thread(decrementer, "stock-decrementer-" + i);
            threads[i].start();
        }
        for (Thread thread : threads) {
            thread.join(10_000);
        }

        assertThat(successes.get()).as("库存 10 恰好 10 个扣减成功").isEqualTo(10);
        assertThat(exhausted.get()).isEqualTo(10);
        assertThat(stockService.currentStock(key))
                .as("余量归 0 绝不为负（超卖窗口为零）").isZero();
    }

    /** 【文章 27-16】类级清场：SCAN 本 runId 前缀 + UNLINK 批删 */
    @AfterAll
    static void cleanupKeys() {
        CLEANUP.cleanup();
    }
}