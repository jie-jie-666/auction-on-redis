package com.example.gavel.lock;

import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.TestKeyCleanup;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【文章 27-16】【复杂】ReadWriteLockCacheService 镜像测试：读读共享 / 读写互斥 / 双重检查防击穿。
 *
 * <p>验证什么：
 * <ol>
 *   <li>get 未命中返回 null；rebuild 写入值+TTL 一条命令落盘且锁释放；</li>
 *   <li>getOrRebuild 命中路径绝不回源（loader 零调用）；</li>
 *   <li>8 线程并发未命中：双重检查让 loader 只执行 1 次（防击穿核心实证）；</li>
 *   <li>读读共享：主线程持读锁时另一线程仍能拿到读锁（互斥锁做不到的性质）；</li>
 *   <li>读写互斥：重建持写锁期间读者 tryLock 失败，重建完成后读者放行。</li>
 * </ol>
 *
 * <p>隔离纪律：缓存键全部 TestKeyCleanup 前缀；锁名=缓存键+":rwlock"
 * 同样落在前缀内，SCAN+UNLINK 一并清场。跨线程时序用 CountDownLatch
 * 钉死（先确认写锁已持有再断言读者被拒），不靠 sleep 碰运气。
 *
 * <p>【复杂】复杂点：①防击穿双重检查并发实证——8 线程同时未命中，
 * loader 故意睡 200ms 拉宽重建窗口让其余 7 线程必然排队等写锁，
 * 醒来后双重检查命中新缓存直接返回，loaderCalls==1（没有双重
 * 检查会是 8，数据库挨 8 次查询）；②读读共享/读写互斥跨线程
 * 编排——主线程持读锁时另一线程仍能拿读锁（Hash 里两个读者
 * field 并存，互斥锁做不到）；重建持写锁期间读者 tryLock(150ms)
 * 必 false，CountDownLatch 双闩钉死时序（先确认写锁已持有再断言
 * 读者被拒）；③TTL 测量 (0,5000] 毫秒区间证明 SET 原子带过期
 * （两步反例见 SetThenExpireDemoTest）。读者需注意：锁名=缓存键+
 * ":rwlock" 同落 runId 前缀内一并清场；future.get(10s)/join(5s)
 * 都是防挂死预算。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：读写锁缓存重建全契约——get 未命中返 null
 *       不留键、rebuild 值+TTL 一条命令落盘且锁释放、getOrRebuild
 *       命中路径 loader 零调用、8 线程并发未命中 loader 只执行
 *       1 次（防击穿核心）、读读共享、读写互斥（重建期间读者
 *       被拒完成后放行）。</li>
 *   <li><b>②怎么测</b>：真实 Redis+Spring 上下文注入服务/
 *       StringRedisTemplate/RedissonClient（与服务同一把锁直接观察
 *       共享/互斥语义）；缓存键与 ":rwlock" 锁键全 TestKeyCleanup
 *       前缀；防击穿用 8 线程池+loader 睡 200ms 拉宽窗口+
 *       AtomicInteger 计数；读写互斥用 CountDownLatch 双闩
 *       （loaderStarted/allowFinish）钉死「先持锁再竞争」时序；
 *       TTL 用 getExpire 毫秒区间；@AfterAll SCAN+UNLINK。</li>
 *   <li><b>③为什么可以这样测</b>：「loader 只执行 1 次」是与调度
 *       无关的防击穿不变量——无论 8 线程怎么交错，双重检查保证
 *       只有第一个回源，性质断言合法；读读共享/读写互斥是
 *       Redisson 读写锁 Hash 结构的确定性语义，跨线程 latch 编排
 *       把时序变成确定性事实而非 sleep 猜测；TTL 区间证明 SET
 *       原子带过期（强于 SET+EXPIRE 两步）。</li>
 * </ul>
 */
class ReadWriteLockCacheServiceTest extends AbstractEmbeddedRedisTest {

    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    private final ReadWriteLockCacheService cacheService;

    /** 字符串模板：直接观察缓存值/TTL（断言 Redis 端事实） */
    private final StringRedisTemplate stringRedisTemplate;

    /** Redisson 客户端：直接取读写锁观察共享/互斥语义（与服务同一把锁） */
    private final RedissonClient redisson;

    /** 【文章 27-16】构造器注入：显式 @Autowired（测试构造器默认不自动装配） */
    @Autowired
    ReadWriteLockCacheServiceTest(ReadWriteLockCacheService cacheService,
                                  StringRedisTemplate stringRedisTemplate,
                                  RedissonClient redisson) {
        this.cacheService = cacheService;
        this.stringRedisTemplate = stringRedisTemplate;
        this.redisson = redisson;
    }

    /**
     * 【文章 27-16】读未命中：get 返回 null 且不留任何键（读锁拿完即放）。
     * null 是"调用方决定是否回源"的信号，与空字符串语义严格区分。
     */
    @Test
    void getReturnsNullWhenCacheMissing() {
        String key = CLEANUP.keyPrefix() + "rw:miss";

        assertThat(cacheService.get(key)).isNull();
        assertThat(stringRedisTemplate.hasKey(key)).isFalse();
        assertThat(redisson.getReadWriteLock(key + ":rwlock").writeLock().isLocked())
                .as("读路径结束锁必须释放").isFalse();
    }

    /**
     * 【文章 27-16】重建写入：值+TTL 一条 SET 落盘（毫秒粒度断言），写锁释放。
     * 语法点：getExpire 断言 (0, 5000]——证明 set(key, value, ttl) 原子带过期，
     * 不是 SET+EXPIRE 两步（两步的反例见 SetThenExpireDemoTest）。
     */
    @Test
    void rebuildWritesValueWithTtlAndReleasesLock() {
        String key = CLEANUP.keyPrefix() + "rw:rebuild";

        String value = cacheService.rebuild(key, Duration.ofSeconds(5), () -> "{\"id\":900001}");

        assertThat(value).isEqualTo("{\"id\":900001}");
        assertThat(stringRedisTemplate.opsForValue().get(key)).isEqualTo(value);
        Long ttlMillis = stringRedisTemplate.getExpire(key, TimeUnit.MILLISECONDS);
        assertThat(ttlMillis).isNotNull().isBetween(1L, 5000L);
        assertThat(redisson.getReadWriteLock(key + ":rwlock").writeLock().isLocked())
                .as("重建结束写锁必须释放（finally 防护）").isFalse();
    }

    /**
     * 【文章 27-16】命中路径：缓存已存在时 getOrRebuild 直接返回旧值，loader 零调用。
     * 读锁段命中即返回，根本不进写锁段——回源是稀缺操作，能免则免。
     */
    @Test
    void getOrRebuildReturnsCachedValueWithoutLoading() {
        String key = CLEANUP.keyPrefix() + "rw:hit";
        cacheService.rebuild(key, Duration.ofSeconds(5), () -> "first");
        AtomicInteger loaderCalls = new AtomicInteger();

        String value = cacheService.getOrRebuild(key, Duration.ofSeconds(5), () -> {
            loaderCalls.incrementAndGet();
            return "second";
        });

        assertThat(value).isEqualTo("first");
        assertThat(loaderCalls).as("命中路径绝不回源").hasValue(0);
    }

    /**
     * 【文章 27-16】防击穿核心实证：8 线程同时未命中，loader 只执行 1 次。
     * 编排：loader 故意睡 200ms 拉宽重建窗口，让其余 7 线程必然排队等写锁；
     * 它们醒来后双重检查命中新缓存直接返回——数据库只挨一次查询。
     * 若没有双重检查（拿写锁后直接回源），loaderCalls 会是 8。
     */
    @Test
    void getOrRebuildLoadsOnlyOnceUnderConcurrentMiss() throws Exception {
        String key = CLEANUP.keyPrefix() + "rw:double-check";
        AtomicInteger loaderCalls = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Future<String>> futures = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                futures.add(pool.submit(() -> cacheService.getOrRebuild(key, Duration.ofSeconds(5), () -> {
                    loaderCalls.incrementAndGet();
                    try {
                        Thread.sleep(200);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return "payload";
                })));
            }
            for (Future<String> future : futures) {
                assertThat(future.get(10, TimeUnit.SECONDS)).isEqualTo("payload");
            }
            assertThat(loaderCalls.get())
                    .as("双重检查：N 个并发未命中只回源 1 次").isEqualTo(1);
            assertThat(stringRedisTemplate.opsForValue().get(key)).isEqualTo("payload");
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * 【文章 27-16】读读共享：主线程持读锁期间，另一线程仍能立即拿到读锁。
     * 这是读写锁对互斥锁的本质优势——Hash 里两个读者 field 并存。
     * 若误用 RLock 互斥锁，第二个 tryLock 必然 false。
     */
    @Test
    void readLocksAreSharedBetweenThreads() throws InterruptedException {
        String key = CLEANUP.keyPrefix() + "rw:read-share";
        RLock mainRead = redisson.getReadWriteLock(key + ":rwlock").readLock();
        assertThat(mainRead.tryLock(2, TimeUnit.SECONDS)).isTrue();

        AtomicInteger secondResult = new AtomicInteger(-1);
        Thread reader = new Thread(() -> {
            RLock read = redisson.getReadWriteLock(key + ":rwlock").readLock();
            try {
                secondResult.set(read.tryLock(2, TimeUnit.SECONDS) ? 1 : 0);
                if (secondResult.get() == 1) {
                    read.unlock();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "rw-second-reader");
        reader.start();
        reader.join(5000);

        assertThat(secondResult.get()).as("读读共享：他人持读锁不妨碍我读").isEqualTo(1);
        mainRead.unlock();
    }

    /**
     * 【文章 27-16】读写互斥：重建持写锁期间读者被拒，重建完成后读者放行。
     * 编排：loader 内 latch 通知"写锁已持有"→主线程 readLock.tryLock(150ms)
     * 必然 false（写者未放）→放行 loader 完成→join 后读者 tryLock 成功。
     * 时序由 latch 钉死，不依赖 sleep 猜测重建进度。
     */
    @Test
    void writeLockBlocksReadersUntilRebuildDone() throws InterruptedException {
        String key = CLEANUP.keyPrefix() + "rw:write-blocks-read";
        CountDownLatch loaderStarted = new CountDownLatch(1);
        CountDownLatch allowFinish = new CountDownLatch(1);

        Thread rebuilder = new Thread(() -> cacheService.rebuild(key, Duration.ofSeconds(5), () -> {
            loaderStarted.countDown();
            try {
                allowFinish.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return "rebuilt";
        }), "rw-rebuilder");
        rebuilder.start();
        assertThat(loaderStarted.await(5, TimeUnit.SECONDS)).isTrue();

        RLock readLock = redisson.getReadWriteLock(key + ":rwlock").readLock();
        assertThat(readLock.tryLock(150, TimeUnit.MILLISECONDS))
                .as("读写互斥：重建期间读者必须等待（tryLock 超时失败）").isFalse();

        allowFinish.countDown();
        rebuilder.join(5000);

        assertThat(cacheService.get(key)).isEqualTo("rebuilt");
        assertThat(readLock.tryLock(2, TimeUnit.SECONDS))
                .as("重建完成写锁释放，读者必须放行").isTrue();
        readLock.unlock();
    }

    /** 【文章 27-16】类级清场：缓存键与 ":rwlock" 锁键同前缀，SCAN+UNLINK 一并删除 */
    @AfterAll
    static void cleanupKeys() {
        CLEANUP.cleanup();
    }
}