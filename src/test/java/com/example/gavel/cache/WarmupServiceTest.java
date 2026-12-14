package com.example.gavel.cache;

import com.example.gavel.common.RedisKeyConstants;
import com.example.gavel.entity.AuctionSession;
import com.example.gavel.entity.Lot;
import com.example.gavel.repository.AuctionSessionRepository;
import com.example.gavel.repository.LotRepository;
import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.ExternalResidualCleanup;
import com.example.gavel.support.RedisCoordinates;
import com.example.gavel.support.RespClient;
import com.example.gavel.support.TestKeyCleanup;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.io.IOException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【文章 27-16】【复杂】WarmupService 集成测试：五类键预热 + 码同源 + 幂等 + 锁互斥实证。
 *
 * <p>验证什么：
 * <ol>
 *   <li>五类键全量落地：SESSION_INDEX（List 升序）/LOT_DETAIL（8 键）/
 *       RANDOM_CODE（DB 现值同源）/DELAY_QUEUE（ZSET score=endTime 毫秒）/
 *       BLOOM_LOT（预热后拦截不存在 id）；</li>
 *   <li>延时任务载荷精确匹配跨模块契约：{"type":"SESSION_END","sessionId":&lt;long&gt;}；</li>
 *   <li>幂等：重复预热 SESSION_INDEX 不产生重复成员、ZSET 不产生重复任务；</li>
 *   <li>码同源裁定：DB 无码才生成 UUID 去横线并持久化回 DB，
 *       Redis 与 DB 永远同一套码；</li>
 *   <li>多实例锁互斥：别的线程持锁时 warmupAll 立即返回 (0,0,0) 不重复预热。</li>
 * </ol>
 *
 * <p>测试纪律：★RANDOM_CODE 键 @AfterAll 必须清掉——默认 profile 严禁
 * 启动自动预热的同一理由：RANDOM_CODE 键存在会令无码冒烟出价被反查校验
 * 拒绝（M5 冒烟确定性契约）。改码必还原（共享 H2）。
 *
 * <p>语法机制：锁互斥测试用独立线程持锁——Redisson 锁可重入，
 * 同线程再拿会成功，必须跨线程才能模拟"另一个实例"。
 *
 * <p>【复杂】复杂点：①跨线程锁互斥编排——Redisson 锁可重入，
 * 同线程嵌套 tryLock 会成功模拟不出「另一个实例」，必须独立
 * 线程持锁+CountDownLatch 双闩同步（locked 就绪→主线程 warmupAll
 * 必拿不到锁→release 倒计时→awaitTermination(5s)）；②RANDOM_CODE
 * 清场纪律（M5 冒烟确定性契约）——键存在会令无码冒烟出价被
 * 反查校验拒绝，@AfterAll 必须清（默认 profile 严禁启动自动预热
 * 的同一理由）；③布隆位图同生命周期——JVM 内不删（共享单例
 * bloomReady 已置位），登记 ExternalResidualCleanup 退出钩子定向清
 * （与 LotCacheServiceTest 幂等重复登记只清一次）；④码同源跨模块
 * 事故防线——Redis 写新码而 DB 不更新，出价校验读 DB 码与反查键
 * 对不上合法出价被拒；⑤TTL 测量窗口——RANDOM_CODE TTL 对齐
 * 场次窗口±60s，DELAY_QUEUE score=endTime 毫秒精确比对（M3 按
 * 分值取到期任务，score 错一毫秒落槌时刻就漂移）。读者需注意：
 * (0,0,0) 跳过返回是「别人在做」的正常语义不是失败；改 DB 码必
 * finally 还原种子码 GV270008（行数/内容契约冻结）。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：WarmupService 五类键预热全契约——
 *       SESSION_INDEX List 升序/LOT_DETAIL 8 键/RANDOM_CODE DB
 *       同源/DELAY_QUEUE ZSET score=endTime 毫秒+载荷跨模块契约/
 *       BLOOM_LOT 预热后拦截；幂等重跑不产生重复成员；DB 无码
 *       生成 UUID 去横线持久化回 DB；多实例锁互斥跳过 (0,0,0)。</li>
 *   <li><b>②怎么测</b>：真实 Redis+共享 H2+Spring 全装配；键形态/
 *       载荷/score 逐项精确断言，TTL 用场次窗口±60s 区间；锁互斥
 *       用独立线程 tryLock(0,60s)+CountDownLatch 双闩时序编排；
 *       码同源用 updateRandomCode(8L,null) 制造无码后断言 DB/Redis
 *       逐字相同+32 位十六进制形态；@AfterAll 五类生产键 RespClient
 *       定向 UNLINK（RANDOM_CODE 必清）、布隆登记退出钩子、改码
 *       finally 还原。</li>
 *   <li><b>③为什么可以这样测</b>：载荷 JSON/score 毫秒/升序顺序/码
 *       形态是跨模块冻结契约必须精确（score 错一毫秒落槌漂移）；
 *       TTL±60s 区间吸收执行耗时（测量学容忍）；跨线程持锁是
 *       可重入锁语义下模拟「另一个实例」的唯一合法手法；幂等
 *       断言保证预热可安全重跑（运维基本安全感）；RANDOM_CODE
 *       清场是 M5 冒烟确定性契约的前提——残留键会让无码冒烟
 *       出价假红。</li>
 * </ul>
 */
class WarmupServiceTest extends AbstractEmbeddedRedisTest {

    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    /** 布隆拦截验证用的不存在 id（从未 add，预热后必被拒） */
    private static final long GHOST_WARMUP_ID = 44_444_444L;

    private final WarmupService warmupService;
    private final LotCacheService lotCacheService;
    private final LotRepository lotRepository;
    private final AuctionSessionRepository sessionRepository;
    private final StringRedisTemplate stringRedisTemplate;
    private final RedissonClient redisson;

    /** 【文章 27-16】构造器注入：显式 @Autowired，六个依赖一览无余 */
    @Autowired
    WarmupServiceTest(WarmupService warmupService,
                      LotCacheService lotCacheService,
                      LotRepository lotRepository,
                      AuctionSessionRepository sessionRepository,
                      StringRedisTemplate stringRedisTemplate,
                      RedissonClient redisson) {
        this.warmupService = warmupService;
        this.lotCacheService = lotCacheService;
        this.lotRepository = lotRepository;
        this.sessionRepository = sessionRepository;
        this.stringRedisTemplate = stringRedisTemplate;
        this.redisson = redisson;
    }

    /**
     * 【文章 27-16】五类键全量预热：计数 + 键形态 + 载荷 + TTL 逐项钉死。
     *
     * <p>SESSION_INDEX 顺序断言是 LPUSH 反转实现的实证：仓储按 id 升序返回，
     * 反转后左插，最终左起恰为升序（LRANGE 0 -1 直接可用）。
     * DELAY_QUEUE 的 score 用场次 endTime 换算期望毫秒精确比对——
     * M3 按分值取到期任务，score 错一毫秒落槌时刻就漂移。
     */
    @Test
    void warmupAllPopulatesFiveKeyFamilies() {
        WarmupService.WarmupResult result = warmupService.warmupAll();
        assertThat(result.sessions()).isEqualTo(2);
        assertThat(result.lots()).isEqualTo(8);
        assertThat(result.randomCodes()).isEqualTo(8);

        // ① 场次索引：List 左起 id 升序
        assertThat(stringRedisTemplate.opsForList().range(RedisKeyConstants.SESSION_INDEX + 1, 0, -1))
                .containsExactly("1", "2", "3", "4");
        assertThat(stringRedisTemplate.opsForList().range(RedisKeyConstants.SESSION_INDEX + 2, 0, -1))
                .containsExactly("5", "6", "7", "8");

        // ② 拍品详情：8 键全在（LOT_DETAIL 由 LotCacheService 统一写）
        for (long id = 1; id <= 8; id++) {
            assertThat(stringRedisTemplate.hasKey(RedisKeyConstants.LOT_DETAIL + id)).isTrue();
        }

        // ③ 随机码：DB 现值同源（种子 lot1='GV270001'），TTL 对齐场次窗口
        assertThat(stringRedisTemplate.opsForValue().get(RedisKeyConstants.RANDOM_CODE + 1))
                .isEqualTo("GV270001");
        AuctionSession session1 = sessionRepository.findById(1L).orElseThrow();
        long expectedTtl = Duration.between(LocalDateTime.now(), session1.getEndTime()).getSeconds();
        Long actualTtl = stringRedisTemplate.getExpire(RedisKeyConstants.RANDOM_CODE + 1, TimeUnit.SECONDS);
        assertThat(actualTtl).isBetween(expectedTtl - 60, expectedTtl + 60);

        // ④ 延时队列：ZSET 两成员，载荷与 score 精确匹配跨模块契约
        String queueKey = RedisKeyConstants.DELAY_QUEUE + "session";
        assertThat(stringRedisTemplate.opsForZSet().size(queueKey)).isEqualTo(2L);
        String member1 = "{\"type\":\"SESSION_END\",\"sessionId\":1}";
        long expectedScore = session1.getEndTime().atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
        assertThat(stringRedisTemplate.opsForZSet().score(queueKey, member1))
                .isEqualTo((double) expectedScore);
        assertThat(stringRedisTemplate.opsForZSet().score(queueKey,
                "{\"type\":\"SESSION_END\",\"sessionId\":2}")).isNotNull();

        // ⑤ 布隆：预热 add 全量后，不存在 id 被前置拦截
        assertThat(lotCacheService.bloomRejects(GHOST_WARMUP_ID)).isTrue();
    }

    /**
     * 【文章 27-16】幂等：重复预热不产生重复成员。
     *
     * <p>SESSION_INDEX 先 DEL 再 leftPushAll（或 hasKey 跳过）——无论走哪条，
     * 列表长度恒 4；ZADD 同 member 天然去重——队列恒 2。
     * 预热可安全重跑是运维的基本安全感。
     */
    @Test
    void warmupIsIdempotentOnRepeat() {
        warmupService.warmupAll();
        WarmupService.WarmupResult second = warmupService.warmupAll();

        assertThat(second.sessions()).isEqualTo(2);
        assertThat(stringRedisTemplate.opsForList().size(RedisKeyConstants.SESSION_INDEX + 1))
                .as("重复预热不得产生重复成员")
                .isEqualTo(4L);
        assertThat(stringRedisTemplate.opsForZSet().size(RedisKeyConstants.DELAY_QUEUE + "session"))
                .as("ZADD 同 member 去重，任务不重复")
                .isEqualTo(2L);
    }

    /**
     * 【文章 27-16】码同源裁定：DB 无码 → 生成 UUID 去横线 → 持久化回 DB → Redis 同值。
     *
     * <p>★跨模块事故防线：若 Redis 写新码而 DB 不更新，出价校验读 DB 码
     * 与反查键对不上，合法出价被拒。断言 DB 与 Redis 逐字相同，
     * 且新码是 32 位十六进制（UUID 去横线形态，不可枚举）。
     * finally 还原种子码 GV270008（行数/内容契约冻结）。
     */
    @Test
    void missingCodeGeneratesUuidAndPersistsBackToDb() {
        Lot lot8 = lotRepository.findById(8L).orElseThrow();
        String originalCode = lot8.getRandomCode();
        try {
            lotRepository.updateRandomCode(8L, null);

            warmupService.warmupAll();

            String dbCode = lotRepository.findById(8L).orElseThrow().getRandomCode();
            String redisCode = stringRedisTemplate.opsForValue().get(RedisKeyConstants.RANDOM_CODE + 8);
            assertThat(dbCode)
                    .as("DB 无码时必须生成并持久化回 DB（码同源）")
                    .isNotNull()
                    .matches("[0-9a-f]{32}");
            assertThat(redisCode)
                    .as("Redis 反查登记必须与 DB 逐字同源")
                    .isEqualTo(dbCode);
        } finally {
            lotRepository.updateRandomCode(8L, originalCode);
            stringRedisTemplate.delete(RedisKeyConstants.RANDOM_CODE + 8);
        }
    }

    /**
     * 【文章 27-16】多实例锁互斥：别的线程持锁时 warmupAll 跳过返回 (0,0,0)。
     *
     * <p>为什么用独立线程持锁：Redisson 锁可重入——同线程嵌套 tryLock 会成功，
     * 模拟不出"另一个实例"。独立线程持锁 + CountDownLatch 同步时序：
     * 持锁就绪 → 主线程 warmupAll 必拿不到锁 → 释放。
     * 返回 (0,0,0) 是"别人在做"的正常语义，不是失败。
     */
    @Test
    void warmupSkipsWhenAnotherInstanceHoldsLock() throws Exception {
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService holder = Executors.newSingleThreadExecutor();
        try {
            holder.submit(() -> {
                RLock lock = redisson.getLock(RedisKeyConstants.LOCK + "warmup");
                try {
                    if (lock.tryLock(0, 60, TimeUnit.SECONDS)) {
                        locked.countDown();
                        release.await();
                        lock.unlock();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            assertThat(locked.await(5, TimeUnit.SECONDS)).isTrue();

            WarmupService.WarmupResult skipped = warmupService.warmupAll();
            assertThat(skipped.sessions()).isZero();
            assertThat(skipped.lots()).isZero();
            assertThat(skipped.randomCodes()).isZero();
        } finally {
            release.countDown();
            holder.shutdown();
            assertThat(holder.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    /**
     * 【文章 27-16】类级清场：runId 键走 TestKeyCleanup；五类生产键定向 UNLINK。
     * ★RANDOM_CODE 必须清——键存在会令无码冒烟出价被拒（M5 契约）。
     * BLOOM_LOT JVM 内不删（共享单例 bloomReady 标志与位图同生命周期，
     * 见 LotCacheServiceTest）；位图+config 登记 ExternalResidualCleanup，
     * JVM 退出时定向清跨轮残留（任务30 隔离缺口，与 LotCacheServiceTest
     * 幂等重复登记只清一次）。
     * 坐标经 RedisCoordinates 解析：默认内嵌，external 自动跟随云 + db15。
     */
    @AfterAll
    static void cleanupKeys() throws IOException {
        CLEANUP.cleanup();
        // bloom 位图与 config 键：JVM 内不删（同生命周期纪律），登记退出
        // 钩子定向清——external 跨轮残留归零，本地模式登记零操作
        ExternalResidualCleanup.registerKey(RedisKeyConstants.BLOOM_LOT);
        ExternalResidualCleanup.registerKey("{" + RedisKeyConstants.BLOOM_LOT + "}:config");
        try (RespClient client = new RespClient(RedisCoordinates.host(), RedisCoordinates.port(),
                RedisCoordinates.password(), RedisCoordinates.database())) {
            client.command("UNLINK",
                    RedisKeyConstants.LOT_DETAIL + 1, RedisKeyConstants.LOT_DETAIL + 2,
                    RedisKeyConstants.LOT_DETAIL + 3, RedisKeyConstants.LOT_DETAIL + 4,
                    RedisKeyConstants.LOT_DETAIL + 5, RedisKeyConstants.LOT_DETAIL + 6,
                    RedisKeyConstants.LOT_DETAIL + 7, RedisKeyConstants.LOT_DETAIL + 8,
                    RedisKeyConstants.SESSION_INDEX + 1, RedisKeyConstants.SESSION_INDEX + 2,
                    RedisKeyConstants.RANDOM_CODE + 1, RedisKeyConstants.RANDOM_CODE + 2,
                    RedisKeyConstants.RANDOM_CODE + 3, RedisKeyConstants.RANDOM_CODE + 4,
                    RedisKeyConstants.RANDOM_CODE + 5, RedisKeyConstants.RANDOM_CODE + 6,
                    RedisKeyConstants.RANDOM_CODE + 7, RedisKeyConstants.RANDOM_CODE + 8,
                    RedisKeyConstants.DELAY_QUEUE + "session");
        }
    }
}