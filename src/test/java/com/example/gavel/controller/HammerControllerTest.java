package com.example.gavel.controller;

import com.example.gavel.auction.HammerFallService;
import com.example.gavel.auction.HammerResult;
import com.example.gavel.common.BusinessException;
import com.example.gavel.common.GlobalExceptionHandler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.math.BigDecimal;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 【文章 27-16】HammerController 镜像测试：落槌 HTTP 入口 + 异常翻译契约。
 *
 * <p>验证什么：
 * <ol>
 *   <li>整场落槌透传成交件数、单件落槌透传 HammerResult 六字段
 *       （DEAL 带订单信息 / PASSED、SKIPPED 订单字段 null）；</li>
 *   <li>★异常翻译契约（GlobalExceptionHandler 平台既定口径）：
 *       BusinessException 404/409 → HTTP 状态仍 200、成败由
 *       Result.code 表达、message 原样透传（前端只解析一套外壳）；</li>
 *   <li>兜底异常 → code=500 固定文案"系统繁忙"——SQL 片段等
 *       内部细节只进日志不出接口（信息泄漏防线）。</li>
 * </ol>
 *
 * <p>装配手法：Mockito mock HammerFallService——落槌业务正确性
 * （锁包事务/幂等门禁/建单）归 HammerFallServiceTest 全链路验证，
 * 本测试只钉 HTTP 层职责：路径映射、Result 外壳组装、异常收口。
 * mock 掉服务后本类零 Redis/DB 依赖 → 纯 JUnit 不继承
 * AbstractEmbeddedRedisTest（不起容器，毫秒级）。
 * ★standalone MockMvc 必须显式 .setControllerAdvice(new
 * GlobalExceptionHandler())——standalone 不扫描 @RestControllerAdvice，
 * 不挂则异常直接炸 ServletException 验不到翻译契约。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：HammerController 落槌 HTTP 入口 + 异常翻译
 *       契约——整场落槌透传成交件数、单件落槌透传 HammerResult 六
 *       字段（DEAL 带订单信息/PASSED、SKIPPED 订单字段 null）；
 *       ★异常翻译契约（BusinessException 404/409→HTTP 状态仍 200、
 *       成败由 Result.code 表达、message 原样透传）；兜底异常→code=500
 *       固定文案"系统繁忙"（SQL 片段等内部细节只进日志不出接口，
 *       信息泄漏防线）。对应平台 GlobalExceptionHandler 统一异常收口
 *       契约与控制器薄层职责。</li>
 *   <li><b>②怎么测</b>：Mockito mock HammerFallService（落槌业务正确性
 *       归 HammerFallServiceTest 全链路验证，本测试只钉 HTTP 层职责：
 *       路径映射、Result 外壳组装、异常收口）；mock 掉服务后本类零
 *       Redis/DB 依赖→纯 JUnit 不继承 AbstractEmbeddedRedisTest（不起
 *       容器，毫秒级）；standalone MockMvc 必须显式 .setControllerAdvice
 *       (new GlobalExceptionHandler())（standalone 不扫描
 *       @RestControllerAdvice，不挂则异常直接炸 ServletException）；
 *       when().thenReturn/thenThrow 打桩各分支，jsonPath 断言
 *       code/message/data 形状；兜底异常 stub 抛带敏感细节的
 *       RuntimeException，断言响应不含细节原文。</li>
 *   <li><b>③为什么可以这样测</b>：mock 服务层是合法分工——落槌业务
 *       正确性（锁包事务/幂等门禁/建单）归 HammerFallServiceTest 全
 *       链路验证，本测试只钉 HTTP 层职责（路径映射/Result 外壳/异常
 *       收口），mock 后零 Redis/DB 依赖毫秒级且断言目标纯粹；
 *       ★standalone 不扫描 @RestControllerAdvice 是装配陷阱（必须显式
 *       setControllerAdvice，否则异常不被翻译直接炸 ServletException
 *       验不到翻译契约）；HTTP 统一 200 成败由 Result.code 表达是平台
 *       冻结契约（404/409 是"规则拒绝"不是系统故障，前端只解析一套
 *       外壳）；兜底异常固定文案是信息泄漏防线（堆栈/SQL 片段/类名
 *       只进 error 日志不出接口）；BigDecimal 金额直达 JSON 数值字面量
 *       （9000.00 无浮点尾数，精度纪律）。</li>
 * </ul>
 */
class HammerControllerTest {

    /** mock 落槌服务：业务正确性归 HammerFallServiceTest，这里只验 HTTP 层 */
    private final HammerFallService hammerFallService = mock(HammerFallService.class);

    /** standalone MockMvc：挂全局异常处理器验翻译契约 */
    private MockMvc mockMvc;

    /** 每测试前重建：控制器 + 异常收口（standalone 不自动扫 Advice） */
    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.standaloneSetup(new HammerController(hammerFallService))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    /**
     * 【文章 27-16】整场落槌：透传成交件数。
     * 业务：拍卖师手动收官/SESSION_END 延时触发复用同一服务——
     * 返回 DEAL 件数供前端提示"本场成交 N 件"。
     * 幂等语义（重复落槌全 SKIPPED 计 0）由服务层保证，
     * 控制器只透传 int，这里钉透传不加工。
     */
    @Test
    void hammerSessionReturnsDealCount() throws Exception {
        when(hammerFallService.hammerFall(1L)).thenReturn(2);

        mockMvc.perform(post("/api/hammer/sessions/{sessionId}", 1L))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.message").value("ok"))
                .andExpect(jsonPath("$.data").value(2));
    }

    /**
     * 【文章 27-16】单件落槌 DEAL 分支：六字段完整透传。
     * 业务：成交后前端弹"成交确认"——订单号（GV 短号）、成交价、
     * 竞得人一次给齐。金额 BigDecimal 直达 JSON 数值字面量
     * （9000.00 无浮点尾数，精度纪律）。
     */
    @Test
    void hammerLotDealBranchCarriesOrderFields() throws Exception {
        when(hammerFallService.hammerLot(5L)).thenReturn(new HammerResult(
                5L, "DEAL", 101L, "GV1001", new BigDecimal("9000.00"), 1L));

        mockMvc.perform(post("/api/hammer/lots/{lotId}", 5L))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.lotId").value(5))
                .andExpect(jsonPath("$.data.outcome").value("DEAL"))
                .andExpect(jsonPath("$.data.orderId").value(101))
                .andExpect(jsonPath("$.data.orderNo").value("GV1001"))
                .andExpect(jsonPath("$.data.amount").value(9000.00))
                .andExpect(jsonPath("$.data.userId").value(1));
    }

    /**
     * 【文章 27-16】PASSED/SKIPPED 分支：订单字段 null 是契约形态。
     * 业务：流拍（无出价）与幂等跳过（已终态）都不建单——
     * orderId/orderNo/amount/userId 仅 DEAL 分支非空，
     * 前端按 outcome 判分支后再取值（取 null 订单字段是逻辑错误）。
     */
    @Test
    void passedAndSkippedBranchesHaveNullOrderFields() throws Exception {
        when(hammerFallService.hammerLot(6L))
                .thenReturn(new HammerResult(6L, "PASSED", null, null, null, null));
        when(hammerFallService.hammerLot(7L))
                .thenReturn(new HammerResult(7L, "SKIPPED", null, null, null, null));

        mockMvc.perform(post("/api/hammer/lots/{lotId}", 6L))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.outcome").value("PASSED"))
                .andExpect(jsonPath("$.data.orderNo").doesNotExist())
                .andExpect(jsonPath("$.data.amount").doesNotExist());
        mockMvc.perform(post("/api/hammer/lots/{lotId}", 7L))
                .andExpect(jsonPath("$.data.outcome").value("SKIPPED"))
                .andExpect(jsonPath("$.data.orderId").doesNotExist());
    }

    /**
     * 【文章 27-16】★业务异常翻译：404/409 → HTTP 200 + Result.code 透传。
     * 业务：拍品/场次不存在（404）、抢锁失败他人正在落槌（409，
     * 前端提示"落槌处理中"稍后重试）——都是"规则拒绝"不是系统故障。
     * 契约：HTTP 状态码统一 200、成败由 Result.code 表达，
     * message 原样透传（用户需要看到具体原因）；控制器不 try-catch，
     * 异常沿调用栈上抛由 @RestControllerAdvice 收口。
     */
    @Test
    void businessExceptionsTranslateToHttp200WithOriginalCode() throws Exception {
        when(hammerFallService.hammerLot(404L))
                .thenThrow(new BusinessException(404, "拍品不存在：404"));
        when(hammerFallService.hammerLot(409L))
                .thenThrow(new BusinessException(409, "落槌处理中，请稍后重试"));
        when(hammerFallService.hammerFall(404L))
                .thenThrow(new BusinessException(404, "场次不存在：404"));

        // 404：HTTP 仍 200，code/message 原样透传
        mockMvc.perform(post("/api/hammer/lots/{lotId}", 404L))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(404))
                .andExpect(jsonPath("$.message").value("拍品不存在：404"))
                .andExpect(jsonPath("$.data").doesNotExist());
        // 409：同契约
        mockMvc.perform(post("/api/hammer/lots/{lotId}", 409L))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(409))
                .andExpect(jsonPath("$.message").value("落槌处理中，请稍后重试"));
        // 整场落槌的 404 走同一收口
        mockMvc.perform(post("/api/hammer/sessions/{sessionId}", 404L))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(404))
                .andExpect(jsonPath("$.message").value("场次不存在：404"));
    }

    /**
     * 【文章 27-16】兜底异常：固定文案，内部细节不出接口。
     * 业务：意外异常（NPE/SQL 错误等）是系统故障——对外只回
     * "系统繁忙，请稍后重试"，堆栈/SQL 片段/类名只进 error 日志。
     * 手法：stub 抛带敏感细节的 RuntimeException，断言响应
     * 不含细节原文（信息泄漏防线，GlobalExceptionHandler 契约）。
     */
    @Test
    void unexpectedExceptionHidesInternalDetails() throws Exception {
        when(hammerFallService.hammerLot(500L))
                .thenThrow(new RuntimeException("SQL syntax error near gavel_secret_table"));

        mockMvc.perform(post("/api/hammer/lots/{lotId}", 500L))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(500))
                .andExpect(jsonPath("$.message").value("系统繁忙，请稍后重试"))
                .andExpect(jsonPath("$.data").doesNotExist());
    }
}