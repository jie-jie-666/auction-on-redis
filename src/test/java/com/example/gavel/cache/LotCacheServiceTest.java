package com.example.gavel.cache;

import com.example.gavel.common.RedisKeyConstants;
import com.example.gavel.entity.Lot;
import com.example.gavel.repository.LotRepository;
import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.ExternalResidualCleanup;
import com.example.gavel.support.RedisCoordinates;
import com.example.gavel.support.RespClient;
import com.example.gavel.support.TestKeyCleanup;
import com.example.gavel.util.RedisCacheUtil;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.RedisTemplate;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【文章 27-16】【复杂】LotCacheService 集成测试：Cache-Aside 三层防线逐层实证。
 *
 * <p>验证什么：
 * <ol>
 *   <li>未命中回源写回 + 随机 TTL 落在 [30min, 35min] 窗口；</li>
 *   <li>二次读命中缓存——用"改库后读回旧值"实证缓存真的挡在 DB 前面；</li>
 *   <li>布隆拦截不存在的 id：零缓存键、零回源；</li>
 *   <li>布隆误判放行 → 查库为空 → 哨兵写回（5min 短 TTL）→ 再读命中哨兵；</li>
 *   <li>主动失效与预热写入共用同一键与 TTL 策略。</li>
 * </ol>
 *
 * <p>测试纪律：
 * <ul>
 *   <li>改库必还原（try/finally）——命名 H2 库跨测试类共享，
 *       残留改价会污染后续类的种子断言；</li>
 *   <li>生产前缀键（LOT_DETAIL）@AfterAll 经 RespClient 定向 UNLINK——
 *       TestKeyCleanup 只扫 runId 前缀，生产键必须显式列出清理；</li>
 *   <li>BLOOM_LOT 位图 JVM 内刻意<b>不删</b>：Spring 上下文缓存复用同一
 *       LotCacheService 单例，其 bloomReady 标志已置位——删掉位图后
 *       后续类不会重新 tryInit/灌库，contains 全假会误拒真实拍品。
 *       位图内容只增不减且全是真实 id+无害测试 id。跨轮残留由
 *       ExternalResidualCleanup 登记、JVM 退出钩子定向清（任务30：
 *       不带 runId 前缀的键 TestKeyCleanup 扫不到，退出时已无读方，
 *       删除安全；本地内嵌随进程销毁无需钩子）。</li>
 * </ul>
 *
 * <p>语法机制：extends AbstractEmbeddedRedisTest 一行接入共享内嵌 Redis；
 * 测试构造器显式 @Autowired（漏标报 No ParameterResolver registered）；
 * 金额断言 isEqualByComparingTo（只比数值不比标度）。
 *
 * <p>【复杂】复杂点：①布隆位图同生命周期纪律——BLOOM_LOT JVM 内
 * 刻意不删：Spring 上下文缓存复用同一 LotCacheService 单例，其
 * bloomReady 已置位，删位图后续类不会重新初始化/灌库，contains
 * 全假会误拒真实拍品；跨轮残留登记 ExternalResidualCleanup，JVM
 * 退出钩子定向清（退出时已无读方删除安全；本地内嵌随进程销毁
 * 无需钩子）；②布隆误判无法自然稳定复现（1% 概率）——
 * bloomAddAll 主动把不存在 id 加进位图，等价于「误判放行」分支
 * 的确定性触发；③命中证明行为级——改 DB 价后读回旧价证明二次
 * 读根本没碰 DB；④TTL 测量窗口 [1800,2100]s（randomTtl 30min+
 * 5min 抖动）。读者需注意：bloomRejects 测试必须先
 * bloomAddAll(空列表) 触发懒初始化——JUnit 方法顺序不保证，
 * 未初始化 bloomReady=false 恒放行会假红；生产前缀键
 * TestKeyCleanup 扫不到，@AfterAll RespClient 显式列出清理（坐标
 * 经 RedisCoordinates，旧硬编码内嵌坐标云侧会连错实例/错库）。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：Cache-Aside 三层防线逐层契约——未命中回源
 *       写回+随机 TTL 窗口、二次读命中（改库读旧价）、布隆前置
 *       拦截不存在 id（零缓存键零回源）、误判放行→查库空→哨兵
 *       写回（5min 短 TTL）→再读命中哨兵、evict 主动失效回源、
 *       预热写入与懒加载同键同 TTL 策略。</li>
 *   <li><b>②怎么测</b>：真实 Redis+共享 H2+Spring 上下文；命中证明用
 *       updateCurrentPrice 改库后读回旧价（finally 还原）；布隆
 *       误判用 bloomAddAll 主动加 ghost id 确定性触发；TTL 用
 *       getExpire 区间断言；键形态 isInstanceOf(Lot/CacheNullValue)
 *       ——@class 指纹还原而非 LinkedHashMap；@AfterAll runId 键走
 *       TestKeyCleanup、生产键 RespClient 定向 UNLINK、布隆位图
 *       登记退出钩子 JVM 内不删。</li>
 *   <li><b>③为什么可以这样测</b>：布隆「说没有一定没有」的数学性质
 *       使拦截断言确定性合法（8 个真实 id 下误判概率约 1e-21）；
 *       TTL 区间/哨兵短 TTL 是策略窗口，容差吸收执行耗时非掩盖；
 *       「改库后读旧价」行为断言钉死读路径（强于键存在断言）；
 *       位图同生命周期+退出钩子清场是共享单例上下文复用下唯一
 *       安全组合——JVM 内删位图会误拒真实拍品，不删则跨轮残留，
 *       退出时无读方删除安全。</li>
 * </ul>
 */
class LotCacheServiceTest extends AbstractEmbeddedRedisTest {

    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    /** 布隆误判模拟用的不存在 id：add 进位图后放行，查库必空 → 哨兵路径 */
    private static final long GHOST_SENTINEL_ID = 999_999L;

    /** 布隆拦截用的不存在 id：从未 add，contains 必假 → 直接拒绝 */
    private static final long GHOST_REJECTED_ID = 88_888_888L;

    private final LotCacheService lotCacheService;
    private final LotRepository lotRepository;
    private final RedisCacheUtil cacheUtil;
    private final RedisTemplate<String, Object> redisTemplate;

    /** 【文章 27-16】构造器注入：显式 @Autowired，四个依赖一览无余 */
    @Autowired
    LotCacheServiceTest(LotCacheService lotCacheService,
                        LotRepository lotRepository,
                        RedisCacheUtil cacheUtil,
                        RedisTemplate<String, Object> redisTemplate) {
        this.lotCacheService = lotCacheService;
        this.lotRepository = lotRepository;
        this.cacheUtil = cacheUtil;
        this.redisTemplate = redisTemplate;
    }

    /**
     * 【文章 27-16】回源写回 + 缓存命中实证：本类最核心的一条测试。
     *
     * <p>命中证明手法：首读写回缓存后，直接改 DB 价格，再读——
     * 若读到的是<b>旧价</b>，证明第二次读根本没碰 DB（缓存命中）；
     * 若读到新价则说明缓存形同虚设。这比"断言键存在"更强：
     * 键存在但读路径绕过它照样穿透，行为断言才能钉死读路径。
     *
     * <p>TTL 区间断言：randomTtl(30min, 5min) ∈ [1800, 2100] 秒——
     * 下界验证基准不丢，上界验证抖动不越窗。改价在 finally 还原，
     * 断言失败也不污染共享库。
     */
    @Test
    void missWritesBackThenSecondReadHitsCache() {
        Lot seed = lotRepository.findAll().get(0);
        long id = seed.getId();
        String key = RedisKeyConstants.LOT_DETAIL + id;
        cacheUtil.delete(key);

        Optional<Lot> first = lotCacheService.getLotDetail(id);
        assertThat(first).isPresent();
        assertThat(first.get().getTitle()).isEqualTo(seed.getTitle());

        // 写回形态：JSON 带 @class 指纹，读回还原为 Lot 而非 LinkedHashMap
        assertThat(redisTemplate.opsForValue().get(key)).isInstanceOf(Lot.class);
        Long ttl = redisTemplate.getExpire(key, TimeUnit.SECONDS);
        assertThat(ttl).isBetween(1800L, 2100L);

        BigDecimal originalPrice = seed.getCurrentPrice();
        try {
            // 改库制造"缓存与库不一致"：命中缓存才读得到旧价
            lotRepository.updateCurrentPrice(id, originalPrice.add(new BigDecimal("123.45")));
            Optional<Lot> second = lotCacheService.getLotDetail(id);
            assertThat(second).isPresent();
            assertThat(second.get().getCurrentPrice())
                    .as("二次读必须命中缓存旧价——读到新价说明读路径绕过了缓存")
                    .isEqualByComparingTo(originalPrice);
        } finally {
            lotRepository.updateCurrentPrice(id, originalPrice);
            cacheUtil.delete(key);
        }
    }

    /**
     * 【文章 27-16】布隆前置拦截：不存在的 id 零 GET、零 DB、零缓存键。
     *
     * <p>断言"键不存在"是关键——若拦截失效走了回源，
     * 空结果会写哨兵键，键存在即证明防线被绕过。
     * 88888888 从未 add 进位图，8 个真实 id 下误判概率约 1e-21，
     * 断言确定性足够（布隆"说没有一定没有"的数学性质）。
     */
    @Test
    void bloomRejectsUnknownIdWithoutCacheKey() {
        // 先触发布隆懒初始化（空列表不加 id）：bloomRejects 未就绪时放行是生产语义
        // （宁可多查不可误拒），JUnit 方法顺序不保证本方法在其他预热方法之后跑，
        // 不先初始化则 bloomReady=false 恒返回 false，断言会假红
        lotCacheService.bloomAddAll(List.of());
        assertThat(lotCacheService.bloomRejects(GHOST_REJECTED_ID)).isTrue();
        assertThat(lotCacheService.getLotDetail(GHOST_REJECTED_ID)).isEmpty();
        assertThat(redisTemplate.hasKey(RedisKeyConstants.LOT_DETAIL + GHOST_REJECTED_ID))
                .as("布隆拦截路径不得产生任何缓存键（含哨兵）")
                .isFalse();
    }

    /**
     * 【文章 27-16】哨兵防穿透：布隆误判放行 → 查库空 → 写 CacheNullValue。
     *
     * <p>误判无法自然稳定复现（1% 概率），这里用 bloomAddAll 把不存在 id
     * 主动加进位图——等价于"误判放行"分支的确定性触发。
     * 哨兵 TTL ≤ 5min：新拍品上架后最多 5 分钟可见，短 TTL 是哨兵策略的一半。
     * 再读仍空且键仍是哨兵——证明第二次读没有回源。
     */
    @Test
    void missingLotWritesSentinelWithShortTtl() {
        String key = RedisKeyConstants.LOT_DETAIL + GHOST_SENTINEL_ID;
        cacheUtil.delete(key);
        lotCacheService.bloomAddAll(List.of(GHOST_SENTINEL_ID));

        assertThat(lotCacheService.getLotDetail(GHOST_SENTINEL_ID)).isEmpty();
        assertThat(redisTemplate.opsForValue().get(key)).isInstanceOf(CacheNullValue.class);
        Long ttl = redisTemplate.getExpire(key, TimeUnit.SECONDS);
        assertThat(ttl).isBetween(1L, 300L);

        // 二次读命中哨兵：仍空、键形态不变（没有回源重建）
        assertThat(lotCacheService.getLotDetail(GHOST_SENTINEL_ID)).isEmpty();
        assertThat(redisTemplate.opsForValue().get(key)).isInstanceOf(CacheNullValue.class);
        cacheUtil.delete(key);
    }

    /**
     * 【文章 27-16】主动失效：evict 后键消失，再读回源拿 DB 最新值。
     * 写路径"先更库再删缓存"的删除半步独立验证（完整时序在一致性服务测试）。
     */
    @Test
    void evictRemovesKeyAndNextReadReloads() {
        Lot seed = lotRepository.findAll().get(1);
        long id = seed.getId();
        String key = RedisKeyConstants.LOT_DETAIL + id;

        lotCacheService.getLotDetail(id);
        assertThat(redisTemplate.hasKey(key)).isTrue();

        lotCacheService.evictLotDetail(id);
        assertThat(redisTemplate.hasKey(key)).isFalse();

        Optional<Lot> reloaded = lotCacheService.getLotDetail(id);
        assertThat(reloaded).isPresent();
        assertThat(reloaded.get().getCurrentPrice()).isEqualByComparingTo(seed.getCurrentPrice());
        cacheUtil.delete(key);
    }

    /**
     * 【文章 27-16】预热写入与懒加载同键同策略：warmLotDetail 写回的键
     * 必须能被 getLotDetail 直接命中，TTL 同落随机窗口——
     * 两条写入路径策略漂移会让预热键与懒加载键寿命不一致（防雪崩破口）。
     */
    @Test
    void warmWriteSharesKeyAndTtlPolicyWithLazyLoad() {
        Lot seed = lotRepository.findAll().get(2);
        String key = RedisKeyConstants.LOT_DETAIL + seed.getId();
        cacheUtil.delete(key);

        lotCacheService.warmLotDetail(seed);
        assertThat(redisTemplate.opsForValue().get(key)).isInstanceOf(Lot.class);
        Long ttl = redisTemplate.getExpire(key, TimeUnit.SECONDS);
        assertThat(ttl).isBetween(1800L, 2100L);

        Optional<Lot> hit = lotCacheService.getLotDetail(seed.getId());
        assertThat(hit).isPresent();
        assertThat(hit.get().getTitle()).isEqualTo(seed.getTitle());
        cacheUtil.delete(key);
    }

    /**
     * 【文章 27-16】类级清场：runId 键走 TestKeyCleanup；
     * 生产前缀键经 RespClient 定向 UNLINK（SCAN/UNLINK 纪律，严禁 KEYS/FLUSH）。
     * BLOOM_LOT JVM 内不删（共享单例 bloomReady 标志与位图必须同生命周期，
     * 见类注释）；位图+config 登记 ExternalResidualCleanup，JVM 退出时
     * 定向清跨轮残留（任务30 隔离缺口：不带 runId 前缀的键扫不到）。
     *
     * <p>坐标取法：RedisCoordinates（support 公开工具，任务26 开放可见性）
     * 统一解析系统属性 → 环境变量 → 缺省：默认模式与内嵌坐标一致，
     * external 模式自动跟随云坐标 + 密码 + db15——旧写法硬编码
     * EmbeddedRedisServer.HOST + null + db0，云侧清理会连错实例/错库。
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
            // 种子 id 1..8 固定（行数契约冻结）+ 两个测试 ghost id
            client.command("UNLINK",
                    RedisKeyConstants.LOT_DETAIL + 1, RedisKeyConstants.LOT_DETAIL + 2,
                    RedisKeyConstants.LOT_DETAIL + 3, RedisKeyConstants.LOT_DETAIL + 4,
                    RedisKeyConstants.LOT_DETAIL + 5, RedisKeyConstants.LOT_DETAIL + 6,
                    RedisKeyConstants.LOT_DETAIL + 7, RedisKeyConstants.LOT_DETAIL + 8,
                    RedisKeyConstants.LOT_DETAIL + GHOST_SENTINEL_ID,
                    RedisKeyConstants.LOT_DETAIL + GHOST_REJECTED_ID);
        }
    }
}