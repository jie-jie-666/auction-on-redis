package com.example.gavel.controller;

import com.example.gavel.repository.UserRepository;
import com.example.gavel.scenario.RankService;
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
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 【文章 27-6】RankController 镜像测试：★排行 API 冻结契约冒烟。
 *
 * <p>验证什么（leader 冻结契约逐字段钉死）：
 * <ol>
 *   <li>GET /api/lots/{lotId}/rank → HTTP 200 + Result.code=200，
 *       data 数组元素四字段 {userId(Long), username(String),
 *       amount(BigDecimal), rank(int 1 起)}——冒烟断言含种子
 *       用户名 "bidder_a"（UserRepository.findById 真实回查 H2）；</li>
 *   <li>用户不存在 → username="unknown"（契约：缺名不炸榜单）；</li>
 *   <li>/rank/me 的 onBoard/rank/amount 三态、/rank/count、
 *       /rank/history 原样透传、空榜正常分支。</li>
 * </ol>
 *
 * <p>装配手法：standalone MockMvc（不起 Web 容器，毫秒级）+
 * 真实 RankService（测试前缀键）+ 真实 UserRepository（容器 Bean，
 * H2 种子 bidder_a/b/c）——契约冒烟必须走真实回查链路，
 * mock 掉仓储就验不到 username 补全契约。
 *
 * <p>读写分工：BID_RANK/BID_HISTORY 写入归 M2，本测试用模板
 * ZADD/RPUSH 模拟 M2 已写入数据，控制器只读（与生产边界一致）。
 * 金额断言走 JSON 数值（BigDecimal 序列化无浮点尾数）。
 * 每测试独立 lotId 子命名空间；@AfterAll SCAN+UNLINK。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：RankController 排行 API 冻结契约冒烟（leader
 *       冻结契约逐字段钉死）——GET /api/lots/{lotId}/rank data 数组
 *       元素四字段 {userId(Long), username(String), amount(BigDecimal),
 *       rank(int 1 起)}，冒烟断言含种子用户名 "bidder_a"
 *       （UserRepository.findById 真实回查 H2）；用户不存在→
 *       username="unknown"（契约：缺名不炸榜单）；/rank/me 的
 *       onBoard/rank/amount 三态、/rank/count、/rank/history 原样透传、
 *       空榜正常分支。对应排行读端冻结契约与 Redis ZSet 排行 +
 *       List 流水特性。</li>
 *   <li><b>②怎么测</b>：standalone MockMvc（不起 Web 容器，毫秒级）+
 *       真实 RankService（测试前缀键）+ 真实 UserRepository（容器
 *       Bean，H2 种子 bidder_a/b/c）——契约冒烟必须走真实回查链路，
 *       mock 掉仓储就验不到 username 补全契约；读写分工（BID_RANK/
 *       BID_HISTORY 写入归 M2，本测试用模板 ZADD/RPUSH 模拟 M2 已
 *       写入数据，控制器只读与生产边界一致）；每测试独立 lotId 子
 *       命名空间；@AfterAll TestKeyCleanup SCAN+UNLINK。金额断言走
 *       JSON 数值（BigDecimal 序列化无浮点尾数）。超时预算继承基类 30s。</li>
 *   <li><b>③为什么可以这样测</b>：契约冒烟必须走真实回查链路（mock
 *       掉仓储就验不到 username 补全契约——bidder_a 是 H2 种子真值，
 *       findById 真实回查），这是"读端契约测试不 mock 数据源"的合法性
 *       边界；读写分工与生产边界一致（BID_RANK/BID_HISTORY 写入归
 *       M2，本测试模拟已写入数据控制器只读），不越界验证写逻辑；
 *       rankOf 0 起→控制器 +1 转人类名次是确定性语义；用户不存在
 *       username="unknown" 是契约分支（缺名不炸榜单，前端显示 unknown
 *       占位）；history 是 M2 写入的 JSON 文本原样透传（读端不反序列
 *       化）；空榜/非法 limit 夹到默认是正常分支不报错（防御不炸）；
 *       standalone MockMvc 毫秒级不起容器，真实 service + 真实仓储走
 *       真实读链路。</li>
 * </ul>
 */
class RankControllerTest extends AbstractEmbeddedRedisTest {

    /** 本类专属清场器 */
    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    /** 字符串模板：模拟 M2 写入排行与流水 */
    private final StringRedisTemplate redis;

    /** 排行键前缀（测试命名空间） */
    private final String rankPrefix;

    /** 流水键前缀（测试命名空间） */
    private final String historyPrefix;

    /** 被测控制器：真实读端 + 真实仓储（契约冒烟不 mock 回查） */
    private final RankController controller;

    /** standalone MockMvc：HTTP 层契约验证入口 */
    private MockMvc mockMvc;

    /** 【文章 27-6】构造器注入（测试构造器必须显式 @Autowired） */
    @Autowired
    RankControllerTest(StringRedisTemplate redis, UserRepository userRepository) {
        this.redis = redis;
        this.rankPrefix = CLEANUP.keyPrefix() + "bid:rank:";
        this.historyPrefix = CLEANUP.keyPrefix() + "bid:history:";
        this.controller = new RankController(
                new RankService(redis, rankPrefix, historyPrefix), userRepository);
    }

    /** 每测试前重建 standalone MockMvc（无容器开销） */
    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    /**
     * 【文章 27-6】★契约冒烟：四字段齐全 + username 真实回查含 bidder_a。
     * 业务：竞价页榜单渲染——前端按 {userId,username,amount,rank}
     * 直接画表，任何字段缺失/改名都是契约破坏。
     * 手法：ZADD 三个种子用户（id 1/2/3 = bidder_a/b/c，H2 种子
     * 自增主键），分数降序 a>b>c；断言 code=200、数组长度 3、
     * 首元素 username="bidder_a"、rank=1、amount=12500.5 精确。
     */
    @Test
    void rankContractSmokeContainsBidderAWithFourFields() throws Exception {
        long lotId = 9101L;
        redis.opsForZSet().add(rankPrefix + lotId, "1", 12500.50);
        redis.opsForZSet().add(rankPrefix + lotId, "2", 9000.00);
        redis.opsForZSet().add(rankPrefix + lotId, "3", 8000.00);

        mockMvc.perform(get("/api/lots/{lotId}/rank", lotId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.message").value("ok"))
                .andExpect(jsonPath("$.data.length()").value(3))
                // 首元素四字段逐一钉死（冻结契约）
                .andExpect(jsonPath("$.data[0].userId").value(1))
                .andExpect(jsonPath("$.data[0].username").value("bidder_a"))
                .andExpect(jsonPath("$.data[0].amount").value(12500.50))
                .andExpect(jsonPath("$.data[0].rank").value(1))
                .andExpect(jsonPath("$.data[1].username").value("bidder_b"))
                .andExpect(jsonPath("$.data[1].rank").value(2))
                .andExpect(jsonPath("$.data[2].username").value("bidder_c"))
                .andExpect(jsonPath("$.data[2].rank").value(3));
    }

    /**
     * 【文章 27-6】契约分支：用户不存在 username="unknown"。
     * 业务：榜单成员可能是注销/被清理用户——缺名不炸榜单，
     * 前端显示 unknown 占位。手法：member 999999 不在 gavel_user，
     * findById Optional.empty → orElse("unknown")；同榜真实用户
     * 仍正常补名（混合分支一次验证）。
     */
    @Test
    void missingUserFallsBackToUnknownUsername() throws Exception {
        long lotId = 9102L;
        redis.opsForZSet().add(rankPrefix + lotId, "999999", 15000.00);
        redis.opsForZSet().add(rankPrefix + lotId, "1", 9000.00);

        mockMvc.perform(get("/api/lots/{lotId}/rank", lotId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data[0].userId").value(999999))
                .andExpect(jsonPath("$.data[0].username").value("unknown"))
                .andExpect(jsonPath("$.data[1].username").value("bidder_a"));
    }

    /**
     * 【文章 27-6】我的排名/上榜人数/流水透传三端点。
     * 业务：竞价页"你当前第 N 名"徽标 + "已有 N 人出价" +
     * 出价记录弹层。语法点：rankOf 0 起 → 控制器 +1 转人类名次；
     * 未出价者 onBoard=false、rank/amount 为 null（正常分支）；
     * history 是 M2 写入的 JSON 文本原样透传（读端不反序列化）。
     */
    @Test
    void myRankCountAndHistoryEndpoints() throws Exception {
        long lotId = 9103L;
        redis.opsForZSet().add(rankPrefix + lotId, "1", 15000.00);
        redis.opsForZSet().add(rankPrefix + lotId, "2", 14000.00);
        redis.opsForList().rightPushAll(historyPrefix + lotId,
                "{\"userId\":2,\"amount\":14000}", "{\"userId\":1,\"amount\":15000}");

        // 我在榜：rank=1（0 起 +1）、amount 精确
        mockMvc.perform(get("/api/lots/{lotId}/rank/me", lotId).param("userId", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.onBoard").value(true))
                .andExpect(jsonPath("$.data.rank").value(1))
                .andExpect(jsonPath("$.data.amount").value(15000.00));
        // 未出价者：onBoard=false，rank/amount 空（正常分支不报错）
        mockMvc.perform(get("/api/lots/{lotId}/rank/me", lotId).param("userId", "999"))
                .andExpect(jsonPath("$.data.onBoard").value(false))
                .andExpect(jsonPath("$.data.rank").doesNotExist())
                .andExpect(jsonPath("$.data.amount").doesNotExist());
        // 上榜人数
        mockMvc.perform(get("/api/lots/{lotId}/rank/count", lotId))
                .andExpect(jsonPath("$.data").value(2));
        // 流水原样透传（保序）
        mockMvc.perform(get("/api/lots/{lotId}/rank/history", lotId))
                .andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.data[0]").value("{\"userId\":2,\"amount\":14000}"));
    }

    /**
     * 【文章 27-6】空榜与非法 limit 的正常分支。
     * 业务：预展期无人出价——榜单空数组、人数 0、流水空，
     * 页面空态而非报错；limit≤0 控制器夹到默认 10（防御不炸）。
     */
    @Test
    void emptyBoardAndInvalidLimitAreNormalBranches() throws Exception {
        long lotId = 9104L;
        mockMvc.perform(get("/api/lots/{lotId}/rank", lotId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.length()").value(0));
        mockMvc.perform(get("/api/lots/{lotId}/rank", lotId).param("limit", "-3"))
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.length()").value(0));
        mockMvc.perform(get("/api/lots/{lotId}/rank/count", lotId))
                .andExpect(jsonPath("$.data").value(0));
        mockMvc.perform(get("/api/lots/{lotId}/rank/history", lotId))
                .andExpect(jsonPath("$.data.length()").value(0));
    }

    /** 【文章 27-16】类级清场：SCAN MATCH 本类 runId 前缀 → UNLINK，只删自己 */
    @AfterAll
    static void cleanupKeys() {
        CLEANUP.cleanup();
    }
}