package com.example.gavel.cache;

import com.example.gavel.common.BusinessException;
import com.example.gavel.common.RedisKeyConstants;
import com.example.gavel.entity.LotCategory;
import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.TestKeyCleanup;
import com.example.gavel.util.ScanCleanupUtil;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 【文章 27-16】【复杂】CategoryService 集成测试：Spring Cache 注解式缓存的键名/TTL/失效实证。
 *
 * <p>验证什么：
 * <ol>
 *   <li>@Cacheable 键全名 = prefixCacheNameWith + 缓存名 + "::" + SpEL 键——
 *       gavel:lot:category:lotCategory::findAll，与 CacheConfig 装配逐段对应；</li>
 *   <li>按名 TTL：lotCategory 落 1 小时（CATEGORY 常量）；</li>
 *   <li>缓存命中实证：改库后读回旧名——方法体根本没执行（AOP 短路）；</li>
 *   <li>buildTree 与 findAll 各占一键（#root.method.name），树结构正确；</li>
 *   <li>@CacheEvict(allEntries=true)：改名后两个键一起消失，再读新名；</li>
 *   <li>异常路径不删缓存（beforeInvocation=false）：rename 不存在分类
 *       抛 404，缓存原样保留。</li>
 * </ol>
 *
 * <p>测试纪律：分类名改库必还原（共享 H2）；缓存键 @AfterAll 经
 * ScanCleanupUtil 按 LOT_CATEGORY 前缀 SCAN+UNLINK 定向清场
 * （该层只有分类缓存键，不误伤他层）。
 *
 * <p>语法机制：注入的 CategoryService 是 AOP 代理——@Cacheable 拦截
 * 发生在跨 Bean 调用上，测试经代理调用正是生产路径。
 *
 * <p>【复杂】复杂点：①命中证明必须行为级——JdbcTemplate 绕过服务层
 * 改库（不触发 @CacheEvict）后读回旧名，证明方法体根本没执行
 * （AOP 短路）；「断言键存在」更弱——键存在但读路径绕过它照样
 * 穿透；②TTL 测量窗口 [3500,3600]s——1 小时基准减去测试执行耗时，
 * 容差吸收耗时非掩盖；③生产前缀缓存键无 runId，TestKeyCleanup
 * 扫不到——@AfterEach 经 ScanCleanupUtil 按 LOT_CATEGORY 前缀定向
 * SCAN+UNLINK（静态 @AfterAll 拿不到注入实例，故用实例级补清），
 * 防残留键污染后续类的「首调写回」断言；④共享 H2 改库必 finally
 * 还原。读者需注意：云 Redis 禁 KEYS（flaky A 类根因），定向清理
 * 必须走 SCAN；allEntries=true 列表与树两键一起清（逐键枚举会漏）；
 * beforeInvocation=false 语义只能由「异常后缓存保留」实证。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：Spring Cache 注解式缓存装配契约——@Cacheable
 *       键全名（前缀+缓存名+"::"+SpEL 方法名）、按名 TTL
 *       （lotCategory 1 小时）、命中短路方法体不执行、buildTree/
 *       findAll 各占一键不串数据、@CacheEvict(allEntries=true) 两键
 *       同清再读新名、异常路径不删缓存。</li>
 *   <li><b>②怎么测</b>：真实 Redis+共享 H2+Spring 上下文（注入的 AOP
 *       代理正是生产路径）；命中证明用改库后读回旧名；TTL 用
 *       getExpire 区间断言；键全名 hasKey 逐段验证；rename 异常
 *       分支用不存在 id 触发 404；@AfterEach ScanCleanupUtil 定向清
 *       生产前缀键，改库 finally 还原。</li>
 *   <li><b>③为什么可以这样测</b>：键名拼法/TTL 基准/失效语义是
 *       CacheConfig 装配的冻结契约，精确断言合法；TTL 区间下界
 *       吸收执行耗时（测量学容忍非掩盖）；「改库后读旧名」是命中
 *       的最强证明——行为断言钉死读路径；生产前缀键按前缀定向
 *       清理是云禁 KEYS 纪律下唯一合法清场形态（该层只有分类
 *       缓存键不误伤他层）。</li>
 * </ul>
 */
class CategoryServiceTest extends AbstractEmbeddedRedisTest {

    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    /** 缓存键全名：前缀 + 缓存名 + "::" + 方法名（SpEL #root.method.name 求值） */
    private static final String FIND_ALL_KEY =
            RedisKeyConstants.LOT_CATEGORY + CategoryService.CACHE_NAME + "::findAll";
    private static final String BUILD_TREE_KEY =
            RedisKeyConstants.LOT_CATEGORY + CategoryService.CACHE_NAME + "::buildTree";

    /** 不存在的分类 id：rename 必 0 行，触发异常分支 */
    private static final long GHOST_CATEGORY_ID = 66_666_666L;

    private final CategoryService categoryService;
    private final RedisTemplate<String, Object> redisTemplate;
    private final JdbcTemplate jdbc;
    private final ScanCleanupUtil scanCleanupUtil;

    /** 【文章 27-16】构造器注入：显式 @Autowired，四个依赖一览无余 */
    @Autowired
    CategoryServiceTest(CategoryService categoryService,
                        RedisTemplate<String, Object> redisTemplate,
                        JdbcTemplate jdbc,
                        ScanCleanupUtil scanCleanupUtil) {
        this.categoryService = categoryService;
        this.redisTemplate = redisTemplate;
        this.jdbc = jdbc;
        this.scanCleanupUtil = scanCleanupUtil;
    }

    /**
     * 【文章 27-16】@Cacheable 写回 + 命中实证 + 按名 TTL。
     *
     * <p>命中证明手法与 LotCacheServiceTest 同款：首调写缓存后直接改库
     * （JdbcTemplate 绕过服务层，不触发 @CacheEvict），再调 findAll——
     * 读到旧名证明方法体未执行（缓存命中）；读到新名说明注解形同虚设。
     * TTL ∈ [3500,3600]s：1 小时基准减去测试执行耗时。
     */
    @Test
    void findAllCachesWithNamedTtlAndHitsWithoutMethodBody() {
        // 清场起点：防上一测试残留键让"首调写回"断言失真
        redisTemplate.delete(FIND_ALL_KEY);

        List<LotCategory> first = categoryService.findAll();
        assertThat(first).hasSize(4);
        assertThat(first.get(0).getName()).isEqualTo("瓷器");

        // 键全名逐段验证：前缀/缓存名/双冒号/方法名
        assertThat(redisTemplate.hasKey(FIND_ALL_KEY)).isTrue();
        Long ttl = redisTemplate.getExpire(FIND_ALL_KEY, TimeUnit.SECONDS);
        assertThat(ttl).isBetween(3500L, 3600L);

        String original = first.get(0).getName();
        try {
            // 改库不失效缓存：命中才读得到旧名
            jdbc.update("UPDATE lot_category SET name = ? WHERE id = ?", "临时改名验证命中", 1L);
            List<LotCategory> second = categoryService.findAll();
            assertThat(second.get(0).getName())
                    .as("二次读必须命中缓存旧名——读到新名说明 @Cacheable 没生效")
                    .isEqualTo(original);
        } finally {
            jdbc.update("UPDATE lot_category SET name = ? WHERE id = ?", original, 1L);
            redisTemplate.delete(FIND_ALL_KEY);
        }
    }

    /**
     * 【文章 27-16】buildTree 独立键 + 树结构正确性。
     *
     * <p>种子四分类全是根（parentId=0）：树 = 4 个根节点、各自 children 空。
     * 键 ::buildTree 与 ::findAll 并存——#root.method.name 让两个方法
     * 各占一键，互不串数据（若共享一键，树会被列表覆盖）。
     */
    @Test
    void buildTreeHasOwnKeyAndAssemblesRoots() {
        redisTemplate.delete(BUILD_TREE_KEY);

        List<CategoryNode> tree = categoryService.buildTree();

        assertThat(redisTemplate.hasKey(BUILD_TREE_KEY)).isTrue();
        assertThat(tree).hasSize(4);
        assertThat(tree).extracting(CategoryNode::getName)
                .containsExactly("瓷器", "书画", "玉器", "杂项");
        assertThat(tree).allSatisfy(node -> {
            assertThat(node.getParentId()).isZero();
            assertThat(node.getChildren()).isEmpty();
        });
        // 两键并存：方法名键策略不串数据
        categoryService.findAll();
        assertThat(redisTemplate.hasKey(FIND_ALL_KEY)).isTrue();
        assertThat(redisTemplate.hasKey(BUILD_TREE_KEY)).isTrue();
    }

    /**
     * 【文章 27-16】@CacheEvict(allEntries=true)：改名后列表与树两键一起消失。
     *
     * <p>allEntries 的价值：列表与树都含旧名，必须一起失效；
     * 逐键枚举会漏（未来新增缓存方法忘了补删键清单）。
     * 失效后再读 findAll 拿到新名——回源重建链路完整。
     */
    @Test
    void renameEvictsAllEntriesAndNextReadSeesNewName() {
        categoryService.findAll();
        categoryService.buildTree();
        assertThat(redisTemplate.hasKey(FIND_ALL_KEY)).isTrue();
        assertThat(redisTemplate.hasKey(BUILD_TREE_KEY)).isTrue();

        String original = categoryService.findAll().get(0).getName();
        try {
            categoryService.renameCategory(1L, "瓷器·改名验证");

            assertThat(redisTemplate.hasKey(FIND_ALL_KEY))
                    .as("allEntries 必须连列表键一起清")
                    .isFalse();
            assertThat(redisTemplate.hasKey(BUILD_TREE_KEY))
                    .as("allEntries 必须连树键一起清")
                    .isFalse();
            assertThat(categoryService.findAll().get(0).getName())
                    .isEqualTo("瓷器·改名验证");
        } finally {
            // 还原名（再走一次 rename，顺带再 evict，清场干净）
            categoryService.renameCategory(1L, original);
        }
    }

    /**
     * 【文章 27-16】异常路径不删缓存：rename 不存在分类抛 404，缓存保留。
     *
     * <p>beforeInvocation 默认 false 的语义：方法抛异常时不执行删除——
     * "更新失败却把缓存清了"会造成无谓回源。断言异常后两键仍在。
     */
    @Test
    void failedRenameKeepsCacheIntact() {
        categoryService.findAll();
        categoryService.buildTree();

        assertThatThrownBy(() -> categoryService.renameCategory(GHOST_CATEGORY_ID, "任意名"))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining(String.valueOf(GHOST_CATEGORY_ID));

        assertThat(redisTemplate.hasKey(FIND_ALL_KEY))
                .as("方法失败不得触发删缓存（beforeInvocation=false）")
                .isTrue();
        assertThat(redisTemplate.hasKey(BUILD_TREE_KEY)).isTrue();
    }

    /**
     * 【文章 27-16】类级清场：runId 键走 TestKeyCleanup；
     * 分类缓存层经 ScanCleanupUtil 按前缀 SCAN+UNLINK（生产清理工具复用，
     * 该层只有本模块的分类缓存键，定向清理不误伤他层）。
     */
    @AfterAll
    static void cleanupKeys() {
        CLEANUP.cleanup();
    }

    /**
     * 【文章 27-16】实例级补清：分类缓存键是生产前缀（无 runId），
     * TestKeyCleanup 扫不到——每个测试方法后按前缀定向清，
     * 防残留键污染后续测试类的"首调写回"断言。
     * 用 @AfterEach 而非 @AfterAll：静态方法拿不到注入的 scanCleanupUtil。
     */
    @org.junit.jupiter.api.AfterEach
    void evictCategoryCacheLayer() {
        scanCleanupUtil.cleanupByPattern(RedisKeyConstants.LOT_CATEGORY + "*");
    }
}