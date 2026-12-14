package com.example.gavel.controller;

import com.example.gavel.scenario.UvService;
import com.example.gavel.support.AbstractEmbeddedRedisTest;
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
 * 【文章 27-2】【复杂】UvController 镜像测试：HLL 上报/当日/窗口合并三端点的 HTTP 契约。
 *
 * <p>验证什么：
 * <ol>
 *   <li>同一访客重复上报 false（PFADD 桶不变回 0）、新访客 true；
 *       当日 UV 去重计数——2 个访客刷 3 次仍只算 2；</li>
 *   <li>★窗口合并跨天去重：visitor-b 两天都来，合并 UV=3 而非
 *       每日之和 4（PFMERGE 逐桶取最大秩，同一访客多天只算一次）；</li>
 *   <li>day 缺省今天（服务端时钟）、空窗口/无人日是 0（正常分支）。</li>
 * </ol>
 *
 * <p>抗时钟手法：核心断言全部用固定历史日期（每方法独立日期，
 * 防跨方法共享键——方法执行顺序不保证，共享日期会让"首报 true"
 * 变"重报 false"）；只有"缺省当天"分支用 LocalDate.now()
 * 且访客 id 带 runId 唯一化，防跨运行残留。
 *
 * <p>精度口径：HLL 是 0.81% 标准误差的估算——但小基数（个位数）
 * 走稀疏编码且偏差修正后是精确值，本测试 2~3 个访客可断言精确相等；
 * 海量基数场景必须改容差断言（UvService 类头已注明边界）。
 * window 键名注入测试命名空间内（uvPrefix+window: 子前缀），
 * 合并目标键也被 @AfterAll SCAN 扫到。每测试独立日期/窗口子命名空间。
 *
 * <p>【复杂】复杂点：①HLL 概率语义——PFADD 回 0 不严格等价"已见过"
 * （新访客哈希不更新任何桶时也可能回 0），visitor-c 不断言 true，
 * 去重正确性由 merged=3 钉死而非逐次返回值；②窗口合并跨天去重——
 * PFMERGE 逐桶取最大秩，visitor-b 两天都来合并 UV=3 而非每日之和 4，
 * 合并误差不随天数线性放大（桶取 max 数学性质），源键只读不动可
 * 反复合并不同窗口；③抗时钟日期隔离——核心断言全用固定历史日期
 * （每方法独立日期防跨方法共享键，方法顺序不保证，共享日期会让
 * "首报 true"变"重报 false"），只有"缺省当天"分支用 LocalDate.now()
 * 且访客 id 带 runId 唯一化防跨运行残留（断言≥1 而非==1 抗残留）；
 * ④精度口径边界——小基数稀疏编码偏差修正后精确可断言相等，海量
 * 基数必须改容差断言。读者需注意：合并目标键也被 @AfterAll SCAN
 * 扫到（window 键名注入测试命名空间）。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：UvController HLL 上报/当日/窗口合并三端点的
 *       HTTP 契约——同一访客重复上报 false（PFADD 桶不变回 0）、新
 *       访客 true、当日 UV 去重计数（2 个访客刷 3 次仍只算 2）；
 *       ★窗口合并跨天去重（visitor-b 两天都来，合并 UV=3 而非每日
 *       之和 4，PFMERGE 逐桶取最大秩同一访客多天只算一次）；day
 *       缺省今天（服务端时钟）、空窗口/无人日是 0（正常分支）。
 *       对应 Redis HyperLogLog 概率去重计数与 PFMERGE 合并特性。</li>
 *   <li><b>②怎么测</b>：standalone MockMvc + 真实 UvService（键前缀
 *       注入测试命名空间）；核心断言全用固定历史日期（每方法独立
 *       日期防跨方法共享键）；只有"缺省当天"分支用 LocalDate.now()
 *       且访客 id 带 runId 唯一化（断言≥1 而非==1 抗残留）；小基数
 *       2~3 个访客断言精确相等（稀疏编码偏差修正后精确）；PFMERGE
 *       合并目标键 window 注入 uvPrefix+window: 子前缀（也被 @AfterAll
 *       SCAN 扫到）；源键只读断言（合并后再查当日仍原值）；每测试
 *       独立日期/窗口子命名空间；@AfterAll TestKeyCleanup SCAN+UNLINK。
 *       超时预算继承基类 30s。</li>
 *   <li><b>③为什么可以这样测</b>：PFADD 回 0 不严格等价"已见过"（概率
 *       结构语义，新访客哈希不更新任何桶时也可能回 0），故 visitor-c
 *       不断言 true，去重正确性由 merged=3 钉死而非逐次返回值——这是
 *       HLL 概率语义的诚实断言非缺陷；小基数（个位数）走稀疏编码且
 *       偏差修正后是精确值，2~3 个访客可断言精确相等，海量基数场景
 *       必须改容差断言（UvService 类头已注明边界），精度口径诚实面对
 *       HLL 0.81% 标准误差的适用边界；PFMERGE 逐桶取最大秩跨天去重
 *       是数学性质（合并误差不随天数线性放大），源键只读不动可反复
 *       合并不同窗口；固定历史日期抗时钟（每方法独立日期防跨方法
 *       共享键，方法顺序不保证，共享日期会让"首报 true"变"重报
 *       false"），缺省当天分支用 runId 唯一化 + ≥1 性质断言抗残留——
 *       这是合法性质测试非掩盖；standalone MockMvc 毫秒级不起容器，
 *       真实 service 走真实 HLL 链路（mock 掉就验不到 PFADD/PFMERGE
 *       语义）。</li>
 * </ul>
 */
class UvControllerTest extends AbstractEmbeddedRedisTest {

    /** 本类专属清场器 */
    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    /** 被测控制器：真实 HLL 服务 */
    private final UvController controller;

    /** standalone MockMvc：HTTP 层契约验证入口 */
    private MockMvc mockMvc;

    /** 【文章 27-2】构造器注入（测试构造器必须显式 @Autowired） */
    @Autowired
    UvControllerTest(StringRedisTemplate redis) {
        this.controller = new UvController(
                new UvService(redis, CLEANUP.keyPrefix() + "uv:"));
    }

    /** 每测试前重建 standalone MockMvc（无容器开销） */
    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    /**
     * 【文章 27-2】上报判重与当日 UV：固定日期抗时钟。
     * 业务：埋点上报"谁看过拍卖页"——同一人刷 100 次只算 1 个 UV。
     * 语法点：PFADD 返回 1=至少一个桶被更新（新访客大概率 true）、
     * 0=全部桶不变（已见过；概率语义，false 不严格等价"绝对见过"）；
     * PFCOUNT 单键 O(1) 读 16384 桶调和平均。小基数稀疏编码精确。
     */
    @Test
    void visitDeduplicatesAndDailyCountsDistinctVisitors() throws Exception {
        String day = "2027-03-01";

        // 访客 a 首报 true、重报 false（桶不变）
        mockMvc.perform(post("/api/uv/visit").param("visitorId", "visitor-a").param("day", day))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data").value(true));
        mockMvc.perform(post("/api/uv/visit").param("visitorId", "visitor-a").param("day", day))
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data").value(false));
        // 访客 b 首报 true
        mockMvc.perform(post("/api/uv/visit").param("visitorId", "visitor-b").param("day", day))
                .andExpect(jsonPath("$.data").value(true));
        // 当日 UV=2（a 刷两次只算一个；小基数精确）
        mockMvc.perform(get("/api/uv/daily").param("day", day))
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data").value(2));
        // 无人日：键不存在 → PFCOUNT 0（正常分支）
        mockMvc.perform(get("/api/uv/daily").param("day", "2027-03-09"))
                .andExpect(jsonPath("$.data").value(0));
    }

    /**
     * 【文章 27-2】★窗口合并跨天去重：合并 UV ≠ 每日 UV 之和。
     * 业务："春拍周累计独立访客"——visitor-b 两天都来，周 UV 只算 1 次。
     * 数据：03-11={a,b}（UV 2）、03-12={b,c}（UV 2），
     * 合并窗口={a,b,c} → 3（不是 2+2=4）。
     * 语法点：PFMERGE 逐桶取最大秩写目标键（源键只读不动，可反复
     * 合并不同窗口），合并误差不随天数线性放大（桶取 max 的数学性质）。
     */
    @Test
    void mergedWindowDeduplicatesAcrossDays() throws Exception {
        // 第一天：a、b（本方法独立日期 03-11/12，与上一测试的 03-01
        // 不共享键——方法顺序不保证，共享日期会污染"首报 true"断言）
        mockMvc.perform(post("/api/uv/visit").param("visitorId", "visitor-a").param("day", "2027-03-11"))
                .andExpect(jsonPath("$.data").value(true));
        mockMvc.perform(post("/api/uv/visit").param("visitorId", "visitor-b").param("day", "2027-03-11"))
                .andExpect(jsonPath("$.data").value(true));
        // 第二天：b（重叠）、c。b 跨天首报是新键必 true；
        // ★c 不断言 true：PFADD 回 0 不严格等价"已见过"——新访客
        // 哈希不更新任何桶时也可能回 0（概率结构语义，UvService
        // 类头注明），去重正确性由下方 merged=3 钉死而非逐次返回值。
        mockMvc.perform(post("/api/uv/visit").param("visitorId", "visitor-b").param("day", "2027-03-12"))
                .andExpect(jsonPath("$.data").value(true));
        mockMvc.perform(post("/api/uv/visit").param("visitorId", "visitor-c").param("day", "2027-03-12"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));

        // 两天合并：3（跨天去重，b 只算一次）
        mockMvc.perform(get("/api/uv/merged")
                        .param("window", "w9402")
                        .param("days", "2027-03-11,2027-03-12"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data").value(3));
        // 单天窗口：与该日 UV 一致（合并的特例）
        mockMvc.perform(get("/api/uv/merged")
                        .param("window", "w9402-single")
                        .param("days", "2027-03-12"))
                .andExpect(jsonPath("$.data").value(2));
        // 源键只读不动：合并后再查当日仍是原值
        mockMvc.perform(get("/api/uv/daily").param("day", "2027-03-11"))
                .andExpect(jsonPath("$.data").value(2));
        // 空窗口（days 全空白被过滤）：目标键无源 → 0（正常分支）
        mockMvc.perform(get("/api/uv/merged").param("window", "w9402-empty").param("days", " "))
                .andExpect(jsonPath("$.data").value(0));
    }

    /**
     * 【文章 27-2】day 缺省今天：服务端时钟为准。
     * 业务：埋点不传日期时按服务端当天落键（客户端日期可伪造，
     * 口径必须服务端统一）。手法：缺省上报 + 缺省查询闭环，
     * 访客 id 带 runId 唯一化——即使共享实例有历史"今天"残留，
     * 新访客也必然 +1（断言 ≥1 而非 ==1，抗残留）。
     */
    @Test
    void dayDefaultsToServerToday() throws Exception {
        String visitor = "visitor-today-" + CLEANUP.getRunId();
        mockMvc.perform(post("/api/uv/visit").param("visitorId", visitor))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data").value(true));
        mockMvc.perform(get("/api/uv/daily"))
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data").value(org.hamcrest.Matchers.greaterThanOrEqualTo(1)));
    }

    /** 【文章 27-16】类级清场：SCAN MATCH 本类 runId 前缀 → UNLINK，只删自己 */
    @AfterAll
    static void cleanupKeys() {
        CLEANUP.cleanup();
    }
}