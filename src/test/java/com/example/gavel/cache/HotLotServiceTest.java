package com.example.gavel.cache;

import com.example.gavel.common.RedisKeyConstants;
import com.example.gavel.common.TtlConstants;
import com.example.gavel.entity.Lot;
import com.example.gavel.repository.LotRepository;
import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.RedisCoordinates;
import com.example.gavel.support.RespClient;
import com.example.gavel.support.TestKeyCleanup;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.RedisTemplate;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【文章 27-16】【复杂】HotLotService 集成测试：逻辑过期 + L1 本地缓存 + 异步重建实证。
 *
 * <p>验证什么：
 * <ol>
 *   <li>首次加载：HOT_LOT 键<b>永不物理过期</b>（TTL=-1），值内 logicalExpireAt
 *       ≈ now+30min——逻辑过期的"永远有值"承诺；</li>
 *   <li>L1 命中零网络：Redis 键被删后 L1 仍能在 5s 窗口内服务数据；</li>
 *   <li>逻辑过期：读线程立即拿旧值不阻塞，异步重建完成后 Redis 是新值
 *       （改库制造新旧差异，轮询等待重建落地）；</li>
 *   <li>不存在 id：data=null 哨兵条目，逻辑过期与防穿透合流；</li>
 *   <li>evictHotLot 双删：Redis 键 + 本机 L1 一起清；</li>
 *   <li>purgeExpiredL1：未过期条目保留、过期条目清除（等真实 5s TTL 到期）。</li>
 * </ol>
 *
 * <p>测试纪律：改库必还原；HOT_LOT 生产键 @AfterAll 定向 UNLINK；
 * 异步重建等待用带期限轮询（5s）而非无限 join——防假死。
 *
 * <p>语法机制：l1View() 是包级可见白盒口子（生产不暴露内部结构），
 * 测试同包 com.example.gavel.cache 才能访问——最小观察面纪律。
 *
 * <p>【复杂】复杂点：①异步重建编排——逻辑过期读线程立即拿旧值
 * 零阻塞，重建在 gavelAsyncExecutor 上异步完成，测试用 5s 期限
 * 轮询（50ms 步长）等落地而非无限 join（防假死）；轮询读 Redis
 * 而非再调 getHotLot——重建完成后 L1 仍是旧条目（5s TTL 未到），
 * 直接观察 Redis 才能钉死「异步重建真的发生了」；②确定性构造
 * 过期态——先改 DB 价再手动写携带旧价+过去过期时刻的条目，
 * 等价于「已逻辑过期的热点键」，避免等真实 30min；③L1 清理
 * 刻意等真实 5s TTL 到期——不用反射篡改 storedAt（白盒造假会
 * 掩盖真实时间逻辑缺陷）；④测量窗口——logicalExpireAt∈
 * now+30min±60s；TTL=-1 是逻辑过期方案的命门（物理过期会破坏
 * 「永远有值」承诺，击穿复发）。读者需注意：evictHotLot 只清
 * 本实例 L1，其他实例等 5s 自然到期（生产语义边界）；HOT_LOT
 * 生产键 @AfterAll 经 RespClient 定向 UNLINK（坐标 RedisCoordinates
 * 解析跟随双模式）。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：热点逻辑过期方案全契约——HOT_LOT 键永不
 *       物理过期（TTL=-1）、logicalExpireAt≈now+30min、L1 命中
 *       零网络（Redis 键删后仍服务）、逻辑过期立即返旧值+异步
 *       重建落新值、不存在 id 写 data=null 哨兵（逻辑过期与防穿透
 *       合流）、evict 双删（Redis+L1）、purgeExpiredL1 保留未过期
 *       清除过期。</li>
 *   <li><b>②怎么测</b>：真实 Redis+共享 H2+Spring 上下文；确定性构造
 *       过期态（改 DB 价+手动写过去过期条目）；异步重建用 5s
 *       期限轮询直接观察 Redis 键；L1 观察走包级可见 l1View()
 *       白盒口子（最小观察面）；L1 到期刻意 Thread.sleep(5100)
 *       等真实 TTL；改库 finally 还原，生产键 @AfterAll RespClient
 *       定向 UNLINK。</li>
 *   <li><b>③为什么可以这样测</b>：TTL=-1/哨兵形态/双删行为是确定性
 *       契约精确断言；logicalExpireAt±60s 区间吸收执行耗时（测量学
 *       容忍）；期限轮询把异步不确定性化为有界等待——超时即红
 *       不挂死；等真实 5s 而非反射改时间是「宁慢勿假」的测量
 *       纪律——白盒造假会掩盖真实时间逻辑的缺陷。</li>
 * </ul>
 */
class HotLotServiceTest extends AbstractEmbeddedRedisTest {

    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    /** 不存在的热点 id：重建写 data=null 哨兵条目 */
    private static final long GHOST_HOT_ID = 55_555_555L;

    private final HotLotService hotLotService;
    private final LotRepository lotRepository;
    private final RedisTemplate<String, Object> redisTemplate;

    /** 【文章 27-16】构造器注入：显式 @Autowired，三个依赖一览无余 */
    @Autowired
    HotLotServiceTest(HotLotService hotLotService,
                      LotRepository lotRepository,
                      RedisTemplate<String, Object> redisTemplate) {
        this.hotLotService = hotLotService;
        this.lotRepository = lotRepository;
        this.redisTemplate = redisTemplate;
    }

    /**
     * 【文章 27-16】首次加载：键无物理 TTL + 逻辑过期时刻 ≈ now+30min + L1 回填。
     *
     * <p>TTL=-1 是逻辑过期方案的命门：若键设了物理 TTL，到期瞬间键消失
     * 退回"首次加载"路径，"永远有值可读"的承诺即被破坏（击穿复发）。
     * logicalExpireAt 区间断言验证重建写入的过期时刻 = now + HOT_LOGICAL_BASE。
     */
    @Test
    void initialLoadWritesEntryWithoutPhysicalTtl() {
        Lot seed = lotRepository.findAll().get(0);
        long id = seed.getId();
        String key = RedisKeyConstants.HOT_LOT + id;
        hotLotService.evictHotLot(id);

        Optional<Lot> loaded = hotLotService.getHotLot(id);
        assertThat(loaded).isPresent();
        assertThat(loaded.get().getTitle()).isEqualTo(seed.getTitle());

        assertThat(redisTemplate.getExpire(key, TimeUnit.SECONDS))
                .as("HOT_LOT 键必须永不物理过期（-1），过期判定在值内部")
                .isEqualTo(-1L);
        Object cached = redisTemplate.opsForValue().get(key);
        assertThat(cached).isInstanceOf(HotLotEntry.class);
        HotLotEntry entry = (HotLotEntry) cached;
        long now = System.currentTimeMillis();
        assertThat(entry.getLogicalExpireAt())
                .isBetween(now + TtlConstants.HOT_LOGICAL_BASE.toMillis() - 60_000L,
                        now + TtlConstants.HOT_LOGICAL_BASE.toMillis() + 60_000L);
        assertThat(hotLotService.l1View()).containsKey(id);

        hotLotService.evictHotLot(id);
    }

    /**
     * 【文章 27-16】L1 命中零网络：Redis 键消失后 L1 仍服务数据。
     *
     * <p>证明手法：首次加载回填 L1 后，直接删 Redis 键（模拟运维清理/
     * Redis 故障摘键）——getHotLot 仍返回数据，证明读路径被 L1 挡在
     * JVM 内存里，连 Redis 网络往返都没发生。5s TTL 内本断言确定性成立。
     */
    @Test
    void l1HitServesDataEvenWhenRedisKeyGone() {
        Lot seed = lotRepository.findAll().get(1);
        long id = seed.getId();
        hotLotService.evictHotLot(id);

        hotLotService.getHotLot(id);
        assertThat(hotLotService.l1View()).containsKey(id);

        // 摘掉 Redis 键：L1 命中才拿得到数据
        redisTemplate.delete(RedisKeyConstants.HOT_LOT + id);
        Optional<Lot> fromL1 = hotLotService.getHotLot(id);
        assertThat(fromL1).isPresent();
        assertThat(fromL1.get().getTitle()).isEqualTo(seed.getTitle());

        hotLotService.evictHotLot(id);
    }

    /**
     * 【文章 27-16】逻辑过期核心：立即返回旧值 + 异步重建落地新值。
     *
     * <p>确定性构造过期态：先改 DB 价（新值），再手动写入携带旧价 Lot、
     * logicalExpireAt=过去时刻的条目——等价于"一个已逻辑过期的热点键"。
     * getHotLot 必须立即返回旧价（读线程零阻塞，不等待重建）；
     * 随后异步重建在 gavelAsyncExecutor 上完成，轮询 Redis 键直到
     * logicalExpireAt 刷新为未来时刻，断言 data 已是 DB 新价。
     *
     * <p>为什么轮询读 Redis 而非再调 getHotLot：重建完成后 L1 里仍是
     * 旧条目（5s TTL 未到），getHotLot 会命中 L1 旧值——直接观察 Redis
     * 才能钉死"异步重建真的发生了"。
     */
    @Test
    void logicalExpireServesStaleThenRebuildsAsync() throws Exception {
        Lot seed = lotRepository.findAll().get(2);
        long id = seed.getId();
        String key = RedisKeyConstants.HOT_LOT + id;
        BigDecimal original = seed.getCurrentPrice();
        BigDecimal raised = original.add(new BigDecimal("2000.00"));
        hotLotService.evictHotLot(id);

        try {
            lotRepository.updateCurrentPrice(id, raised);
            // 手动构造逻辑过期态：旧价数据 + 过去的过期时刻
            redisTemplate.opsForValue().set(key,
                    new HotLotEntry(seed, System.currentTimeMillis() - 1_000L));

            Optional<Lot> stale = hotLotService.getHotLot(id);
            assertThat(stale).isPresent();
            assertThat(stale.get().getCurrentPrice())
                    .as("逻辑过期必须立即返回旧值——读线程零阻塞")
                    .isEqualByComparingTo(original);

            // 轮询等待异步重建落地（5s 期限防假死）
            long deadline = System.currentTimeMillis() + 5_000L;
            HotLotEntry rebuilt = null;
            while (System.currentTimeMillis() < deadline) {
                Object cached = redisTemplate.opsForValue().get(key);
                if (cached instanceof HotLotEntry entry
                        && entry.getLogicalExpireAt() > System.currentTimeMillis()) {
                    rebuilt = entry;
                    break;
                }
                Thread.sleep(50L);
            }
            assertThat(rebuilt)
                    .as("异步重建必须在期限内完成（logicalExpireAt 刷新为未来）")
                    .isNotNull();
            assertThat(rebuilt.getData().getCurrentPrice())
                    .as("重建后 Redis 必须是 DB 新价")
                    .isEqualByComparingTo(raised);
        } finally {
            lotRepository.updateCurrentPrice(id, original);
            hotLotService.evictHotLot(id);
        }
    }

    /**
     * 【文章 27-16】不存在 id：data=null 哨兵条目，再读仍空（L1 命中哨兵）。
     *
     * <p>逻辑过期与防穿透合流：不存在的热点 id 同样只回源一次，
     * 哨兵条目让后续读在缓存层就被挡回。
     */
    @Test
    void missingHotLotWritesNullDataSentinel() {
        hotLotService.evictHotLot(GHOST_HOT_ID);

        assertThat(hotLotService.getHotLot(GHOST_HOT_ID)).isEmpty();
        Object cached = redisTemplate.opsForValue().get(RedisKeyConstants.HOT_LOT + GHOST_HOT_ID);
        assertThat(cached).isInstanceOf(HotLotEntry.class);
        assertThat(((HotLotEntry) cached).getData()).isNull();

        // 再读命中哨兵（L1 或 Redis），仍空且不回源
        assertThat(hotLotService.getHotLot(GHOST_HOT_ID)).isEmpty();

        hotLotService.evictHotLot(GHOST_HOT_ID);
    }

    /**
     * 【文章 27-16】evictHotLot 双删：Redis 键与本机 L1 一起清。
     *
     * <p>边界注释（生产语义）：本方法只能清本实例 L1，其他实例的 L1
     * 要等 5s TTL 自然到期——单实例测试里双删后两边都必须干净。
     */
    @Test
    void evictRemovesBothRedisKeyAndL1() {
        Lot seed = lotRepository.findAll().get(3);
        long id = seed.getId();
        hotLotService.getHotLot(id);
        assertThat(redisTemplate.hasKey(RedisKeyConstants.HOT_LOT + id)).isTrue();
        assertThat(hotLotService.l1View()).containsKey(id);

        hotLotService.evictHotLot(id);

        assertThat(redisTemplate.hasKey(RedisKeyConstants.HOT_LOT + id)).isFalse();
        assertThat(hotLotService.l1View()).doesNotContainKey(id);
    }

    /**
     * 【文章 27-16】L1 定时清理：未过期保留、过期清除。
     *
     * <p>本测试刻意等待真实 5s TTL 到期（L1_TTL_MILLIS=5000）——
     * 不用反射篡改 storedAt（白盒造假会掩盖真实时间逻辑的缺陷）。
     * 5s 等待换一个确定性断言，成本可接受。
     */
    @Test
    void purgeKeepsFreshEntriesAndRemovesExpired() throws Exception {
        Lot seed = lotRepository.findAll().get(4);
        long id = seed.getId();
        hotLotService.evictHotLot(id);
        hotLotService.getHotLot(id);
        assertThat(hotLotService.l1View()).containsKey(id);

        // 未过期：清理不得误删活跃条目
        hotLotService.purgeExpiredL1();
        assertThat(hotLotService.l1View()).containsKey(id);

        // 等真实 TTL 到期（5s + 100ms 余量）
        Thread.sleep(5_100L);
        hotLotService.purgeExpiredL1();
        assertThat(hotLotService.l1View())
                .as("过期条目必须被定时清理清除——防冷键长期占位")
                .doesNotContainKey(id);

        hotLotService.evictHotLot(id);
    }

    /**
     * 【文章 27-16】类级清场：runId 键走 TestKeyCleanup；
     * HOT_LOT 生产键（种子 1..8 + ghost）经 RespClient 定向 UNLINK。
     * 重建锁正常路径已 unlock 释放，无残留。
     * 坐标经 RedisCoordinates 解析：默认内嵌，external 自动跟随云 + db15。
     */
    @AfterAll
    static void cleanupKeys() throws IOException {
        CLEANUP.cleanup();
        try (RespClient client = new RespClient(RedisCoordinates.host(), RedisCoordinates.port(),
                RedisCoordinates.password(), RedisCoordinates.database())) {
            client.command("UNLINK",
                    RedisKeyConstants.HOT_LOT + 1, RedisKeyConstants.HOT_LOT + 2,
                    RedisKeyConstants.HOT_LOT + 3, RedisKeyConstants.HOT_LOT + 4,
                    RedisKeyConstants.HOT_LOT + 5, RedisKeyConstants.HOT_LOT + 6,
                    RedisKeyConstants.HOT_LOT + 7, RedisKeyConstants.HOT_LOT + 8,
                    RedisKeyConstants.HOT_LOT + GHOST_HOT_ID);
        }
    }
}