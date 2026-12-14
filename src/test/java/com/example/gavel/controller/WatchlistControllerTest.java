package com.example.gavel.controller;

import com.example.gavel.scenario.WatchlistService;
import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.TestKeyCleanup;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 【文章 27-4】【复杂】WatchlistController 镜像测试：关注生命周期 + 离线合并的 HTTP 契约。
 *
 * <p>验证什么：
 * <ol>
 *   <li>关注 → 判存 → 清单 → 关注时间 → 取关的完整生命周期，
 *       重复取关回 false（幂等语义，前端按 false 提示"未关注过"）；</li>
 *   <li>★离线合并 HSETNX 语义：正式清单已有的拍品保留原关注时间
 *       （更早的兴趣表达不被离线时间覆盖），只补入新增件——
 *       合并返回"新增数"（已存在的跳过件不计），临时键合并后 DEL；</li>
 *   <li>空清单/未关注是正常分支：空集合、false、null data，不报错。</li>
 * </ol>
 *
 * <p>装配手法：standalone MockMvc（不起 Web 容器）+ 真实 WatchlistService
 * （Hash 主存储与 Set 镜像两个前缀都注入测试命名空间）——关注/取关
 * 走真实 Redis 双写链路，mock 掉服务就验不到 HSETNX 合并语义。
 *
 * <p>时间戳断言手法：watched-at 出参是 LocalDateTime，JSON 形态随
 * ObjectMapper 配置而变（ISO 文本或分量数组）——本测试不钉序列化
 * 形态，改用"合并前后原始响应体逐字相等"证明时间戳未被覆盖，
 * 既验到业务语义又不与序列化配置耦合。
 * 每测试独立 userId 子命名空间；@AfterAll SCAN+UNLINK。
 *
 * <p>【复杂】复杂点：①离线合并 HSETNX 语义编排——游客离线关注 A、B
 * →登录归户，A 此前已在线关注过（正式时间戳 T1），合并必须保留 A
 * 的正式关注时间（更早的兴趣表达不被离线时间覆盖）只补入 B，返回
 * 新增数 1（A 是跳过件不计），临时键合并后立即 DEL（不等 7 天 TTL，
 * TTL 只是"永不登录"兜底）；②时间戳逐字相等手法——watched-at 出参
 * LocalDateTime 的 JSON 形态随 ObjectMapper 配置而变（ISO 文本或分量
 * 数组），不钉序列化形态改用"合并前后原始响应体逐字相等"证明时间戳
 * 未覆盖（验业务语义又不与序列化配置耦合）；③临时键 TTL 测量——
 * 离线关注即设 7 天量级 TTL（断言∈[6 天,7 天]防僵尸键），合并后 DEL
 * 立即（hasKey false），重复合并临时键已不存在→0（幂等）；④Hash+Set
 * 双写链路——HSET+SADD 双写、HEXISTS 判存、HKEYS 全量、HDEL+SREM
 * 双删，每条命令原子双写间隙毫秒级。读者需注意：mock 掉服务就验不到
 * HSETNX 合并语义（必须真实 Redis 双写链路）；Hash 主存储与 Set 镜像
 * 两个前缀都注入测试命名空间。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：WatchlistController 关注生命周期 + 离线合并的
 *       HTTP 契约——关注→判存→清单→关注时间→取关完整生命周期
 *       （重复取关回 false 幂等语义）；★离线合并 HSETNX 语义（正式
 *       清单已有的拍品保留原关注时间，更早的兴趣表达不被离线时间
 *       覆盖，只补入新增件，合并返回"新增数"已存在跳过件不计，临时键
 *       合并后 DEL）；空清单/未关注是正常分支（空集合、false、null
 *       data）。对应 Redis Hash HSETNX 不覆盖语义 + Set 镜像双写与
 *       离线归户业务。</li>
 *   <li><b>②怎么测</b>：standalone MockMvc（不起 Web 容器）+ 真实
 *       WatchlistService（Hash 主存储与 Set 镜像两个前缀都注入测试
 *       命名空间）——关注/取关走真实 Redis 双写链路（mock 掉服务就
 *       验不到 HSETNX 合并语义）；时间戳断言用"合并前后原始响应体
 *       逐字相等"（watched-at 出参 LocalDateTime 的 JSON 形态随
 *       ObjectMapper 配置而变，不钉序列化形态）；临时键 TTL 断言 7 天
 *       量级（∈[6 天,7 天]，离线关注即设防僵尸键）、合并后 hasKey
 *       false（DEL 立即）、重复合并回 0（幂等）；每测试独立 userId 子
 *       命名空间；@AfterAll TestKeyCleanup SCAN+UNLINK。超时预算继承
 *       基类 30s。</li>
 *   <li><b>③为什么可以这样测</b>：HSETNX 不覆盖语义是 Redis 确定性行为
 *       （field 已存在则跳过），离线合并保留更早时间戳是"更早的兴趣
 *       表达不被离线时间覆盖"的业务正确性，返回新增数 1（A 跳过件
 *       不计）钉死合并计数语义；时间戳逐字相等手法是合法解耦断言——
 *       watched-at JSON 形态随 ObjectMapper 配置而变（ISO 文本或分量
 *       数组），钉序列化形态会与配置耦合，"合并前后原始响应体逐字
 *       相等"证明时间戳未覆盖又不与序列化配置耦合（验业务语义非
 *       序列化形态）；临时键 TTL 7 天量级断言是测量学容忍（吸收设置
 *       到读取耗时），合并后 DEL 立即不等 TTL（TTL 只是"永不登录"兜底），
 *       重复合并回 0 是临时键已不存在的幂等语义；Hash+Set 双写每条
 *       命令原子（双写间隙毫秒级），真实 Redis 链路验 HSETNX 合并语义
 *       （mock 掉就验不到）；空清单/未关注统一空态是 Redis 对"操作不
 *       存在的键/字段"的正常分支语义（HKEYS 回空、HEXISTS 回 0、HGET
 *       回 nil、HDEL 回 0）。</li>
 * </ul>
 */
class WatchlistControllerTest extends AbstractEmbeddedRedisTest {

    /** 本类专属清场器 */
    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    /** 字符串模板：直接验证临时键 TTL 与合并后 DEL */
    private final StringRedisTemplate redis;

    /** 正式清单键前缀（测试命名空间） */
    private final String watchlistPrefix;

    /** 被测控制器：真实服务（Hash+Set 双结构） */
    private final WatchlistController controller;

    /** standalone MockMvc：HTTP 层契约验证入口 */
    private MockMvc mockMvc;

    /** 【文章 27-4】构造器注入（测试构造器必须显式 @Autowired） */
    @Autowired
    WatchlistControllerTest(StringRedisTemplate redis) {
        this.redis = redis;
        this.watchlistPrefix = CLEANUP.keyPrefix() + "watchlist:";
        this.controller = new WatchlistController(new WatchlistService(
                redis, watchlistPrefix, CLEANUP.keyPrefix() + "watchlist:set:"));
    }

    /** 每测试前重建 standalone MockMvc（无容器开销） */
    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    /**
     * 【文章 27-4】关注生命周期：watch → contains → 清单 → watched-at → unwatch。
     * 业务：详情页点关注 → 按钮高亮（contains）→ 清单页可见 →
     * 展示关注时间 → 取关后一切归位。
     * 语法点：HSET+SADD 双写、HEXISTS O(1) 判存、HKEYS 全量 field、
     * HGET 时间文本、HDEL+SREM 双删——每条命令原子，双写间隙毫秒级。
     */
    @Test
    void watchLifecycleFromFollowToUnfollow() throws Exception {
        long userId = 9201L;
        long lotId = 92011L;

        // 关注：只回报成败（Result.success()，data 为 null 正常）
        mockMvc.perform(post("/api/watchlist/{userId}/{lotId}", userId, lotId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));
        // 判存 true + 清单含该件
        mockMvc.perform(get("/api/watchlist/{userId}/contains/{lotId}", userId, lotId))
                .andExpect(jsonPath("$.data").value(true));
        mockMvc.perform(get("/api/watchlist/{userId}", userId))
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0]").value("92011"));
        // 关注时间非空（未关注时才是 null，见 emptyWatchlist 测试）
        mockMvc.perform(get("/api/watchlist/{userId}/watched-at/{lotId}", userId, lotId))
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data").exists());
        // 取关：真的删掉回 true
        mockMvc.perform(delete("/api/watchlist/{userId}/{lotId}", userId, lotId))
                .andExpect(jsonPath("$.data").value(true));
        // 取关后判存 false、清单空
        mockMvc.perform(get("/api/watchlist/{userId}/contains/{lotId}", userId, lotId))
                .andExpect(jsonPath("$.data").value(false));
        mockMvc.perform(get("/api/watchlist/{userId}", userId))
                .andExpect(jsonPath("$.data.length()").value(0));
    }

    /**
     * 【文章 27-4】★离线合并：HSETNX 保留更早时间戳 + 只计新增 + 临时键 DEL。
     * 业务：游客离线关注 A、B → 登录归户。但 A 此前已在线关注过——
     * 合并必须保留 A 的正式关注时间（更早的兴趣表达不被覆盖），
     * 只把 B 补进清单；返回新增数 1（A 是跳过件不计）；临时键使命
     * 结束立即 DEL，不等 7 天 TTL（TTL 只是"永不登录"的兜底）。
     * 手法：合并前后 watched-at 原始响应体逐字相等 → 时间戳未覆盖；
     * 临时键 TTL 断言 7 天量级（离线关注即设，防僵尸键）。
     */
    @Test
    void offlineMergeKeepsEarlierTimestampAndDeletesTempKey() throws Exception {
        long userId = 9202L;
        long onlineLot = 92021L;
        long offlineOnlyLot = 92022L;
        String tempId = "tmp-" + CLEANUP.getRunId();
        String tempKey = watchlistPrefix + "temp:" + tempId;

        // 先在线关注 A（正式时间戳 T1）
        mockMvc.perform(post("/api/watchlist/{userId}/{lotId}", userId, onlineLot))
                .andExpect(jsonPath("$.code").value(200));
        String before = mockMvc.perform(
                        get("/api/watchlist/{userId}/watched-at/{lotId}", userId, onlineLot))
                .andExpect(jsonPath("$.data").exists())
                .andReturn().getResponse().getContentAsString();

        // 离线关注 A、B（游客 tempId 暂存，TTL 7 天兜底）
        mockMvc.perform(post("/api/watchlist/offline/{tempId}/{lotId}", tempId, onlineLot))
                .andExpect(jsonPath("$.code").value(200));
        mockMvc.perform(post("/api/watchlist/offline/{tempId}/{lotId}", tempId, offlineOnlyLot))
                .andExpect(jsonPath("$.code").value(200));
        Long ttl = redis.getExpire(tempKey);
        assertThat(ttl).isNotNull().isBetween(60L * 60 * 24 * 6, 60L * 60 * 24 * 7);

        // 登录合并：A 已存在跳过、B 新增 → 返回 1（不是 2）
        mockMvc.perform(post("/api/watchlist/merge")
                        .param("userId", String.valueOf(userId)).param("tempId", tempId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data").value(1));
        // A 的关注时间逐字未变（HSETNX 不覆盖更早时间戳）
        String after = mockMvc.perform(
                        get("/api/watchlist/{userId}/watched-at/{lotId}", userId, onlineLot))
                .andReturn().getResponse().getContentAsString();
        assertThat(after).isEqualTo(before);
        // 清单两件齐全（Set 镜像同步 SADD，contains 走 Hash HEXISTS）
        mockMvc.perform(get("/api/watchlist/{userId}", userId))
                .andExpect(jsonPath("$.data.length()").value(2));
        mockMvc.perform(get("/api/watchlist/{userId}/contains/{lotId}", userId, offlineOnlyLot))
                .andExpect(jsonPath("$.data").value(true));
        // 临时键已 DEL（立即回收，不留残留）
        assertThat(redis.hasKey(tempKey)).isFalse();
        // 重复合并：临时键已不存在 → 0（幂等，正常分支不报错）
        mockMvc.perform(post("/api/watchlist/merge")
                        .param("userId", String.valueOf(userId)).param("tempId", tempId))
                .andExpect(jsonPath("$.data").value(0));
    }

    /**
     * 【文章 27-4】空清单与重复取关的正常分支。
     * 业务：新用户从未关注——清单空集合、判存 false、关注时间 null、
     * 取关 false（本未关注，幂等不报错）；页面空态引导而非异常。
     * 语法点：键不存在时 HKEYS 回空、HEXISTS 回 0、HGET 回 nil、
     * HDEL 回 0——Redis 对"操作不存在的键/字段"统一回空态不报错。
     */
    @Test
    void emptyWatchlistAndRepeatedUnwatchAreNormalBranches() throws Exception {
        long userId = 9203L;
        long lotId = 92031L;

        mockMvc.perform(get("/api/watchlist/{userId}", userId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.length()").value(0));
        mockMvc.perform(get("/api/watchlist/{userId}/contains/{lotId}", userId, lotId))
                .andExpect(jsonPath("$.data").value(false));
        // 未关注：watched-at 的 data 为 null（Optional 空是正常分支）
        mockMvc.perform(get("/api/watchlist/{userId}/watched-at/{lotId}", userId, lotId))
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data").doesNotExist());
        // 本未关注却取关：false（幂等语义）
        mockMvc.perform(delete("/api/watchlist/{userId}/{lotId}", userId, lotId))
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data").value(false));
    }

    /** 【文章 27-16】类级清场：SCAN MATCH 本类 runId 前缀 → UNLINK，只删自己 */
    @AfterAll
    static void cleanupKeys() {
        CLEANUP.cleanup();
    }
}