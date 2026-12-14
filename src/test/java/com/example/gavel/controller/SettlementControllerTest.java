package com.example.gavel.controller;

import com.example.gavel.common.RedisKeyConstants;
import com.example.gavel.entity.DealOrder;
import com.example.gavel.entity.GavelUser;
import com.example.gavel.entity.Lot;
import com.example.gavel.repository.DealOrderRepository;
import com.example.gavel.repository.LotRepository;
import com.example.gavel.repository.UserRepository;
import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.TestKeyCleanup;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 【文章 27-16】【复杂】SettlementController 镜像测试：HTTP 全链路契约实证。
 *
 * <p>验证什么：①支付全生命周期走真实 HTTP 链——login 拿 token 头凭证
 * →confirm 组装结算页（VO 白名单出网，无 randomCode/passwordHash）
 * →pay 首次成功 alreadyProcessed=false→同令牌重放 409→刷新结算页
 * 拿新令牌再 pay 幂等命中 true；②门禁契约——confirm/pay 无 token 都
 * 回 Result.code=401（HTTP 恒 200）；③@Valid 格式层——缺 orderId/
 * orderToken 回 400"参数校验失败: ..."（与业务层 409 区分）；
 * ④业务码出网——订单不存在 404、越权 403、无效令牌 409；
 * ⑤logout 闭环——销证后同一令牌 confirm 回 401"登录已过期"。
 *
 * <p>与 SettlementServiceTest 的分工：服务层测试直接装配 UserContext
 * 实证编排与防线细节；本类走完整 MVC 链（拦截器→参数绑定→控制器
 * →服务→全局异常翻译→Jackson 出网），实证的是<b>契约</b>——路径、
 * 头名、JSON 字段名、码值，前端/M5 冒烟按此对接。
 *
 * <p>清理纪律：HTTP login 发的令牌（gavel:token:*）与 confirm 签发的
 * 支付令牌键（gavel:order:token:*）都入实例追踪列表，@AfterEach 批量
 * DEL；订单夹具 @AfterEach DELETE 恢复 H2 基线（共享内存库，残留会
 * 污染其他测试类）。UserContext 无需测试清理——MockMvc 同线程执行，
 * afterCompletion 已在每次 perform 内 remove（TokenInterceptorTest 实证）。
 * ★不用 @Transactional（异步池线程读不到测试事务未提交的夹具）。
 *
 * <p>语法机制：JsonPath.read 从响应体取 $.data.token/$.data.orderToken
 * （jsonPath 匹配器只能断言存在性，取回值要 JsonPath）；ResultActions
 * 返回型辅助方法让调用方自定义 andExpect 链；pay 请求体手拼 JSON
 * （两个字段，无需 ObjectMapper 装配）。测试构造器显式 @Autowired。
 *
 * <p>【复杂】复杂点：①支付全生命周期编排——login 拿 token→confirm
 * 组装结算页 VO 白名单→pay 首次成功 alreadyProcessed=false→同令牌
 * 重放 409→刷新结算页拿新令牌再 pay 幂等命中 true，两种"重复请求"
 * 语义（409 拒绝 vs 幂等成功）在一条链路里先后实证；②异步编排+
 * 事务约束——★不用 @Transactional（服务层 pay 走异步池线程，测试
 * 包事务会让异步线程读不到未提交的订单夹具）；③完整 MVC 链契约
 * （拦截器→参数绑定→控制器→服务→全局异常翻译→Jackson 出网，
 * 实证的是契约——路径/头名/JSON 字段名/码值，与 SettlementServiceTest
 * 服务层直接装配 UserContext 实证编排分工）；④特殊清场——login 令牌
 * （gavel:token:*）与支付令牌键（gavel:order:token:*）入实例追踪列表
 * @AfterEach 批量 DEL，订单夹具 DELETE 恢复 H2 基线，UserContext 由
 * MVC 链 afterCompletion 自清（MockMvc 同线程）；⑤门禁顺序——拦截器
 * 在参数绑定之前执行，401 优先于 400。读者需注意：jsonPath 匹配器
 * 只能断言存在性取回值要 JsonPath.read；敏感字段从结构上不出网
 * （响应体原文级 doesNotContain randomCode/passwordHash/$2a$ BCrypt 摘要）。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：SettlementController HTTP 全链路契约实证——
 *       ①支付全生命周期走真实 HTTP 链（login 拿 token 头凭证→confirm
 *       组装结算页 VO 白名单出网无 randomCode/passwordHash→pay 首次
 *       成功 alreadyProcessed=false→同令牌重放 409→刷新结算页拿新
 *       令牌再 pay 幂等命中 true）；②门禁契约（confirm/pay 无 token
 *       都回 Result.code=401，HTTP 恒 200）；③@Valid 格式层（缺
 *       orderId/orderToken 回 400"参数校验失败"与业务层 409 区分）；
 *       ④业务码出网（订单不存在 404、越权 403、无效令牌 409）；
 *       ⑤logout 闭环（销证后同一令牌 confirm 回 401"登录已过期"）。
 *       对应结算支付全生命周期与平台冻结 HTTP 契约。</li>
 *   <li><b>②怎么测</b>：@AutoConfigureMockMvc 完整 MVC 链（拦截器→
 *       参数绑定→控制器→服务→全局异常翻译→Jackson 出网）；真实
 *       Redis + H2（订单夹具 insertOrder，orderNo="TM4"+UUID 前 20 位
 *       23≤32 UNIQUE 不撞号）；JsonPath.read 取 $.data.token/
 *       $.data.orderToken（jsonPath 匹配器只能断言存在性取回值要
 *       JsonPath）；ResultActions 返回型辅助方法让调用方自定义
 *       andExpect 链；pay 请求体手拼两字段 JSON；★不用 @Transactional
 *       （异步池线程读不到测试事务未提交夹具）；login 令牌与支付令牌
 *       键入实例追踪列表 @AfterEach 批量 DEL、订单夹具 @AfterEach
 *       DELETE 恢复 H2 基线；UserContext 由 MVC 链 afterCompletion 自清
 *       （MockMvc 同线程）。超时预算继承基类 30s。</li>
 *   <li><b>③为什么可以这样测</b>：与 SettlementServiceTest 分工清晰——
 *       服务层测试直接装配 UserContext 实证编排与防线细节，本类走
 *       完整 MVC 链实证契约（路径/头名/JSON 字段名/码值，前端/M5
 *       冒烟按此对接），不越界；★不用 @Transactional 是因为异步编排——
 *       服务层 pay 走异步池线程，测试包事务会让异步线程读不到未提交
 *       的订单夹具（这是异步编排对测试装配的硬约束非随意选择）；两种
 *       "重复请求"语义（同令牌重放 409 凭证层拒绝 vs 新令牌再 pay 幂等
 *       成功 true 状态门禁）在一条链路里先后实证，是支付幂等设计的
 *       行为级证明；敏感字段从结构上不出网（VO 白名单 + 响应体原文级
 *       doesNotContain randomCode/passwordHash/$2a$ BCrypt 摘要）非仅
 *       字段置 null；拦截器在参数绑定之前执行（401 优先于 400，未登录
 *       者连格式错误提示都拿不到）是门禁顺序实证；UserContext 无需
 *       测试清理（MockMvc 同线程执行 afterCompletion 已在每次 perform
 *       内 remove，TokenInterceptorTest 实证），清场只处理令牌键与订单
 *       夹具；logout 销证立即生效（DEL 撤销不是等 TTL 自然过期）。</li>
 * </ul>
 */
@AutoConfigureMockMvc
class SettlementControllerTest extends AbstractEmbeddedRedisTest {

    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    /** HTTP login 发的令牌：@AfterEach 拼 TOKEN 前缀显式删 */
    private final List<String> issuedLoginTokens = new ArrayList<>();

    /** confirm 签发的支付令牌键全名：@AfterEach 批量 DEL（pay 消费后删空键幂等无害） */
    private final List<String> issuedOrderTokenKeys = new ArrayList<>();

    /** 本测试造的订单主键：@AfterEach DELETE 恢复 H2 基线 */
    private final List<Long> createdOrderIds = new ArrayList<>();

    private final MockMvc mockMvc;
    private final DealOrderRepository dealOrderRepository;
    private final LotRepository lotRepository;
    private final UserRepository userRepository;
    private final StringRedisTemplate stringRedisTemplate;
    private final JdbcTemplate jdbcTemplate;

    /** 【文章 27-16】构造器注入：@Autowired 显式标注，@Qualifier 消歧字符串模板 */
    @Autowired
    SettlementControllerTest(MockMvc mockMvc,
                             DealOrderRepository dealOrderRepository,
                             LotRepository lotRepository,
                             UserRepository userRepository,
                             @Qualifier("stringRedisTemplate") StringRedisTemplate stringRedisTemplate,
                             JdbcTemplate jdbcTemplate) {
        this.mockMvc = mockMvc;
        this.dealOrderRepository = dealOrderRepository;
        this.lotRepository = lotRepository;
        this.userRepository = userRepository;
        this.stringRedisTemplate = stringRedisTemplate;
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * 【文章 27-16】支付全生命周期（HTTP 全链路）：登录→结算→支付→重放→刷新→幂等。
     *
     * <p>业务作用：前端真实操作序列的端到端契约。逐段断言：
     * ①login 回 200+非空 token（冻结契约）；②confirm 回 VO 白名单字段
     * （lotTitle 经种子拍品比对），响应体原文不含 randomCode/passwordHash/
     * BCrypt 摘要——敏感字段从结构上不出网；③首次 pay：code=200、
     * status=PAID、alreadyProcessed=false（本次真正推进）；④同令牌重放：
     * code=409（凭证已消费）；⑤刷新结算页拿新令牌（≠旧令牌）再 pay：
     * alreadyProcessed=true（幂等命中，订单此前已 PAID）。
     * 终态 DB 权威值 PAID。两种"重复请求"语义（409 拒绝 vs 幂等成功）
     * 在一条链路里先后实证。
     */
    @Test
    void fullPaymentLifecycleOverHttp() throws Exception {
        GavelUser buyer = userRepository.findByUsername("bidder_a").orElseThrow();
        Lot lot = lotRepository.findById(1L).orElseThrow();
        long orderId = insertOrder(lot.getId(), buyer.getId());
        String loginToken = loginViaHttp("bidder_a");

        // ②结算页：VO 白名单 + 敏感字段不出网（响应体原文级断言）
        MvcResult confirm = mockMvc.perform(get("/api/settlement/confirm/" + orderId)
                        .header("token", loginToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.orderId").value(orderId))
                .andExpect(jsonPath("$.data.lotTitle").value(lot.getTitle()))
                .andExpect(jsonPath("$.data.status").value("UNPAID"))
                .andExpect(jsonPath("$.data.buyerNickname").value(buyer.getNickname()))
                .andExpect(jsonPath("$.data.orderToken").isNotEmpty())
                .andReturn();
        String body = confirm.getResponse().getContentAsString();
        assertThat(body).doesNotContain("randomCode").doesNotContain("passwordHash").doesNotContain("$2a$");
        String orderToken = JsonPath.read(body, "$.data.orderToken");
        issuedOrderTokenKeys.add(RedisKeyConstants.ORDER_TOKEN + buyer.getId() + ":" + orderToken);

        // ③首次支付：本次真正推进 UNPAID→PAID
        payViaHttp(loginToken, orderId, orderToken)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.orderId").value(orderId))
                .andExpect(jsonPath("$.data.status").value("PAID"))
                .andExpect(jsonPath("$.data.alreadyProcessed").value(false))
                .andExpect(jsonPath("$.data.message").value("支付成功"));

        // ④同令牌重放：凭证层 409 拒绝（不是幂等成功）
        payViaHttp(loginToken, orderId, orderToken)
                .andExpect(jsonPath("$.code").value(409))
                .andExpect(jsonPath("$.message").value("支付令牌无效或已使用，请刷新结算页"));

        // ⑤刷新结算页→新令牌→再支付：状态门禁幂等命中 true
        MvcResult refresh = mockMvc.perform(get("/api/settlement/confirm/" + orderId)
                        .header("token", loginToken))
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.status").value("PAID"))
                .andReturn();
        String newToken = JsonPath.read(refresh.getResponse().getContentAsString(), "$.data.orderToken");
        issuedOrderTokenKeys.add(RedisKeyConstants.ORDER_TOKEN + buyer.getId() + ":" + newToken);
        assertThat(newToken).isNotEqualTo(orderToken);
        payViaHttp(loginToken, orderId, newToken)
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.status").value("PAID"))
                .andExpect(jsonPath("$.data.alreadyProcessed").value(true))
                .andExpect(jsonPath("$.data.message").value("订单已支付，无需重复操作"));

        assertThat(dealOrderRepository.findById(orderId).orElseThrow().getStatus()).isEqualTo("PAID");
    }

    /**
     * 【文章 27-16】confirm 无 token：拦截器 401 出网（HTTP 恒 200 契约）。
     */
    @Test
    void confirmWithoutTokenRejected() throws Exception {
        mockMvc.perform(get("/api/settlement/confirm/1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(401))
                .andExpect(jsonPath("$.message").value("未登录或令牌缺失"))
                .andExpect(jsonPath("$.data").doesNotExist());
    }

    /**
     * 【文章 27-16】pay 无 token：写操作同样被门禁拦在控制器之前。
     *
     * <p>业务作用：body 格式完全合法也先过身份闸——拦截器在参数绑定
     * 之前执行，401 优先于 400（未登录者连格式错误提示都拿不到）。
     */
    @Test
    void payWithoutTokenRejected() throws Exception {
        mockMvc.perform(post("/api/settlement/pay")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"orderId\":1,\"orderToken\":\"any-token\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(401));
    }

    /**
     * 【文章 27-16】@Valid 格式层：缺 orderId/orderToken 回 400 参数校验失败。
     *
     * <p>业务作用：格式错误（填错了）与业务拒绝（被拒了）码值分离——
     * 400 来自 GlobalExceptionHandler 对 MethodArgumentNotValidException
     * 的翻译，文案带字段名清单供表单标红。已登录（token 有效）才走到
     * 参数绑定层，三种缺字段形态逐一实证。
     */
    @Test
    void payMissingFieldsRejected() throws Exception {
        String loginToken = loginViaHttp("bidder_a");

        mockMvc.perform(post("/api/settlement/pay")
                        .header("token", loginToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.startsWith("参数校验失败")));
        mockMvc.perform(post("/api/settlement/pay")
                        .header("token", loginToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"orderId\":1}"))
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("orderToken")));
        mockMvc.perform(post("/api/settlement/pay")
                        .header("token", loginToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"orderToken\":\"x\"}"))
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("orderId")));
    }

    /**
     * 【文章 27-16】订单不存在：404 业务码经异步编排归一化后出网。
     */
    @Test
    void confirmUnknownOrderOverHttp() throws Exception {
        String loginToken = loginViaHttp("bidder_a");
        mockMvc.perform(get("/api/settlement/confirm/999999").header("token", loginToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(404))
                .andExpect(jsonPath("$.message").value("订单不存在"));
    }

    /**
     * 【文章 27-16】越权 confirm：他人订单 403（归属校验经 HTTP 出网）。
     */
    @Test
    void confirmOtherUsersOrderOverHttp() throws Exception {
        GavelUser owner = userRepository.findByUsername("bidder_b").orElseThrow();
        long orderId = insertOrder(1L, owner.getId());
        String loginToken = loginViaHttp("bidder_a");

        mockMvc.perform(get("/api/settlement/confirm/" + orderId).header("token", loginToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(403))
                .andExpect(jsonPath("$.message").value("无权操作他人订单"));
    }

    /**
     * 【文章 27-16】无效令牌 pay：409 出网，订单状态不被触碰。
     */
    @Test
    void payInvalidTokenOverHttp() throws Exception {
        GavelUser buyer = userRepository.findByUsername("bidder_a").orElseThrow();
        long orderId = insertOrder(1L, buyer.getId());
        String loginToken = loginViaHttp("bidder_a");

        payViaHttp(loginToken, orderId, UUID.randomUUID().toString())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(409))
                .andExpect(jsonPath("$.message").value("支付令牌无效或已使用，请刷新结算页"));
        assertThat(dealOrderRepository.findById(orderId).orElseThrow().getStatus()).isEqualTo("UNPAID");
    }

    /**
     * 【文章 27-16】logout 闭环：销证后同一令牌 confirm 回 401"登录已过期"。
     *
     * <p>业务作用：冻结契约 POST /api/auth/logout（头 token）→DEL 撤销
     * 立即生效——退出前 confirm 过闸（订单不存在 404 证明进了服务层），
     * 退出后同一令牌被拦截器拒绝。撤销不是等 TTL 自然过期。
     */
    @Test
    void logoutRevokesSettlementAccess() throws Exception {
        String loginToken = loginViaHttp("bidder_c");

        mockMvc.perform(get("/api/settlement/confirm/999999").header("token", loginToken))
                .andExpect(jsonPath("$.code").value(404));
        mockMvc.perform(post("/api/auth/logout").header("token", loginToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));
        assertThat(stringRedisTemplate.hasKey(RedisKeyConstants.TOKEN + loginToken)).isFalse();
        mockMvc.perform(get("/api/settlement/confirm/999999").header("token", loginToken))
                .andExpect(jsonPath("$.code").value(401))
                .andExpect(jsonPath("$.message").value("登录已过期，请重新登录"));
    }

    // ==================== 辅助与清理 ====================

    /**
     * 【文章 27-16】HTTP 登录辅助：冻结契约 POST /api/auth/login
     * body {"username","password"}→code=200+data.token 非空。
     * JsonPath 取回令牌并登记清理（业务前缀键显式删纪律）。
     */
    private String loginViaHttp(String username) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"123456\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.token").isNotEmpty())
                .andReturn();
        String token = JsonPath.read(result.getResponse().getContentAsString(), "$.data.token");
        issuedLoginTokens.add(token);
        return token;
    }

    /**
     * 【文章 27-16】pay 请求辅助：返回 ResultActions 让调用方自定义断言链
     * （成功/重放/无效令牌各测的期望不同）。body 手拼两字段 JSON。
     */
    private ResultActions payViaHttp(String loginToken, long orderId, String orderToken) throws Exception {
        return mockMvc.perform(post("/api/settlement/pay")
                .header("token", loginToken)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"orderId\":" + orderId + ",\"orderToken\":\"" + orderToken + "\"}"));
    }

    /**
     * 【文章 27-16】订单夹具（UNPAID 走 DB 默认）：与 SettlementServiceTest
     * 同一纪律——orderNo="TM4"+UUID 前 20 位（23≤32 UNIQUE 不撞号），
     * 主键入追踪列表 @AfterEach DELETE。
     */
    private long insertOrder(long lotId, long userId) {
        DealOrder order = new DealOrder();
        order.setOrderNo("TM4" + UUID.randomUUID().toString().replace("-", "").substring(0, 20));
        order.setLotId(lotId);
        order.setUserId(userId);
        order.setAmount(new BigDecimal("8000.00"));
        order.setPayDeadline(LocalDateTime.now().plusMinutes(30));
        long id = dealOrderRepository.insert(order);
        createdOrderIds.add(id);
        return id;
    }

    /**
     * 【文章 27-16】每测清场（测试失败也执行）：订单夹具 DELETE 恢复
     * H2 基线；login 令牌键与支付令牌键合并批量 DEL（一次往返）。
     * UserContext 由 MVC 链 afterCompletion 自清，无需测试介入。
     */
    @AfterEach
    void cleanFixtures() {
        for (Long id : createdOrderIds) {
            jdbcTemplate.update("DELETE FROM deal_order WHERE id = ?", id);
        }
        createdOrderIds.clear();
        List<String> keys = new ArrayList<>(issuedOrderTokenKeys);
        for (String token : issuedLoginTokens) {
            keys.add(RedisKeyConstants.TOKEN + token);
        }
        if (!keys.isEmpty()) {
            stringRedisTemplate.delete(keys);
        }
        issuedLoginTokens.clear();
        issuedOrderTokenKeys.clear();
    }

    /** 【文章 27-16】类级兜底：CLEANUP 扫测试前缀（业务前缀键已由 @AfterEach 清） */
    @AfterAll
    static void cleanupKeys() {
        CLEANUP.cleanup();
    }
}