package com.example.gavel.controller;

import com.example.gavel.bid.BidService;
import com.example.gavel.common.GlobalExceptionHandler;
import com.example.gavel.common.RedisKeyConstants;
import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.TestKeyLedger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 【文章 27-16】【复杂】BidController 镜像测试：冻结 API 契约的请求/响应形状。
 *
 * <p>验证什么：
 * <ol>
 *   <li>成功契约：POST /api/lots/{lotId}/bids + gavelUserId attribute →
 *       HTTP 200 + Result.code=200 + data=BidReceipt 五字段，绝无 randomCode；</li>
 *   <li>身份解析：attribute 缺失→401、String 形态兼容、非法 String→401
 *       （认证失败是预期业务分支，绝不 NPE 走兜底 500）；</li>
 *   <li>@Valid 请求体校验：amount 缺失/为零→400（全局处理器翻译）；</li>
 *   <li>业务码透传：拍品不存在→4001（HTTP 仍 200，成败由 Result.code 表达）。</li>
 * </ol>
 *
 * <p>测试形态：standalone MockMvc（new BidController(bidService) +
 * setControllerAdvice(GlobalExceptionHandler)）——只测控制器薄层契约，
 * 服务层规则由 BidServiceTest 全覆盖，不起完整 MVC 容器省时且边界清晰。
 *
 * <p>隔离纪律：与 BidServiceTest 同款——不加 @Transactional（真实出价链路
 * 含 Redis 写与独立事务）、唯一 id 用本类独占 1_400_000_000 基址段 +
 * AtomicLong 递增（旧 nanoTime%1e6 模每 1ms 回绕，与 BidServiceTest 同插
 * lot 表可撞主键，去模 + 段基址互异才是真唯一）、业务键登记 TestKeyLedger、
 * @AfterAll 先 DELETE 本类 DB 行再 UNLINK 登记键。PER_CLASS 生命周期。
 *
 * <p>【复杂】复杂点：①id 段唯一化硬化（run3 flaky 修复）——本类独占
 * 1_400_000_000 基址段 + AtomicLong 递增步长 16（与 BidServiceTest 1.3e9
 * 段互不重叠），旧 nanoTime%1e6 模每 1ms 回绕与 BidServiceTest 同插 lot
 * 表可撞主键，去模 + 段基址互异才是真唯一；②真实出价链路——standalone
 * MockMvc + 真实 BidService（含 Redis 写与独立事务），不加 @Transactional
 * （测试回滚会掩盖真实写入，Redis 不受 Spring 事务回滚管辖）；③双重
 * 清场——@AfterAll 先 DELETE 本类 DB 行（bid_record→lot）再 UNLINK
 * TestKeyLedger 登记业务键，DB 与 Redis 双命名空间绝不越界；④randomCode
 * 双保险防泄露——响应体全文断言不含 randomCode + jsonPath doesNotExist
 * （另一重是 BidReceiptTest 类型设计断言）。读者需注意：HTTP 统一 200、
 * 成败由 Result.code 表达（401/400/4001 都是业务码非 HTTP 状态码）；
 * standalone MockMvc 必须显式 setControllerAdvice 否则异常不被翻译。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：BidController 冻结 API 契约的请求/响应形状——
 *       成功契约（POST /api/lots/{lotId}/bids + gavelUserId attribute →
 *       HTTP 200 + Result.code=200 + data=BidReceipt 五字段，绝无
 *       randomCode）、身份解析（attribute 缺失→401、String 形态兼容、
 *       非法 String→401，认证失败是预期业务分支绝不 NPE 走兜底 500）、
 *       @Valid 请求体校验（amount 缺失/为零→400）、业务码透传（拍品
 *       不存在→4001，HTTP 仍 200）。对应"HTTP 统一 200、成败由业务码
 *       表达"的平台冻结契约与控制器薄层职责。</li>
 *   <li><b>②怎么测</b>：standalone MockMvc（new BidController(bidService)
 *       + setControllerAdvice(GlobalExceptionHandler)）只测控制器薄层
 *       契约，服务层规则由 BidServiceTest 全覆盖，不起完整 MVC 容器
 *       省时且边界清晰；真实 Redis + H2（真实出价链路含 Redis 写与
 *       独立事务，不加 @Transactional）；唯一 id 本类独占 1.4e9 基址段
 *       + AtomicLong 递增步长 16；业务键登记 TestKeyLedger（RATE/bid、
 *       BID_DEDUP、LOCK、BID_RANK、BID_HISTORY、RANDOM_CODE、
 *       SEMAPHORE_PADDLE 七键）；@AfterAll 先 DELETE 本类 DB 行
 *       （bid_record→lot）再 UNLINK 登记键，PER_CLASS。jsonPath 断言
 *       字段形状 + content().string(not(containsString("randomCode")))
 *       全文双保险。超时预算继承基类 30s。</li>
 *   <li><b>③为什么可以这样测</b>：standalone MockMvc 只测控制器薄层
 *       （路径映射/参数绑定/Result 外壳/异常收口），服务层规则归
 *       BidServiceTest，分工清晰不越界；不加 @Transactional 是因为真实
 *       出价链路含 Redis 写与独立事务，测试回滚会掩盖真实写入（Redis
 *       不受 Spring 事务回滚管辖）；id 段唯一化是跨类键碰撞硬化（去模
 *       无回绕 + 段基址互异，同 JVM 全量跑不撞种子/他类主键与键），
 *       run3 flaky 实测修复；双重清场（DB 行 DELETE + 键 UNLINK）是
 *       H2 + Redis 双命名空间的共享库纪律，绝不越界；randomCode 双保险
 *       （全文不含 + jsonPath doesNotExist）钉死"防遍历短码绝不进响应"，
 *       另一重 BidReceiptTest 类型设计断言（类型根本没有 randomCode
 *       字段）；HTTP 统一 200 成败由 Result.code 表达是平台冻结契约，
 *       401/400/4001 都是业务码。</li>
 * </ul>
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BidControllerTest extends AbstractEmbeddedRedisTest {

    private final JdbcTemplate jdbc;

    /** 业务键登记清单：本类出价链路可能写入的全部业务键 */
    private final TestKeyLedger ledger;

    /** standalone MockMvc：控制器 + 全局异常翻译器（与生产同一翻译契约） */
    private final MockMvc mockMvc;

    /** 本类创建的拍品 id：@AfterAll 逐个 DELETE 流水与拍品行 */
    private final List<Long> createdLotIds = new ArrayList<>();

    /** 唯一 id 基址 + 序号（步长 16）：本类独占 1.4e9 段（与 BidServiceTest
     *  1.3e9 段互不重叠），去模无回绕——同 JVM 全量跑不撞种子/他类主键与键 */
    private final long idBase = 1_400_000_000L;
    private final AtomicLong idSeq = new AtomicLong();

    /** 【文章 27-16】构造器注入：显式 @Autowired；MockMvc 在构造期组装 */
    @Autowired
    BidControllerTest(BidService bidService, JdbcTemplate jdbc, StringRedisTemplate stringRedisTemplate) {
        this.jdbc = jdbc;
        this.ledger = new TestKeyLedger(stringRedisTemplate);
        this.mockMvc = MockMvcBuilders.standaloneSetup(new BidController(bidService))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    private long nextId() {
        return idBase + idSeq.incrementAndGet() * 16;
    }

    /** 显式插入测试拍品（当前价 1000.00，status/时间走 DB 默认） */
    private long freshLot() {
        long lotId = nextId();
        jdbc.update("INSERT INTO lot (id, session_id, category_id, title, start_price, current_price) "
                + "VALUES (?, ?, 1, '控制器测试拍品', 1000.00, 1000.00)", lotId, lotId);
        createdLotIds.add(lotId);
        return lotId;
    }

    /** 登记出价链路全部潜在业务键（与 BidServiceTest 同一清单纪律） */
    private void registerKeys(long lotId, long userId) {
        ledger.registerAll(List.of(
                RedisKeyConstants.RATE + "bid:" + userId,
                RedisKeyConstants.BID_DEDUP + lotId + ":" + userId,
                RedisKeyConstants.LOCK + "lot:" + lotId,
                RedisKeyConstants.BID_RANK + lotId,
                RedisKeyConstants.BID_HISTORY + lotId,
                RedisKeyConstants.RANDOM_CODE + lotId,
                RedisKeyConstants.SEMAPHORE_PADDLE + lotId));
    }

    /**
     * 【文章 27-16】成功契约全形状：HTTP 200 + code=200 + data 五字段白名单。
     * 响应体全文断言不含 randomCode——防遍历短码绝不进响应（双保险之一，
     * 另一重是 BidReceiptTest 的类型设计断言）。
     */
    @Test
    void bidSuccessReturnsResult200WithoutRandomCode() throws Exception {
        long lotId = freshLot();
        long userId = lotId;
        registerKeys(lotId, userId);

        mockMvc.perform(post("/api/lots/{lotId}/bids", lotId)
                        .requestAttr("gavelUserId", userId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":2000.00}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.bidId").isNumber())
                .andExpect(jsonPath("$.data.lotId").value(lotId))
                .andExpect(jsonPath("$.data.userId").value(userId))
                .andExpect(jsonPath("$.data.amount").value(2000.00))
                .andExpect(jsonPath("$.data.at").isNumber())
                .andExpect(jsonPath("$.data.randomCode").doesNotExist())
                .andExpect(content().string(not(containsString("randomCode"))));
    }

    /**
     * 【文章 27-16】身份缺失 401：无 gavelUserId attribute（M4 拦截器未注入）
     * 按未登录拒绝——可读业务码，而非 NPE 兜底 500。
     */
    @Test
    void missingUserIdAttributeReturns401() throws Exception {
        long lotId = freshLot();
        registerKeys(lotId, lotId);

        mockMvc.perform(post("/api/lots/{lotId}/bids", lotId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":2000.00}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(401))
                .andExpect(jsonPath("$.message").value(containsString("未登录")));
    }

    /**
     * 【文章 27-16】String 形态兼容：上游以字符串注入 gavelUserId 时
     * Long.parseLong 兜底转换成功，出价正常（拦截器实现差异的兼容契约）。
     */
    @Test
    void stringUserIdAttributeIsCompatible() throws Exception {
        long lotId = freshLot();
        long userId = lotId;
        registerKeys(lotId, userId);

        mockMvc.perform(post("/api/lots/{lotId}/bids", lotId)
                        .requestAttr("gavelUserId", String.valueOf(userId))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":2000.00}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.userId").value(userId));
    }

    /**
     * 【文章 27-16】非法 String 身份 401：parseLong 失败统一按未登录处理，
     * 不透出 NumberFormatException 内部细节。
     */
    @Test
    void invalidStringUserIdReturns401() throws Exception {
        long lotId = freshLot();
        registerKeys(lotId, lotId);

        mockMvc.perform(post("/api/lots/{lotId}/bids", lotId)
                        .requestAttr("gavelUserId", "not-a-number")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":2000.00}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(401));
    }

    /**
     * 【文章 27-16】@Valid 缺 amount→400：MethodArgumentNotValidException
     * 由全局处理器翻译成"参数校验失败: amount: 出价金额不能为空"。
     */
    @Test
    void nullAmountReturns400() throws Exception {
        long lotId = freshLot();
        long userId = lotId;
        registerKeys(lotId, userId);

        mockMvc.perform(post("/api/lots/{lotId}/bids", lotId)
                        .requestAttr("gavelUserId", userId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"randomCode\":\"GV900001\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value(containsString("参数校验失败")));
    }

    /**
     * 【文章 27-16】@Valid 零金额→400：@DecimalMin("0.01") 拦截，
     * 校验先于方法体执行——不进服务层、不消耗任何 Redis 额度。
     */
    @Test
    void zeroAmountReturns400() throws Exception {
        long lotId = freshLot();
        long userId = lotId;
        registerKeys(lotId, userId);

        mockMvc.perform(post("/api/lots/{lotId}/bids", lotId)
                        .requestAttr("gavelUserId", userId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":0}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(400));
    }

    /**
     * 【文章 27-16】业务码透传 4001：拍品不存在时 HTTP 仍 200、
     * Result.code=4001——"HTTP 统一 200、成败由业务码表达"的冻结契约。
     */
    @Test
    void missingLotReturns4001() throws Exception {
        long userId = nextId();
        ledger.register(RedisKeyConstants.RATE + "bid:" + userId);

        mockMvc.perform(post("/api/lots/{lotId}/bids", 999_999_999L)
                        .requestAttr("gavelUserId", userId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":2000.00}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(4001));
    }

    /** 【文章 27-16】类级清场：DELETE 本类 DB 行 + UNLINK 登记键，绝不越界 */
    @AfterAll
    void cleanup() {
        for (Long lotId : createdLotIds) {
            jdbc.update("DELETE FROM bid_record WHERE lot_id = ?", lotId);
            jdbc.update("DELETE FROM lot WHERE id = ?", lotId);
        }
        ledger.unlinkRegistered();
    }
}