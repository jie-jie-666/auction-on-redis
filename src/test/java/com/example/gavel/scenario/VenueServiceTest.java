package com.example.gavel.scenario;

import com.example.gavel.repository.VenueRepository;
import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.RequiresRedisVersion;
import com.example.gavel.support.TestKeyCleanup;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【文章 27-7】【复杂】VenueService 镜像测试：GEO 预热 / 双路线附近检索 / 距离 / 反查。
 *
 * <p>验证什么：
 * <ol>
 *   <li>预热把 DB 4 个虚构场馆灌进 GEO（GEOADD 经度在前纬度在后），
 *       重复预热是覆盖坐标不计新增（幂等）；</li>
 *   <li>GEORADIUS 基线路线（3.2+，内嵌 5.0 可跑）：距离升序、半径过滤、
 *       COUNT 截断、DB 回查补全名称地址；</li>
 *   <li>GEOSEARCH 新语法路线（≥6.2 守卫，云端补测）：与基线同语义；</li>
 *   <li>GEODIST 球面距离、GEOHASH 11 字符文本、GEOPOS 坐标反查
 *       （52 位量化误差 → 容差断言而非等值）。</li>
 * </ol>
 *
 * <p>数据来源：种子 4 场馆（冻结行数，禁改），坐标集中在云江市
 * 120.1x/30.2x 一带，彼此 3~6km——半径 10km 全覆盖、1km 只命中中心馆，
 * 断言据此设计（不写死距离数值，只断言量级带与相对顺序，抗量化漂移）。
 *
 * <p>版本守卫清单（供 T3）：nearbyViaSearch → 6.2。
 *
 * <p>【复杂】复杂点：①52 位量化误差容差断言（测量学）——
 * GEOPOS 从 52 位 geohash 解码回坐标，与写入值有厘米级量化
 * 漂移，isCloseTo within 0.001 度而非等值；GEODIST 不写死距离
 * 数值只断言量级带 [3,4]km 与相对顺序（抗量化漂移）；②双
 * 路线一致性对照——GEOSEARCH（≥6.2 守卫）与 GEORADIUS 基线
 * （3.2+ 内嵌可跑）同语义，venueId 序列 containsExactlyElementsOf
 * 对照——新语法路线正确性以基线为参照证明；③warmUp 先定向
 * 删——同类其他测试也会预热，方法顺序不保证，不先清场则
 * 「首次 4 条」可能已被别的测试预热成 0；redis.delete(geoKey)
 * 只删自己的键非 FLUSH；④种子数据冻结契约——4 场馆冻结行数
 * 禁改，坐标集中在云江市 120.1x/30.2x 一带彼此 3~6km，半径
 * 10km 全覆盖/1km 只命中中心馆，断言据此设计；Circle 单位
 * 不写默认米是经典坑。读者需注意：GEOADD 经度在前纬度在后；
 * GEO 底层就是 ZSet，ZCARD 可数成员；GEOHASH 11 字符 base32 文本。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：GEO 全契约——预热 DB 4 场馆进 GEO
 *       （GEOADD 经度在前纬度在后），重复预热覆盖坐标幂等；
 *       GEORADIUS 基线距离升序/半径过滤/COUNT 截断/DB 回查
 *       补全名称地址；GEOSEARCH 新语法与基线同语义；GEODIST
 *       球面距离/GEOHASH 11 字符/GEOPOS 坐标反查（量化容差）。</li>
 *   <li><b>②怎么测</b>：真实 Redis+H2 真实 VenueRepository（种子
 *       4 场馆冻结行数）+GEO 键测试命名空间（预热/回查逻辑与
 *       生产一致）；方法级 @RequiresRedisVersion("6.2") 守卫
 *       GEOSEARCH；双路线 venueId 序列对照；距离量级带+升序
 *       相对顺序+isCloseTo(0.001 度) 容差；warmUp 先删自己的键；
 *       @AfterAll SCAN+UNLINK。</li>
 *   <li><b>③为什么可以这样测</b>：量化漂移是 GEO 编码机制事实
 *       （52 位 geohash）——容差断言是测量学合法非掩盖（0.001
 *       度≈百米级远大于厘米漂移，语义错误仍会红）；种子坐标
 *       彼此 3~6km 让半径过滤断言确定（10km 全/1km 只自己）；
 *       双路线对照以基线为参照证明新命令语义等价；先定向删
 *       消除方法顺序竞态（只删自己的键符合清场纪律）。</li>
 * </ul>
 */
class VenueServiceTest extends AbstractEmbeddedRedisTest {

    /** 本类专属清场器 */
    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    /** 字符串模板：直接验证 GEO 键存在与成员数 */
    private final StringRedisTemplate redis;

    /** 被测服务：GEO 键用测试命名空间（冻结常量 VENUE_GEO 作完整键的形态一致） */
    private final VenueService venues;

    /** 测试 GEO 键 */
    private final String geoKey;

    /**
     * 【文章 27-7】构造器注入：仓储用容器真实 Bean（H2 种子数据），
     * 只有 GEO 键换成测试命名空间——预热/回查逻辑与生产完全一致。
     */
    @Autowired
    VenueServiceTest(StringRedisTemplate redis, VenueRepository venueRepository) {
        this.redis = redis;
        this.geoKey = CLEANUP.keyPrefix() + "venue:geo";
        this.venues = new VenueService(redis, venueRepository, geoKey);
    }

    /**
     * 【文章 27-7】预热幂等：首次 4 条、重复 0 条。
     * 业务：开场前/场馆资料变更后预热，重复执行不能产生重复成员。
     * 语法点：GEOADD 对已有 member 是覆盖坐标（ZADD 语义），返回"新增成员数"
     * ——第二次全部已存在故回 0。GEO 底层就是 ZSet，ZCARD 可数成员。
     */
    @Test
    void warmUpIsIdempotent() {
        // 先定向删本测试自己的 GEO 键（不是 FLUSH）：同类其他测试也会预热，
        // 方法执行顺序不保证，不先清场则"首次 4 条"可能已被别的测试预热成 0
        redis.delete(geoKey);
        assertThat(venues.warmUp()).isEqualTo(4L);
        assertThat(venues.warmUp()).isZero();
        assertThat(redis.opsForZSet().zCard(geoKey)).isEqualTo(4L);
    }

    /**
     * 【文章 27-7】GEORADIUS 基线路线：升序 + 半径过滤 + 截断 + 回查补全。
     * 业务："离我最近的预展场馆"——以会议中心为圆心，10km 内 4 馆全中，
     * 距离升序（自己 0km 排第一）；1km 只命中自己；limit=2 截断前两条。
     * 语法点：Circle = Point(lon,lat) + Distance(km, KILOMETERS)——
     * 单位不写默认米是经典坑；GeoRadiusCommandArgs 链式 WITHDIST/ASC/COUNT。
     */
    @Test
    void nearbyViaRadiusSortsAscendingAndFilters() {
        venues.warmUp();
        double lon = 120.152300;
        double lat = 30.241500;

        List<NearbyVenue> all = venues.nearbyViaRadius(lon, lat, 10, 5);

        assertThat(all).hasSize(4);
        assertThat(all.get(0).getVenueId()).isEqualTo(1L);
        assertThat(all.get(0).getName()).isEqualTo("云江国际会议中心");
        assertThat(all.get(0).getAddress()).isNotBlank();
        assertThat(all.get(0).getDistanceKm()).isLessThan(new BigDecimal("0.01"));
        // 距离升序：后一条不小于前一条
        for (int i = 1; i < all.size(); i++) {
            assertThat(all.get(i).getDistanceKm())
                    .isGreaterThanOrEqualTo(all.get(i - 1).getDistanceKm());
        }
        assertThat(venues.nearbyViaRadius(lon, lat, 1, 5)).hasSize(1);
        assertThat(venues.nearbyViaRadius(lon, lat, 10, 2)).hasSize(2);
        // 圆心在地球另一端：空结果（正常分支，不是异常）
        assertThat(venues.nearbyViaRadius(0, 0, 10, 5)).isEmpty();
    }

    /**
     * 【文章 27-7】GEOSEARCH 新语法路线（≥6.2）。
     * 业务：与 GEORADIUS 同语义的继任命令（6.2 起 GEORADIUS 标记 deprecated），
     * 支持 BYBOX 矩形/FROMMEMBER 以成员为圆心等扩展。
     * 语法点：原生 execute 逐词 GEOSEARCH key FROMLONLAT lon lat BYRADIUS r km
     * ASC WITHDIST COUNT n；RESP2 回复 [[member,dist],...]，bulk 以 byte[] 回传。
     * 内嵌 5.0 不认识该命令 → 守卫 skip，云端补测（与基线路线结果一致性对照）。
     */
    @Test
    @RequiresRedisVersion("6.2")
    void nearbyViaSearchMatchesBaselineSemantics() {
        venues.warmUp();
        double lon = 120.152300;
        double lat = 30.241500;

        List<NearbyVenue> viaSearch = venues.nearbyViaSearch(lon, lat, 10, 5);
        List<NearbyVenue> viaRadius = venues.nearbyViaRadius(lon, lat, 10, 5);

        assertThat(viaSearch).hasSize(4);
        assertThat(viaSearch).extracting(NearbyVenue::getVenueId)
                .containsExactlyElementsOf(viaRadius.stream().map(NearbyVenue::getVenueId).toList());
        assertThat(viaSearch.get(0).getName()).isEqualTo("云江国际会议中心");
        assertThat(venues.nearbyViaSearch(lon, lat, 1, 5)).hasSize(1);
    }

    /**
     * 【文章 27-7】GEODIST / GEOHASH / GEOPOS 三件反查。
     * 业务：行程规划"从会议中心到美术馆多远"、分享链接带 geohash 定位、
     * 地图打点坐标审计。
     * 语法点：GEODIST 服务端 Haversine 球面距离（公里计量显式给）；
     * GEOHASH 回 11 字符 base32 文本；GEOPOS 从 52 位 geohash 解码回坐标，
     * 与写入值有厘米级量化漂移 → 断言用容差（isCloseTo within 0.001 度）。
     * 成员不存在时三者都回 nil → Optional.empty 是正常分支。
     */
    @Test
    void distanceGeohashAndPositionRoundTrip() {
        venues.warmUp();

        assertThat(venues.distanceKm(1L, 2L)).isPresent();
        double km = venues.distanceKm(1L, 2L).orElseThrow();
        assertThat(km).isBetween(3.0, 4.0);
        assertThat(venues.distanceKm(1L, 1L)).contains(0.0);
        assertThat(venues.distanceKm(1L, 999L)).isEmpty();

        assertThat(venues.geohashOf(1L)).isPresent();
        assertThat(venues.geohashOf(1L).orElseThrow()).hasSize(11);
        assertThat(venues.geohashOf(999L)).isEmpty();

        Point point = venues.positionOf(1L).orElseThrow();
        assertThat(point.getX()).isCloseTo(120.152300, org.assertj.core.data.Offset.offset(0.001));
        assertThat(point.getY()).isCloseTo(30.241500, org.assertj.core.data.Offset.offset(0.001));
        assertThat(venues.positionOf(999L)).isEmpty();
    }

    /** 【文章 27-16】类级清场：只删本类 runId 前缀键 */
    @AfterAll
    static void cleanupKeys() {
        CLEANUP.cleanup();
    }
}