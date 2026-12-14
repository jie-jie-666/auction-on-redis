package com.example.gavel.controller;

import com.example.gavel.scenario.SessionIndexService;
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
 * 【文章 27-3】SessionController 镜像测试：场次索引 List 读端三端点的 HTTP 契约。
 *
 * <p>验证什么：
 * <ol>
 *   <li>全量清单 LRANGE 0 -1 保序（图录号次序是展示刚需，List 保序
 *       正是选它不选 Set 的原因）+ LLEN O(1) 计数；</li>
 *   <li>★分页口径换算：HTTP page 1 起（人类习惯）→ 服务层 0 起，
 *       控制器 page-1 换算；越界页空列表、非法页码夹到 0（防御不炸）；</li>
 *   <li>未预热场次：空列表/计数 0（键不存在 LRANGE/LLEN 回空态，
 *       预热前访问是正常分支不是异常）。</li>
 * </ol>
 *
 * <p>读写分工：SESSION_INDEX 写入归 M1 预热，本控制器只读+不裁剪
 * （trimTo 是运维操作不暴露 HTTP，防误清索引）——测试用模板
 * rightPushAll 模拟 M1 已写入的拍品 id 序列，与生产边界一致。
 *
 * <p>装配手法：standalone MockMvc + 真实 SessionIndexService
 * （键前缀注入测试命名空间）。每测试独立 sessionId 子命名空间；
 * @AfterAll SCAN+UNLINK。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：SessionController 场次索引 List 读端三端点的
 *       HTTP 契约——全量清单 LRANGE 0 -1 保序（图录号次序是展示
 *       刚需，List 保序正是选它不选 Set 的原因）+ LLEN O(1) 计数；
 *       ★分页口径换算（HTTP page 1 起人类习惯→服务层 0 起，控制器
 *       page-1 换算；越界页空列表、非法页码夹到 0 防御不炸）；未预热
 *       场次空列表/计数 0（键不存在 LRANGE/LLEN 回空态，预热前访问
 *       是正常分支不是异常）。对应 Redis List 保序读端与分页切片特性。</li>
 *   <li><b>②怎么测</b>：standalone MockMvc + 真实 SessionIndexService
 *       （键前缀注入测试命名空间）；读写分工（SESSION_INDEX 写入归
 *       M1 预热，本控制器只读+不裁剪——trimTo 是运维操作不暴露 HTTP
 *       防误清索引），测试用模板 rightPushAll 模拟 M1 已写入的拍品 id
 *       序列与生产边界一致；5 件拍品按图录序 RPUSH（101..105），
 *       page=2&size=2→服务层 page=1→start=2 stop=3→[103,104]；每测试
 *       独立 sessionId 子命名空间；@AfterAll TestKeyCleanup SCAN+UNLINK。
 *       超时预算继承基类 30s。</li>
 *   <li><b>③为什么可以这样测</b>：读写分工与生产边界一致（SESSION_INDEX
 *       写入归 M1 预热，本测试模拟已写入数据控制器只读+不裁剪），
 *       不越界验证写逻辑；List 保序是确定性语义（LRANGE 闭区间切片
 *       O(S+N)），图录次序是展示刚需正是选 List 不选 Set 的原因；
 *       分页换算 page-1 是确定性算术（HTTP 1 起→服务 0 起），越界页
 *       start 超尾回空列表是正常分支；Redis 对不存在的键统一空态
 *       语义（LRANGE 回空列表、LLEN 回 0），读端无需先 EXISTS，预热前
 *       访问是正常分支不是异常；非法页码夹到 0（Math.max(page-1,0)）
 *       防御不炸；standalone MockMvc 毫秒级不起容器，真实 service 走
 *       真实 List 读链路。</li>
 * </ul>
 */
class SessionControllerTest extends AbstractEmbeddedRedisTest {

    /** 本类专属清场器 */
    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    /** 字符串模板：模拟 M1 预热写入索引 */
    private final StringRedisTemplate redis;

    /** 索引键前缀（测试命名空间） */
    private final String indexPrefix;

    /** 被测控制器：真实 List 读端 */
    private final SessionController controller;

    /** standalone MockMvc：HTTP 层契约验证入口 */
    private MockMvc mockMvc;

    /** 【文章 27-3】构造器注入（测试构造器必须显式 @Autowired） */
    @Autowired
    SessionControllerTest(StringRedisTemplate redis) {
        this.redis = redis;
        this.indexPrefix = CLEANUP.keyPrefix() + "session:index:";
        this.controller = new SessionController(new SessionIndexService(redis, indexPrefix));
    }

    /** 每测试前重建 standalone MockMvc（无容器开销） */
    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    /**
     * 【文章 27-3】全量保序 + 计数 + 分页切片 + 越界空列表。
     * 业务：场次详情页"本场拍品清单/分页浏览"——图录次序渲染、
     * "共 N 件"徽标、翻页浏览。
     * 数据：5 件拍品 id 按图录序 RPUSH（101..105）。
     * 语法点：LRANGE 闭区间切片 O(S+N)；page=2&size=2 →
     * 服务层 page=1 → start=2 stop=3 → [103,104]；
     * 越界页 start 超尾 → 空列表（正常分支）。
     */
    @Test
    void fullListCountAndPagingKeepCatalogOrder() throws Exception {
        long sessionId = 9501L;
        redis.opsForList().rightPushAll(indexPrefix + sessionId, "101", "102", "103", "104", "105");

        // 全量保序（图录次序）
        mockMvc.perform(get("/api/sessions/{sessionId}/lots", sessionId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.length()").value(5))
                .andExpect(jsonPath("$.data[0]").value("101"))
                .andExpect(jsonPath("$.data[4]").value("105"));
        // 计数 LLEN O(1)
        mockMvc.perform(get("/api/sessions/{sessionId}/lots/count", sessionId))
                .andExpect(jsonPath("$.data").value(5));
        // 第 1 页（HTTP 1 起 → 服务 0 起）：前两件
        mockMvc.perform(get("/api/sessions/{sessionId}/lots/page", sessionId)
                        .param("page", "1").param("size", "2"))
                .andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.data[0]").value("101"))
                .andExpect(jsonPath("$.data[1]").value("102"));
        // 第 2 页：中间两件（换算 page-1 正确性）
        mockMvc.perform(get("/api/sessions/{sessionId}/lots/page", sessionId)
                        .param("page", "2").param("size", "2"))
                .andExpect(jsonPath("$.data[0]").value("103"))
                .andExpect(jsonPath("$.data[1]").value("104"));
        // 第 3 页：只剩一件（尾页不满是正常形态）
        mockMvc.perform(get("/api/sessions/{sessionId}/lots/page", sessionId)
                        .param("page", "3").param("size", "2"))
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0]").value("105"));
        // 越界页：空列表不报错
        mockMvc.perform(get("/api/sessions/{sessionId}/lots/page", sessionId)
                        .param("page", "9").param("size", "2"))
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.length()").value(0));
    }

    /**
     * 【文章 27-3】缺省分页参数与非法页码防御 + 未预热空态。
     * 业务：前端不传分页参数走默认（page=1 size=10）；传 0/负数
     * 是非法输入——夹到第 0 页（Math.max(page-1,0)）防御不炸；
     * 预热前访问场次页：空清单引导而非异常。
     * 语法点：键不存在 LRANGE 回空列表、LLEN 回 0——Redis 对
     * 不存在的键统一空态语义，读端无需先 EXISTS。
     */
    @Test
    void defaultPagingInvalidPageAndUnwarmedSession() throws Exception {
        long sessionId = 9502L;
        long emptySession = 9503L;
        redis.opsForList().rightPushAll(indexPrefix + sessionId, "201", "202", "203");

        // 缺省 page=1 size=10：全量 3 件
        mockMvc.perform(get("/api/sessions/{sessionId}/lots/page", sessionId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.length()").value(3))
                .andExpect(jsonPath("$.data[0]").value("201"));
        // 非法页码 0/-5：夹到第 0 页（与 page=1 同结果，防御不炸）
        mockMvc.perform(get("/api/sessions/{sessionId}/lots/page", sessionId)
                        .param("page", "0").param("size", "2"))
                .andExpect(jsonPath("$.data[0]").value("201"));
        mockMvc.perform(get("/api/sessions/{sessionId}/lots/page", sessionId)
                        .param("page", "-5").param("size", "2"))
                .andExpect(jsonPath("$.data[0]").value("201"));
        // 未预热场次：空列表/计数 0/分页空（正常分支）
        mockMvc.perform(get("/api/sessions/{sessionId}/lots", emptySession))
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.length()").value(0));
        mockMvc.perform(get("/api/sessions/{sessionId}/lots/count", emptySession))
                .andExpect(jsonPath("$.data").value(0));
        mockMvc.perform(get("/api/sessions/{sessionId}/lots/page", emptySession))
                .andExpect(jsonPath("$.data.length()").value(0));
    }

    /** 【文章 27-16】类级清场：SCAN MATCH 本类 runId 前缀 → UNLINK，只删自己 */
    @AfterAll
    static void cleanupKeys() {
        CLEANUP.cleanup();
    }
}