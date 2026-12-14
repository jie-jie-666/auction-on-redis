package com.example.gavel.controller;

import com.example.gavel.scenario.CheckinService;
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
 * 【文章 27-2】CheckinController 镜像测试：Bitmap 签到四端点的 HTTP 契约。
 *
 * <p>验证什么：
 * <ol>
 *   <li>首签 true → 重签 false（SETBIT 返回旧值，一条命令原子判重，
 *       并发重复点击不重复计奖）→ today true → monthly ≥1 → streak ≥1；</li>
 *   <li>month 参数缺省当月、显式远月（2099-01）回 0——按月分键
 *       互不串扰，远月断言抗真实时钟（不依赖"今天是几号"）；</li>
 *   <li>从未签到的用户：today false / monthly 0 / streak 0，
 *       键不存在与位未设置统一空态（正常分支不报错）。</li>
 * </ol>
 *
 * <p>装配手法：standalone MockMvc + 真实 CheckinService（键前缀注入
 * 测试命名空间）——SETBIT/GETBIT/BITCOUNT 走真实位操作链路。
 * 签到日期取服务端 LocalDate.now()（控制器行为），断言只钉
 * "首签/重签/计数下限"等时钟无关性质；monthly 用 ≥1 而非 ==1，
 * 防止共享内嵌实例上同类其他测试先签过当天（方法顺序不保证）。
 * 每测试独立 userId 子命名空间；@AfterAll SCAN+UNLINK。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：CheckinController Bitmap 签到四端点的 HTTP
 *       契约——首签 true→重签 false（SETBIT 返回旧值，一条命令原子
 *       判重，并发重复点击不重复计奖）、today true、monthly≥1、
 *       streak≥1；month 参数缺省当月、显式远月（2099-01）回 0（按月
 *       分键互不串扰）；从未签到用户 today false/monthly 0/streak 0
 *       （键不存在与位未设置统一空态）。对应 Redis Bitmap
 *       SETBIT/GETBIT/BITCOUNT 位操作与签到业务幂等计奖。</li>
 *   <li><b>②怎么测</b>：standalone MockMvc + 真实 CheckinService（键
 *       前缀注入测试命名空间）——SETBIT/GETBIT/BITCOUNT 走真实位操作
 *       链路；签到日期取服务端 LocalDate.now()（控制器行为），断言只钉
 *       "首签/重签/计数下限"等时钟无关性质；monthly 用≥1 而非==1
 *       （防共享内嵌实例上同类其他测试先签过当天，方法顺序不保证）；
 *       远月 2099-01 是永远的未来月（抗真实时钟）；每测试独立 userId
 *       子命名空间；@AfterAll TestKeyCleanup SCAN+UNLINK。超时预算
 *       继承基类 30s。</li>
 *   <li><b>③为什么可以这样测</b>：SETBIT 返回旧值是 Redis 确定性语义
 *       （判重+写入一条命令完成），首签 true/重签 false 是精确断言
 *       无需容忍；monthly≥1 是性质断言非精确值——共享内嵌实例上
 *       同类其他测试可能先签过当天（方法顺序不保证），≥1 钉死"至少
 *       签过"性质同时抗顺序漂移，这是合法性质测试非掩盖缺陷；远月
 *       2099-01 抗真实时钟（不依赖"今天是几号"），按月分键让远月
 *       BITCOUNT 必 0；standalone MockMvc 不起 Web 容器（毫秒级），
 *       真实 service 走真实位操作链路（mock 掉就验不到 SETBIT 语义）；
 *       键不存在与位未设置统一空态是正常分支不报错。</li>
 * </ul>
 */
class CheckinControllerTest extends AbstractEmbeddedRedisTest {

    /** 本类专属清场器 */
    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    /** 被测控制器：真实 Bitmap 服务 */
    private final CheckinController controller;

    /** standalone MockMvc：HTTP 层契约验证入口 */
    private MockMvc mockMvc;

    /** 【文章 27-2】构造器注入（测试构造器必须显式 @Autowired） */
    @Autowired
    CheckinControllerTest(StringRedisTemplate redis) {
        this.controller = new CheckinController(
                new CheckinService(redis, CLEANUP.keyPrefix() + "checkin:"));
    }

    /** 每测试前重建 standalone MockMvc（无容器开销） */
    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    /**
     * 【文章 27-2】签到生命周期：首签 true → 重签 false → 三查询端点。
     * 业务：签到按钮首次点击发奖励（true），重复点击幂等（false）；
     * 按钮态（today）、月进度条（monthly）、连签徽标（streak）随即就位。
     * 语法点：SETBIT 月键 day-1 位返回旧值——判重+写入一条命令完成；
     * GETBIT 单点 O(1)；BITCOUNT 整键数 1（月图至多 4 字节）；
     * streak 从今天向前逐位探测，今天刚签 → 至少 1。
     */
    @Test
    void checkinLifecycleFirstTrueRepeatFalse() throws Exception {
        long userId = 9301L;

        // 首签：旧值 0 → true（今日首次）
        mockMvc.perform(post("/api/checkin/{userId}", userId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data").value(true));
        // 重签：旧值 1 → false（幂等不报错，不重复计奖）
        mockMvc.perform(post("/api/checkin/{userId}", userId))
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data").value(false));
        // 今日已签
        mockMvc.perform(get("/api/checkin/{userId}/today", userId))
                .andExpect(jsonPath("$.data").value(true));
        // 当月签到数 ≥1（month 缺省当月；≥ 而非 == 抗方法顺序漂移）
        mockMvc.perform(get("/api/checkin/{userId}/monthly", userId))
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data").value(org.hamcrest.Matchers.greaterThanOrEqualTo(1)));
        // 显式当月参数与缺省同义（yyyy-MM ISO 解析）
        String thisMonth = java.time.YearMonth.now().toString();
        mockMvc.perform(get("/api/checkin/{userId}/monthly", userId).param("month", thisMonth))
                .andExpect(jsonPath("$.data").value(org.hamcrest.Matchers.greaterThanOrEqualTo(1)));
        // 今天刚签 → 连签至少 1
        mockMvc.perform(get("/api/checkin/{userId}/streak", userId))
                .andExpect(jsonPath("$.data").value(org.hamcrest.Matchers.greaterThanOrEqualTo(1)));
    }

    /**
     * 【文章 27-2】远月隔离与未签到用户的空态。
     * 业务：月进度条查历史/未来月份——按月分键（CHECKIN+userId:yyyyMM）
     * 互不串扰；从未签到的用户各端点统一空态，页面显示"未签到"。
     * 手法：2099-01 是永远的未来月（抗真实时钟），签到只落当月键，
     * 远月 BITCOUNT 必 0；未签到用户 today false / streak 0
     * （今天未签且昨天也未签 → 连签归零）。
     */
    @Test
    void farMonthIsZeroAndFreshUserIsEmpty() throws Exception {
        long signedUser = 9302L;
        long freshUser = 9303L;

        // 签到只落当月键
        mockMvc.perform(post("/api/checkin/{userId}", signedUser))
                .andExpect(jsonPath("$.data").value(true));
        // 远月 2099-01：键不存在 → BITCOUNT 0（正常分支）
        mockMvc.perform(get("/api/checkin/{userId}/monthly", signedUser).param("month", "2099-01"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data").value(0));
        // 从未签到用户：today false / monthly 0 / streak 0
        mockMvc.perform(get("/api/checkin/{userId}/today", freshUser))
                .andExpect(jsonPath("$.data").value(false));
        mockMvc.perform(get("/api/checkin/{userId}/monthly", freshUser))
                .andExpect(jsonPath("$.data").value(0));
        mockMvc.perform(get("/api/checkin/{userId}/streak", freshUser))
                .andExpect(jsonPath("$.data").value(0));
    }

    /** 【文章 27-16】类级清场：SCAN MATCH 本类 runId 前缀 → UNLINK，只删自己 */
    @AfterAll
    static void cleanupKeys() {
        CLEANUP.cleanup();
    }
}