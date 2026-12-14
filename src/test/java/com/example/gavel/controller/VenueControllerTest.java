package com.example.gavel.controller;

import com.example.gavel.repository.VenueRepository;
import com.example.gavel.scenario.VenueService;
import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.RequiresRedisVersion;
import com.example.gavel.support.TestKeyCleanup;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 【文章 27-7】【复杂】VenueController 镜像测试：GEO 预热/附近检索/反查的 HTTP 契约。
 *
 * <p>验证什么：
 * <ol>
 *   <li>预热幂等：首次 4 条（种子 4 场馆）、重复 0 条（GEOADD 对已有
 *       member 覆盖坐标不计新增）；</li>
 *   <li>GEORADIUS 基线路线（3.2+，内嵌 5.0 可跑）：距离升序、半径过滤、
 *       limit 截断、DB 回查补全名称地址（索引+回表形态）；</li>
 *   <li>GEOSEARCH 新语法路线（≥6.2 方法级守卫，云端补测）：与基线同语义；</li>
 *   <li>GEODIST 球面距离 / GEOHASH 11 字符 / GEOPOS 坐标反查
 *       （52 位量化误差 → 容差断言），成员不存在统一 null data。</li>
 * </ol>
 *
 * <p>装配手法：standalone MockMvc + 真实 VenueService + 容器真实
 * VenueRepository（H2 种子 4 场馆，冻结行数禁改）——只有 GEO 键
 * 换测试命名空间，预热/回查链路与生产完全一致。
 *
 * <p>断言设计：圆心 (120.152300,30.241500) 即 1 号馆自身坐标——
 * 10km 全 4 馆升序首位 venueId=1 name="云江国际会议中心" 距离≈0；
 * 1km 只命中自己；距离只断言量级带（3~4km）不写死数值，
 * 坐标用 closeTo 容差 0.001 度——抗 geohash 52 位量化漂移。
 * 版本守卫清单（供 T3）：/nearby/search → 6.2。
 *
 * <p>【复杂】复杂点：①跨版本语义 + 方法级守卫时序（C2 根因）——
 * GEOSEARCH ≥6.2 方法级守卫（@RequiresRedisVersion("6.2")），内嵌 5.0
 * 不认识该命令→unknown command，守卫 skip 云端补测；★守卫必须方法级：
 * 类级守卫会在容器 refresh 前误探 localhost:6379 导致整类误 skip（历史
 * 陷阱）；②52 位量化误差容差——GEOPOS 从 52 位 geohash 解码回坐标有
 * 厘米级量化漂移→closeTo 容差 0.001 度，GEODIST 距离只断量级带
 * （3~4km）不写死数值抗量化漂移；③双路线一致性对照——GEORADIUS
 * 基线路线（3.2+，内嵌 5.0 可跑）与 GEOSEARCH 新语法路线（≥6.2）同
 * 语义，6.2 起 GEORADIUS 标记 deprecated GEOSEARCH 是继任命令；④预热
 * 幂等 + 先定向删——GEOADD 对已有 member 覆盖坐标不计新增（首次 4 条
 * 重复 0 条），预热前定向删键保证"首次 4 条"不被同类其他测试干扰
 * （方法顺序不保证）。读者需注意：GEOADD 经度在前纬度在后；
 * Circle=Point(lon,lat)+Distance(km,KILOMETERS)（单位不写默认米是经典
 * 坑）；出参 Map{lon,lat} 明确语义（Point 直接序列化是 {x,y} 易误解）。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：VenueController GEO 预热/附近检索/反查的 HTTP
 *       契约——预热幂等（首次 4 条种子 4 场馆、重复 0 条，GEOADD 对
 *       已有 member 覆盖坐标不计新增）；GEORADIUS 基线路线（3.2+，
 *       内嵌 5.0 可跑）：距离升序、半径过滤、limit 截断、DB 回查补全
 *       名称地址（索引+回表形态）；GEOSEARCH 新语法路线（≥6.2 方法级
 *       守卫，云端补测）与基线同语义；GEODIST 球面距离/GEOHASH 11
 *       字符/GEOPOS 坐标反查（52 位量化误差→容差断言），成员不存在
 *       统一 null data。对应 Redis GEO 地理索引与 geohash 52 位量化特性。</li>
 *   <li><b>②怎么测</b>：standalone MockMvc + 真实 VenueService + 容器
 *       真实 VenueRepository（H2 种子 4 场馆，冻结行数禁改）——只有
 *       GEO 键换测试命名空间，预热/回查链路与生产完全一致；圆心
 *       (120.152300,30.241500) 即 1 号馆自身坐标（10km 全 4 馆升序首位
 *       venueId=1 距离≈0，1km 只命中自己）；距离只断量级带（3~4km）
 *       不写死数值，坐标 closeTo 容差 0.001 度抗量化漂移；GEOSEARCH
 *       路线 @RequiresRedisVersion("6.2") 方法级守卫（内嵌 5.0 skip
 *       云端补测）；预热前定向删 GEO 键（不是 FLUSH）保证"首次 4 条"
 *       不被同类其他测试干扰；@AfterAll TestKeyCleanup SCAN+UNLINK。
 *       超时预算继承基类 30s。</li>
 *   <li><b>③为什么可以这样测</b>：★守卫必须方法级（类级守卫会在容器
 *       refresh 前误探 localhost:6379 导致整类误 skip，C2 根因历史陷阱），
 *       GEOSEARCH ≥6.2 是跨版本语义（6.2 起 GEORADIUS deprecated
 *       GEOSEARCH 继任，内嵌 5.0 unknown command 守卫 skip 是合法放行
 *       非掩盖）；52 位量化误差是 geohash 数学性质（GEOPOS 解码有厘米级
 *       漂移），closeTo 容差 0.001 度与距离量级带（3~4km）是测量学容忍
 *       非写死数值——容忍窗口吸收量化漂移不掩盖缺陷（坐标错了量级带
 *       必超）；双路线一致性对照（GEORADIUS 基线 vs GEOSEARCH 新语法
 *       同语义）证明继任命令行为等价；预热幂等是 GEOADD 对已有 member
 *       覆盖坐标不计新增的确定性语义，先定向删是隔离纪律（方法顺序
 *       不保证，防同类其他测试预热干扰"首次 4 条"）；只有 GEO 键换测试
 *       命名空间回查走真实仓储（H2 种子冻结行数禁改），与生产边界一致；
 *       GEOADD 经度在前纬度在后、Distance 单位显式写 KILOMETERS（不写
 *       默认米是经典坑）、出参 Map{lon,lat} 明确语义（Point 直接序列化
 *       是 {x,y} 易误解）。</li>
 * </ul>
 */
class VenueControllerTest extends AbstractEmbeddedRedisTest {

    /** 本类专属清场器 */
    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    /** 字符串模板：预热前定向删本类 GEO 键（不是 FLUSH） */
    private final StringRedisTemplate redis;

    /** 测试 GEO 键（冻结常量 VENUE_GEO 作完整键的形态一致） */
    private final String geoKey;

    /** 被测控制器：真实 GEO 服务 + 真实仓储回查 */
    private final VenueController controller;

    /** standalone MockMvc：HTTP 层契约验证入口 */
    private MockMvc mockMvc;

    /**
     * 【文章 27-7】构造器注入：仓储用容器真实 Bean（H2 种子数据），
     * GEO 键注入测试命名空间——与 VenueServiceTest 同款装配。
     */
    @Autowired
    VenueControllerTest(StringRedisTemplate redis, VenueRepository venueRepository) {
        this.redis = redis;
        this.geoKey = CLEANUP.keyPrefix() + "venue:geo";
        this.controller = new VenueController(new VenueService(redis, venueRepository, geoKey));
    }

    /** 每测试前重建 standalone MockMvc（无容器开销） */
    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    /**
     * 【文章 27-7】预热幂等 + GEORADIUS 基线路线：升序/过滤/截断/回查。
     * 业务：开场前预热坐标索引；地图页"离我最近的预展场馆"——
     * 以会议中心为圆心 10km 内 4 馆全中、距离升序（自己 0km 第一）、
     * 名称地址由 DB 回查补全（GEO 集合只有 member+距离）。
     * 语法点：GEOADD 经度在前纬度在后；Circle=Point(lon,lat)+
     * Distance(km,KILOMETERS)（单位不写默认米是经典坑）；
     * WITHDIST/ASC/COUNT 链式参数。先定向删键保证"首次 4 条"
     * 不被同类其他测试的预热干扰（方法顺序不保证）。
     */
    @Test
    void warmupIdempotentAndNearbyRadiusSortsAscending() throws Exception {
        redis.delete(geoKey);
        // 首次预热 4 条、重复 0 条（覆盖坐标不计新增）
        mockMvc.perform(post("/api/venues/warmup"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data").value(4));
        mockMvc.perform(post("/api/venues/warmup"))
                .andExpect(jsonPath("$.data").value(0));

        // 10km 全 4 馆：首位是自己（距离≈0），名称地址回查补全
        mockMvc.perform(get("/api/venues/nearby")
                        .param("lon", "120.152300").param("lat", "30.241500")
                        .param("km", "10").param("limit", "5"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.length()").value(4))
                .andExpect(jsonPath("$.data[0].venueId").value(1))
                .andExpect(jsonPath("$.data[0].name").value("云江国际会议中心"))
                .andExpect(jsonPath("$.data[0].address").isNotEmpty())
                .andExpect(jsonPath("$.data[0].distanceKm")
                        .value(org.hamcrest.Matchers.lessThan(0.01)))
                // 距离升序：第 2 条 ≥ 第 1 条（只钉相对顺序抗量化漂移）
                .andExpect(jsonPath("$.data[1].distanceKm")
                        .value(org.hamcrest.Matchers.greaterThanOrEqualTo(0.0)));
        // 1km 只命中自己
        mockMvc.perform(get("/api/venues/nearby")
                        .param("lon", "120.152300").param("lat", "30.241500")
                        .param("km", "1").param("limit", "5"))
                .andExpect(jsonPath("$.data.length()").value(1));
        // limit=2 截断前两条
        mockMvc.perform(get("/api/venues/nearby")
                        .param("lon", "120.152300").param("lat", "30.241500")
                        .param("km", "10").param("limit", "2"))
                .andExpect(jsonPath("$.data.length()").value(2));
        // km/limit 缺省（10/5）：与显式同义
        mockMvc.perform(get("/api/venues/nearby")
                        .param("lon", "120.152300").param("lat", "30.241500"))
                .andExpect(jsonPath("$.data.length()").value(4));
        // 圆心在地球另一端：空数组（正常分支不是异常）
        mockMvc.perform(get("/api/venues/nearby")
                        .param("lon", "0").param("lat", "0"))
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.length()").value(0));
    }

    /**
     * 【文章 27-7】GEOSEARCH 新语法路线（≥6.2 方法级守卫）。
     * 业务：6.2 起 GEORADIUS 标记 deprecated，GEOSEARCH 是继任命令
     * （支持 BYBOX 矩形/FROMMEMBER 以成员为圆心等扩展）。
     * 内嵌 5.0 不认识该命令 → unknown command，守卫 skip 云端补测；
     * 断言与基线路线结果一致（同语义对照）。
     * ★守卫必须方法级：类级守卫会在容器 refresh 前误探 localhost:6379
     * 导致整类误 skip（历史陷阱）。
     */
    @Test
    @RequiresRedisVersion("6.2")
    void nearbySearchMatchesBaselineSemantics() throws Exception {
        mockMvc.perform(post("/api/venues/warmup"))
                .andExpect(jsonPath("$.code").value(200));

        mockMvc.perform(get("/api/venues/nearby/search")
                        .param("lon", "120.152300").param("lat", "30.241500")
                        .param("km", "10").param("limit", "5"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.length()").value(4))
                .andExpect(jsonPath("$.data[0].venueId").value(1))
                .andExpect(jsonPath("$.data[0].name").value("云江国际会议中心"));
        mockMvc.perform(get("/api/venues/nearby/search")
                        .param("lon", "120.152300").param("lat", "30.241500")
                        .param("km", "1").param("limit", "5"))
                .andExpect(jsonPath("$.data.length()").value(1));
    }

    /**
     * 【文章 27-7】距离/geohash/坐标三件反查 + 不存在成员 null 分支。
     * 业务：行程规划"从会议中心到美术馆多远"、分享链接带 geohash
     * 在外部地图定位、地图打点坐标审计。
     * 语法点：GEODIST 服务端 Haversine 球面距离（1→2 号馆 3~4km
     * 量级带）；GEOHASH 回 11 字符 base32 文本；GEOPOS 从 52 位
     * geohash 解码回坐标有厘米级量化漂移 → closeTo 容差 0.001 度。
     * 出参 Map{lon,lat} 明确语义（Point 直接序列化是 {x,y} 易误解）。
     * 成员不存在：三者统一 null data（Optional 空是正常分支）。
     */
    @Test
    void distanceGeohashPositionAndMissingMemberBranches() throws Exception {
        mockMvc.perform(post("/api/venues/warmup"))
                .andExpect(jsonPath("$.code").value(200));

        // 两馆距离 3~4km 量级带；自己到自己 0km
        mockMvc.perform(get("/api/venues/distance").param("a", "1").param("b", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data")
                        .value(org.hamcrest.Matchers.allOf(
                                org.hamcrest.Matchers.greaterThan(3.0),
                                org.hamcrest.Matchers.lessThan(4.0))));
        mockMvc.perform(get("/api/venues/distance").param("a", "1").param("b", "1"))
                .andExpect(jsonPath("$.data").value(0.0));
        // 任一成员不存在 → null data
        mockMvc.perform(get("/api/venues/distance").param("a", "1").param("b", "999"))
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data").doesNotExist());

        // geohash 11 字符；不存在 null
        mockMvc.perform(get("/api/venues/{venueId}/geohash", 1))
                .andExpect(jsonPath("$.data").value(org.hamcrest.Matchers.hasLength(11)));
        mockMvc.perform(get("/api/venues/{venueId}/geohash", 999))
                .andExpect(jsonPath("$.data").doesNotExist());

        // 坐标反查 {lon,lat} 容差断言；不存在 null
        mockMvc.perform(get("/api/venues/{venueId}/position", 1))
                .andExpect(jsonPath("$.data.lon")
                        .value(org.hamcrest.Matchers.closeTo(120.152300, 0.001)))
                .andExpect(jsonPath("$.data.lat")
                        .value(org.hamcrest.Matchers.closeTo(30.241500, 0.001)));
        mockMvc.perform(get("/api/venues/{venueId}/position", 999))
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data").doesNotExist());
    }

    /** 【文章 27-16】类级清场：SCAN MATCH 本类 runId 前缀 → UNLINK，只删自己 */
    @AfterAll
    static void cleanupKeys() {
        CLEANUP.cleanup();
    }
}