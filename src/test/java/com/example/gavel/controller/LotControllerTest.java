package com.example.gavel.controller;

import com.example.gavel.common.RedisKeyConstants;
import com.example.gavel.entity.Lot;
import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 【文章 27-16】LotController MockMvc 契约测试：跨模块冻结 API 的精确断言。
 *
 * <p>验证什么（M5 流水线冒烟依赖的冻结契约）：
 * <ol>
 *   <li>GET /api/lots/{id} → HTTP 200 + Result.code=200，data 含
 *       id/title/currentPrice 等种子真值（lot1=青釉缠枝莲纹瓶，8000.00）；</li>
 *   <li>★randomCode 抹除：响应体 "randomCode":null（值为 null 不构成泄露），
 *       而缓存里仍是完整短码——抹除只发生在响应组装，不污染内部数据；</li>
 *   <li>查无分支：HTTP 200 + Result.code=404（全局异常翻译，非裸 404 页）；</li>
 *   <li>场次清单：逐件抹除短码；空场次返回空列表（正常分支）。</li>
 * </ol>
 *
 * <p>为什么用 MockMvc 而非真端口：@SpringBootTest 默认 MOCK web 环境，
 * MockMvc 走完整 DispatcherServlet 链路（参数绑定/消息转换/异常翻译）
 * 却不起真实端口——快、稳、无端口冲突，契约断言与真 HTTP 等价。
 *
 * <p>测试纪律：详情回源写回的生产键 LOT_DETAIL+1 在 @AfterEach 定向删除，
 * 防残留污染其他测试类的"首调写回"断言。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：LotController 跨模块冻结 API 的精确断言（M5
 *       流水线冒烟依赖）——GET /api/lots/{id} 详情（HTTP 200 +
 *       Result.code=200，data 含 id/title/currentPrice 等种子真值，
 *       lot1=青釉缠枝莲纹瓶 8000.00）；★randomCode 抹除（响应体
 *       "randomCode":null，值为 null 不构成泄露，而缓存里仍是完整
 *       短码——抹除只发生在响应组装不污染内部数据）；查无分支
 *       （HTTP 200 + Result.code=404 全局异常翻译非裸 404 页）；场次
 *       清单逐件抹除短码、空场次返回空列表。对应防遍历短码最小暴露
 *       的冻结契约与 Cache-Aside 读路径。</li>
 *   <li><b>②怎么测</b>：@AutoConfigureMockMvc 完整容器（继承
 *       AbstractEmbeddedRedisTest，真实 Redis + H2 种子，MOCK web
 *       环境）；MockMvc 走完整 DispatcherServlet 链（参数绑定/消息
 *       转换/异常翻译）却不起真实端口；jsonPath 断言 code/data 形状
 *       + randomCode nullValue；currentPrice 用 readTree+decimalValue
 *       精确比较（BigDecimal 金额禁 double equals，isEqualByComparingTo
 *       走 compareTo）；缓存完整性断言（LOT_DETAIL+1 里 randomCode
 *       仍=GV270001）；everyItem(nullValue()) 断言清单逐件抹除；
 *       @AfterEach 定向删除生产键 LOT_DETAIL+1（防残留污染其他测试
 *       类的"首调写回"断言）。超时预算继承基类 30s。</li>
 *   <li><b>③为什么可以这样测</b>：MockMvc 走完整 DispatcherServlet 链
 *       却不起真实端口——快、稳、无端口冲突，契约断言与真 HTTP
 *       等价（为什么不用真端口）；★抹除与完整性的边界是关键契约
 *       （响应体 randomCode=null 对外最小暴露，缓存 LOT_DETAIL+1 里
 *       randomCode 仍完整——预热/反查内部要用），若控制器误把缓存
 *       对象也抹了（如直接改缓存引用）内部反查链路会断，本断言钉死
 *       "抹除只发生在响应组装这一步"；BigDecimal 金额禁 double equals
 *       （精度陷阱），isEqualByComparingTo 走 compareTo 精确比较；布隆
 *       拦截无效 id（零 DB 查询），查无是正常业务分支（HTTP 200 +
 *       Result.code=404）；列表页是爬虫最爱的批量入口，everyItem 逐件
 *       抹除漏抹一件即泄露一个反查凭证；@AfterEach 而非 @AfterAll
 *       （每个方法后立刻清，防方法间残留干扰）。</li>
 * </ul>
 */
@AutoConfigureMockMvc
class LotControllerTest extends AbstractEmbeddedRedisTest {

    /** 种子 lot1 真值（data.sql 冻结，M5 探针同源断言） */
    private static final long SEED_LOT_ID = 1L;
    private static final String SEED_LOT_TITLE = "青釉缠枝莲纹瓶";
    private static final String SEED_LOT_CODE = "GV270001";

    /** 不存在的拍品 id：布隆拦截 → 404 业务码 */
    private static final long GHOST_LOT_ID = 99_999_999L;

    private final MockMvc mockMvc;
    private final ObjectMapper objectMapper;
    private final RedisTemplate<String, Object> redisTemplate;

    /** 【文章 27-16】构造器注入：显式 @Autowired */
    @Autowired
    LotControllerTest(MockMvc mockMvc, ObjectMapper objectMapper,
                      RedisTemplate<String, Object> redisTemplate) {
        this.mockMvc = mockMvc;
        this.objectMapper = objectMapper;
        this.redisTemplate = redisTemplate;
    }

    /**
     * 【文章 27-16】详情契约：种子真值 + 短码抹除 + 缓存完整性三重断言。
     *
     * <p>★抹除与完整性的边界：响应体 randomCode=null（对外最小暴露），
     * 缓存 LOT_DETAIL+1 里 randomCode 仍=GV270001（预热/反查内部要用）。
     * 若控制器误把缓存对象也抹了（如直接改缓存引用），内部反查链路会断——
     * 本断言钉死"抹除只发生在响应组装这一步"。
     *
     * <p>currentPrice 用 readTree+decimalValue 精确比较：BigDecimal 金额
     * 禁 double  equals（精度陷阱），isEqualByComparingTo 走 compareTo。
     */
    @Test
    void detailReturnsSeedLotWithErasedCodeButIntactCache() throws Exception {
        MvcResult result = mockMvc.perform(get("/api/lots/{id}", SEED_LOT_ID))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.id").value(SEED_LOT_ID))
                .andExpect(jsonPath("$.data.title").value(SEED_LOT_TITLE))
                .andExpect(jsonPath("$.data.randomCode").value(nullValue()))
                .andReturn();

        JsonNode data = objectMapper.readTree(result.getResponse().getContentAsString()).get("data");
        assertThat(data.get("currentPrice").decimalValue()).isEqualByComparingTo("8000.00");
        assertThat(data.get("startPrice").decimalValue()).isEqualByComparingTo("8000.00");

        // 缓存完整性：抹除不污染内部数据（缓存里短码仍在）
        Object cached = redisTemplate.opsForValue().get(RedisKeyConstants.LOT_DETAIL + SEED_LOT_ID);
        assertThat(cached).isInstanceOf(Lot.class);
        assertThat(((Lot) cached).getRandomCode())
                .as("缓存必须保留完整短码——抹除只发生在响应组装")
                .isEqualTo(SEED_LOT_CODE);
    }

    /**
     * 【文章 27-16】查无分支：HTTP 200 + Result.code=404，data 为 null。
     *
     * <p>平台契约：HTTP 状态码统一 200，成败由 Result.code 表达——
     * 前端只解析一套外壳。布隆拦截无效 id（零 DB 查询），
     * 控制器抛 BusinessException(404)，全局异常翻译器转成 fail 外壳。
     */
    @Test
    void ghostDetailReturnsBusiness404InHttp200() throws Exception {
        mockMvc.perform(get("/api/lots/{id}", GHOST_LOT_ID))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(404))
                .andExpect(jsonPath("$.data").value(nullValue()));
    }

    /**
     * 【文章 27-16】场次清单：4 件拍品逐件抹除短码。
     *
     * <p>列表页是爬虫最爱的批量入口——everyItem(nullValue()) 断言
     * 每一件 randomCode 都为 null，漏抹一件即泄露一个反查凭证。
     */
    @Test
    void sessionListErasesEveryRandomCode() throws Exception {
        mockMvc.perform(get("/api/lots/session/{sessionId}", 1L))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.length()").value(4))
                .andExpect(jsonPath("$.data[0].title").value(SEED_LOT_TITLE))
                .andExpect(jsonPath("$.data[*].randomCode").value(everyItem(nullValue())));
    }

    /**
     * 【文章 27-16】空场次：返回空列表而非 404（正常业务分支）。
     * 不存在的场次没有拍品是合法状态，前端渲染空态即可。
     */
    @Test
    void emptySessionReturnsEmptyList() throws Exception {
        mockMvc.perform(get("/api/lots/session/{sessionId}", GHOST_LOT_ID))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.length()").value(0));
    }

    /**
     * 【文章 27-16】实例级清场：详情回源写回的生产键定向删除。
     * 用 @AfterEach 而非 @AfterAll：每个方法后立刻清，防方法间残留干扰。
     */
    @AfterEach
    void evictDetailKey() {
        redisTemplate.delete(RedisKeyConstants.LOT_DETAIL + SEED_LOT_ID);
    }
}