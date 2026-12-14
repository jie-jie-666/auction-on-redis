package com.example.gavel.util;

import com.example.gavel.cache.LotCacheService;
import com.example.gavel.common.RedisKeyConstants;
import com.example.gavel.entity.Lot;
import com.example.gavel.repository.LotRepository;
import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.RedisCoordinates;
import com.example.gavel.support.RespClient;
import com.example.gavel.support.TestKeyCleanup;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.RedisTemplate;

import java.io.IOException;
import java.time.Duration;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【文章 27-16】【复杂】缓存 AOP 总开关·关闭态测试（注解式路线，gavel.cache.enabled=false）。
 *
 * <p>验证什么（短路语义逐条钉死）：
 * <ol>
 *   <li>get/slidingGet → null：键明明存在也返回 null（"未命中"语义，
 *       调用方自然降级查库）；</li>
 *   <li>set → 空操作：调用后键不被写入；</li>
 *   <li>delete → false 且键原样保留（"没删掉"的真实语义）；</li>
 *   <li>行为级降级：LotCacheService.getLotDetail 仍返回正确 DB 数据，
 *       且不写缓存键——系统退回"无缓存但可用"形态。</li>
 * </ol>
 *
 * <p>上下文隔离：叠加 @SpringBootTest(properties="gavel.cache.enabled=false")
 * 覆盖父类注解（就近优先）——与默认上下文（enabled=true）是两个 Spring 上下文，
 * 但共享同一内嵌 Redis 与 H2。@ContextConfiguration(initializers) 沿父类继承，
 * 内嵌坐标注入不丢。开关开启态对照在 RedisCacheUtilTest。
 *
 * <p>★静默降级风险（注释讲透）：关闭后系统"看起来完全正常"——不报错、
 * 功能正确，但每个请求都打到 DB。本测试证明"功能正确"，生产还必须配套
 * 命中率/DB QPS 监控告警，否则洪峰下 DB 被打穿而无人察觉。
 *
 * <p>语法机制：注入的 RedisCacheUtil 是 AOP 代理——@Around 拦截
 * 发生在跨 Bean 调用上；测试经代理调用正是生产降级路径。
 *
 * <p>【复杂】复杂点：①AOP 短路语义逐条钉死——get/slidingGet 键存在也
 * 返回 null、set 空操作键不写、delete false 且键保留，短路发生在方法体
 * 执行之前（切面不调 proceed），用 redisTemplate 直写键绕过被拦截的 util
 * 证明键真实存在；②双上下文隔离——@SpringBootTest(properties) 就近覆盖
 * 父类注解，与默认上下文（enabled=true）是两个 Spring 上下文但共享同一
 * 内嵌 Redis 与 H2，initializer 沿父类继承坐标不丢；③行为级降级 + 静默
 * 风险——getLotDetail 仍返回正确 DB 数据且不写 LOT_DETAIL 键，"功能正确"
 * 证明不了"性能安全"；④清场特殊性——LOT_DETAIL+1 生产键经 RespClient
 * 定向 UNLINK（RedisCoordinates 解析坐标，external 自动跟随云 + db15）。
 * 读者需注意：关闭后系统"看起来完全正常"但每请求打 DB，生产必须配套
 * 命中率/DB QPS 监控告警，否则洪峰下 DB 被打穿而无人察觉。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：缓存 AOP 总开关关闭态（gavel.cache.enabled=false）
 *       的全契约——get/slidingGet 短路 null（未命中语义，调用方自然降级
 *       查库）、set 空操作（键不落 Redis）、delete false 且键原样保留
 *       （"没删掉"的真实语义）、LotCacheService.getLotDetail 行为级降级
 *       （仍返回正确 DB 数据且不写缓存键）。对应 Cache-Aside 架构的
 *       "缓存可选性"：DB 才是事实源，缓存层可被整体摘掉而功能不坏。</li>
 *   <li><b>②怎么测</b>：真实 Redis（内嵌单例/external 云 db15）+
 *       @SpringBootTest(properties="gavel.cache.enabled=false") 就近覆盖
 *       父类注解构建独立关闭态上下文；redisTemplate 直写键绕过被拦截的
 *       util 证明键存在，再经 AOP 代理调用断言短路（经代理调用正是生产
 *       降级路径）；getLotDetail 走真实 LotRepository 查 H2 种子；
 *       @AfterAll runId 键走 TestKeyCleanup、LOT_DETAIL+1 生产键走
 *       RespClient 定向 UNLINK。超时预算继承基类 30s。</li>
 *   <li><b>③为什么可以这样测</b>：短路是 @Around 切面的确定性语义
 *       （不调 proceed），null/false/键不写都是精确断言无需容忍窗口；
 *       双上下文共享内嵌单例由 support 机制保证（initializer 沿父类继承，
 *       坐标不丢），不会重复起 Redis；"功能正确"证明降级不坏业务，但
 *       证明不了"性能安全"——故注释讲透静默降级风险，生产必须配套监控；
 *       生产键定向 UNLINK 只删 LOT_DETAIL+1 单键，绝不 KEYS/FLUSH，
 *       清场不越界。开启态对照在 RedisCacheUtilTest，两态合起来钉死
 *       AOP 总开关完整语义。</li>
 * </ul>
 */
@SpringBootTest(properties = "gavel.cache.enabled=false")
class RedisCacheSwitchOffTest extends AbstractEmbeddedRedisTest {

    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    private final RedisCacheUtil cacheUtil;
    private final RedisTemplate<String, Object> redisTemplate;
    private final LotCacheService lotCacheService;
    private final LotRepository lotRepository;

    /** 【文章 27-16】构造器注入：显式 @Autowired，四个依赖一览无余 */
    @Autowired
    RedisCacheSwitchOffTest(RedisCacheUtil cacheUtil,
                            RedisTemplate<String, Object> redisTemplate,
                            LotCacheService lotCacheService,
                            LotRepository lotRepository) {
        this.cacheUtil = cacheUtil;
        this.redisTemplate = redisTemplate;
        this.lotCacheService = lotCacheService;
        this.lotRepository = lotRepository;
    }

    /**
     * 【文章 27-16】get 短路：键存在也返回 null。
     *
     * <p>用 redisTemplate 直接写键（绕过被拦截的 util），证明键真实存在；
     * util.get 仍返回 null——短路发生在方法体执行之前（不调 proceed）。
     */
    @Test
    void getShortCircuitsToNullEvenWhenKeyExists() {
        String key = CLEANUP.keyPrefix() + "switch:get";
        redisTemplate.opsForValue().set(key, "real-value");
        assertThat(redisTemplate.hasKey(key)).isTrue();

        assertThat(cacheUtil.get(key))
                .as("开关关闭：get 必须短路返回 null（未命中语义）")
                .isNull();
        assertThat(cacheUtil.slidingGet(key, Duration.ofMinutes(5)))
                .as("slidingGet 同样短路 null")
                .isNull();
        // 键未被误删（短路只挡读，不产生副作用）
        assertThat(redisTemplate.hasKey(key)).isTrue();
    }

    /**
     * 【文章 27-16】set 空操作：调用后键不被写入。
     * 缓存都不可用了，写缓存没有意义——切面直接 return 不执行方法体。
     */
    @Test
    void setBecomesNoOp() {
        String key = CLEANUP.keyPrefix() + "switch:set";
        cacheUtil.set(key, "should-not-be-written", Duration.ofMinutes(5));
        assertThat(redisTemplate.hasKey(key))
                .as("开关关闭：set 必须空操作，键不落 Redis")
                .isFalse();
    }

    /**
     * 【文章 27-16】delete 返回 false 且键保留。
     * false 是"没删掉"的真实语义——调用方不会误以为失效成功。
     */
    @Test
    void deleteReturnsFalseAndKeepsKey() {
        String key = CLEANUP.keyPrefix() + "switch:delete";
        redisTemplate.opsForValue().set(key, "keep-me");

        assertThat(cacheUtil.delete(key)).isFalse();
        assertThat(redisTemplate.hasKey(key))
                .as("开关关闭：delete 空操作，键原样保留")
                .isTrue();
    }

    /**
     * 【文章 27-16】行为级降级：详情读路径退回"无缓存但可用"。
     *
     * <p>getLotDetail 内部 cacheUtil.get→null（未命中）→查库→
     * cacheUtil.set 空操作→返回 DB 值。断言：数据正确（功能不坏）
     * 且 LOT_DETAIL 键不被写入（缓存层确实被摘掉）。
     * 这正是 Cache-Aside 架构"缓存可选性"的实证——DB 才是事实源。
     */
    @Test
    void detailReadDegradesToDbWithoutCacheWrite() {
        Lot seed = lotRepository.findAll().get(0);
        long id = seed.getId();
        String key = RedisKeyConstants.LOT_DETAIL + id;
        redisTemplate.delete(key);

        Optional<Lot> result = lotCacheService.getLotDetail(id);
        assertThat(result).isPresent();
        assertThat(result.get().getTitle()).isEqualTo(seed.getTitle());
        assertThat(redisTemplate.hasKey(key))
                .as("降级路径不得写缓存键（set 被短路）")
                .isFalse();
    }

    /**
     * 【文章 27-16】类级清场：runId 键走 TestKeyCleanup；
     * LOT_DETAIL+1 生产键定向 UNLINK（降级测试虽不写键，防其他残留）。
     * 坐标经 RedisCoordinates 解析：默认内嵌，external 自动跟随云 + db15。
     */
    @AfterAll
    static void cleanupKeys() throws IOException {
        CLEANUP.cleanup();
        try (RespClient client = new RespClient(RedisCoordinates.host(), RedisCoordinates.port(),
                RedisCoordinates.password(), RedisCoordinates.database())) {
            client.command("UNLINK", RedisKeyConstants.LOT_DETAIL + 1);
        }
    }
}