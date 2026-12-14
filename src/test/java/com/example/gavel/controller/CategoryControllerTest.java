package com.example.gavel.controller;

import com.example.gavel.common.RedisKeyConstants;
import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.util.ScanCleanupUtil;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.util.Map;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 【文章 27-16】CategoryController MockMvc 契约测试：列表/树/改名/校验四路径。
 *
 * <p>验证什么：
 * <ol>
 *   <li>GET /api/categories → 4 个种子分类（@Cacheable 读路径的 Web 出口）；</li>
 *   <li>GET /api/categories/tree → 4 个根节点（种子全 parentId=0）；</li>
 *   <li>PUT /api/categories/{id} 改名 → 200，再读列表见新名
 *       （@CacheEvict 失效 + 回源重建链路完整）；</li>
 *   <li>@Valid 校验：空名 → 400（入口拒绝，不进服务层污染缓存）；</li>
 *   <li>不存在分类 → 404（服务层 BusinessException 经全局翻译）。</li>
 * </ol>
 *
 * <p>测试纪律：改名必还原（共享 H2 种子冻结）；分类缓存层是生产前缀
 * （无 runId），@AfterEach 经 ScanCleanupUtil 按 LOT_CATEGORY 前缀
 * SCAN+UNLINK 定向清场，防残留键污染后续"首调写回"断言。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：CategoryController 列表/树/改名/校验四路径的
 *       Web 契约——GET /api/categories 列表（4 个种子分类，@Cacheable
 *       读路径的 Web 出口）、GET /api/categories/tree 类目树（4 个根
 *       节点，种子全 parentId=0）、PUT 改名（200 再读列表见新名，
 *       @CacheEvict 失效+回源重建链路完整）、@Valid 校验（空名→400
 *       入口拒绝不进服务层污染缓存）、不存在分类→404（服务层
 *       BusinessException 经全局翻译）。对应 Spring Cache 注解式缓存
 *       （@Cacheable/@CacheEvict）与平台 Result 外壳契约。</li>
 *   <li><b>②怎么测</b>：@AutoConfigureMockMvc 完整容器（继承
 *       AbstractEmbeddedRedisTest，真实 Redis + H2 种子）；MockMvc 走
 *       完整 DispatcherServlet 链（参数绑定/消息转换/异常翻译）；
 *       jsonPath 断言 code/data 形状与种子真值；改名用 try/finally 保证
 *       还原种子名（再走一次 rename 顺带再 evict 清场）；@AfterEach 经
 *       ScanCleanupUtil 按 LOT_CATEGORY 生产前缀 SCAN+UNLINK（该层无
 *       runId），防残留键污染后续"首调写回"断言。超时预算继承基类 30s。</li>
 *   <li><b>③为什么可以这样测</b>：MockMvc 走完整 DispatcherServlet 链
 *       却不起真实端口——快、稳、无端口冲突，契约断言与真 HTTP 等价；
 *       改名必还原是共享 H2 种子冻结纪律（data.sql 种子是跨模块断言
 *       的真值源，污染会破坏后续测试）；分类缓存层是生产前缀（无
 *       runId），@AfterEach 定向清理只删本模块分类缓存键不误伤他层；
 *       @CacheEvict(allEntries=true) 清空列表+树两键下次 findAll 回源拿
 *       新名——与手写"先更库再删缓存"同一时序（策略三对照）；空名
 *       入口拒绝是第一道防线（进了服务层会污染缓存，列表里出现无名
 *       分类）；异常路径不删缓存（beforeInvocation=false）缓存原样保留。</li>
 * </ul>
 */
@AutoConfigureMockMvc
class CategoryControllerTest extends AbstractEmbeddedRedisTest {

    /** 种子分类 id=1 原名（data.sql 冻结，改名验证后必还原） */
    private static final long SEED_CATEGORY_ID = 1L;
    private static final String SEED_CATEGORY_NAME = "瓷器";

    /** 不存在的分类 id：rename 必 0 行 → 404 */
    private static final long GHOST_CATEGORY_ID = 99_999_999L;

    private final MockMvc mockMvc;
    private final ObjectMapper objectMapper;
    private final ScanCleanupUtil scanCleanupUtil;

    /** 【文章 27-16】构造器注入：显式 @Autowired */
    @Autowired
    CategoryControllerTest(MockMvc mockMvc, ObjectMapper objectMapper, ScanCleanupUtil scanCleanupUtil) {
        this.mockMvc = mockMvc;
        this.objectMapper = objectMapper;
        this.scanCleanupUtil = scanCleanupUtil;
    }

    /**
     * 【文章 27-16】分类列表：4 个种子分类，首件瓷器。
     * 首次请求查库写缓存（@Cacheable），响应经 Result 外壳包装。
     */
    @Test
    void listReturnsFourSeedCategories() throws Exception {
        mockMvc.perform(get("/api/categories"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.length()").value(4))
                .andExpect(jsonPath("$.data[0].name").value(SEED_CATEGORY_NAME));
    }

    /**
     * 【文章 27-16】类目树：4 个根节点，各自 children 空。
     * 与列表各占一个缓存键（#root.method.name），互不串数据。
     */
    @Test
    void treeReturnsFourRoots() throws Exception {
        mockMvc.perform(get("/api/categories/tree"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.length()").value(4))
                .andExpect(jsonPath("$.data[0].name").value(SEED_CATEGORY_NAME))
                .andExpect(jsonPath("$.data[0].children.length()").value(0));
    }

    /**
     * 【文章 27-16】改名链路：PUT 200 → 再读列表见新名（失效+重建完整）。
     *
     * <p>@CacheEvict(allEntries=true) 清空列表+树两键，下次 findAll
     * 回源拿新名——与手写"先更库再删缓存"同一时序（策略三对照）。
     * finally 还原种子名（再走一次 rename，顺带再 evict 清场）。
     */
    @Test
    void renameThenListSeesNewName() throws Exception {
        String renamed = "瓷器·控制器验证";
        try {
            mockMvc.perform(put("/api/categories/{id}", SEED_CATEGORY_ID)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of("name", renamed))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(200));

            mockMvc.perform(get("/api/categories"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data[0].name").value(renamed));
        } finally {
            mockMvc.perform(put("/api/categories/{id}", SEED_CATEGORY_ID)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of("name", SEED_CATEGORY_NAME))))
                    .andExpect(status().isOk());
        }
    }

    /**
     * 【文章 27-16】@Valid 入口校验：空名 → 400，不进服务层。
     *
     * <p>@NotBlank 拒绝 null/空串/纯空白；MethodArgumentNotValidException
     * 经全局翻译器转 400 + 字段错误明细。空名若进了服务层会污染缓存
     * （列表里出现无名分类）——入口拒绝是第一道防线。
     */
    @Test
    void blankNameRejectedWith400() throws Exception {
        mockMvc.perform(put("/api/categories/{id}", SEED_CATEGORY_ID)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("name", ""))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(400));
    }

    /**
     * 【文章 27-16】不存在分类：rename 0 行 → 服务层抛 404 → 全局翻译。
     * 异常路径不删缓存（beforeInvocation=false），缓存原样保留。
     */
    @Test
    void ghostRenameReturns404() throws Exception {
        mockMvc.perform(put("/api/categories/{id}", GHOST_CATEGORY_ID)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("name", "任意名"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(404));
    }

    /**
     * 【文章 27-16】实例级清场：分类缓存层按前缀 SCAN+UNLINK。
     * 该层只有本模块分类缓存键，定向清理不误伤他层。
     */
    @AfterEach
    void evictCategoryCacheLayer() {
        scanCleanupUtil.cleanupByPattern(RedisKeyConstants.LOT_CATEGORY + "*");
    }
}