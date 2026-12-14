package com.example.gavel.settlement;

import com.example.gavel.auth.UserContext;
import com.example.gavel.common.BusinessException;
import com.example.gavel.common.RedisKeyConstants;
import com.example.gavel.common.TtlConstants;
import com.example.gavel.entity.DealOrder;
import com.example.gavel.entity.GavelUser;
import com.example.gavel.entity.Lot;
import com.example.gavel.repository.DealOrderRepository;
import com.example.gavel.repository.LotRepository;
import com.example.gavel.repository.UserRepository;
import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.TestKeyCleanup;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 【文章 27-16】【复杂】SettlementService 镜像测试：异步编排组装 + 支付幂等闭环全分支实证。
 *
 * <p>验证什么：①confirmSettlement 三源并行编排的成功路径——VO 字段逐一
 * 对齐订单/拍品/买家，ORDER_TOKEN 键值=令牌本身、TTL≈30 分钟；②编排的
 * 异常归一化路径——订单不存在/拍品不存在都保 404 业务码穿过
 * CompletionException 解包（包一层 RuntimeException 会丢码变 500，
 * 这里以码值断言实证归一化正确）；③未登录 401 门禁在请求线程生效；
 * ④归属校验 403；⑤payOrder 四层防线——令牌原子消费（键消失）、
 * DB 状态推进 PAID、同令牌重放 409、新令牌付已 PAID 幂等 true、
 * CLOSED 409、未知状态 409 防御分支、无效/空白令牌拒绝；
 * ⑥"消费先于存在性/归属校验"——失败路径令牌也已作废（防试探重放）。
 *
 * <p>清理纪律：订单夹具走 H2 共享内存库（同 JVM 多上下文可见），
 * 必须每个测试后立即 DELETE 恢复基线——实例级追踪列表 + @AfterEach
 * 显式删（JUnit 保证测试失败也执行 @AfterEach）；令牌键走冻结前缀
 * gavel:order:token:*（TestKeyCleanup 只扫测试前缀），同列表追踪显式删；
 * UserContext 每测必 remove（防 ThreadLocal 残留串到下一个测试）。
 * ★不用 @Transactional：supplyAsync 的池线程读不到测试事务未提交的
 * 夹具数据（事务绑定测试线程的连接），回滚式清理会让异步查询全部 404。
 *
 * <p>语法机制：UserContext.set(种子用户) 模拟拦截器校验通过后的动作
 * （服务层测试不经过 HTTP，门禁输入由测试直接装配）；夹具经冻结仓储
 * insert 造单（返回生成主键，不硬编码 id），非 UNPAID 状态用
 * updateStatus 推进（insert 不写 status，DB 默认 UNPAID）；
 * orderNo="TM4"+UUID 前 20 位（23 字符≤VARCHAR(32)，UNIQUE 不撞号）；
 * deal_order 无外键约束（schema 冻结），lotId=999999 夹具合法——
 * 专供"拍品不存在"分支。测试构造器显式 @Autowired（平台纪律）。
 *
 * <p>【复杂】复杂点：①异步编排——supplyAsync 三源并行/thenApplyAsync
 * 依赖扇出/allOf 汇聚，失败经 CompletionException 包装后解包归一化
 * 保业务码（包一层 RuntimeException 会丢码变 500，码值断言即防回归）；
 * ②事务约束——★不用 @Transactional：池线程读不到测试事务未提交的
 * 夹具（事务绑定测试线程连接），回滚式清理会让异步查询全部 404，
 * 故用 @AfterEach 显式 DELETE（JUnit 保证测试失败也执行）；③门禁必须
 * 在请求线程（ThreadLocal 不跨池线程，放异步任务里拿 null 误判）；
 * ④消费先于存在性/归属校验（失败也烧令牌防试探重放）+userId 命名
 * 空间隔离（截获令牌串也消费不了）。读者需注意：H2 共享内存库跨
 * 测试类存活，夹具不清会污染他类「0 订单」前提；UserContext 每测
 * 必 remove 防 ThreadLocal 串身份。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：结算页三源并行编排（VO 全字段对齐+ORDER_TOKEN
 *       键值/TTL≈30min）、异常归一化保 404、门禁 401/归属 403、
 *       payOrder 四层防线（令牌原子消费/DB 推进 PAID/同令牌重放 409/
 *       新令牌付已 PAID 幂等 true）、CLOSED/未知状态 409、消费先行
 *       与命名空间隔离。</li>
 *   <li><b>②怎么测</b>：继承基类获完整容器+真实内嵌 Redis+H2 共享库
 *       （timeout=30s 基类继承）；UserContext.set 模拟拦截器动作（服务层
 *       测试不走 HTTP）；夹具经冻结仓储 insert 造单（生成主键不硬编码，
 *       orderNo="TM4"+UUID 前 20 位不撞 UNIQUE）；三处观察点对齐（VO/
 *       DB 状态/Redis 键）才算闭环；实例级追踪列表+@AfterEach 清场
 *       （DELETE 夹具/DEL 令牌键/UserContext.remove）。</li>
 *   <li><b>③为什么可以这样测</b>：两种幂等语义必须分开实证——同令牌
 *       重放是凭证层 409（防重放），新令牌付已 PAID 是状态层幂等成功
 *       （正常 UI 路径不能吓用户），混为一谈会丢防线；TTL 窗口 (1700,
 *       1800] 上界钉死契约下界容忍耗时；异步异常归一化用码值断言而非
 *       异常类型（CompletionException 包装是框架行为，业务码才是契约）；
 *       不用 @Transactional 是异步可见性约束下的必然选择，@AfterEach
 *       显式清场同样保证基线恢复且失败也执行。</li>
 * </ul>
 */
class SettlementServiceTest extends AbstractEmbeddedRedisTest {

    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    /** 本测试造的订单主键：@AfterEach 逐一 DELETE 恢复 H2 基线 */
    private final List<Long> createdOrderIds = new ArrayList<>();

    /** 本测试签发的令牌键全名（含 userId 命名空间）：@AfterEach 批量 DEL */
    private final List<String> issuedTokenKeys = new ArrayList<>();

    private final SettlementService settlementService;
    private final DealOrderRepository dealOrderRepository;
    private final LotRepository lotRepository;
    private final UserRepository userRepository;
    private final StringRedisTemplate stringRedisTemplate;
    private final JdbcTemplate jdbcTemplate;

    /** 【文章 27-16】构造器注入：@Autowired 显式标注，@Qualifier 消歧字符串模板 */
    @Autowired
    SettlementServiceTest(SettlementService settlementService,
                          DealOrderRepository dealOrderRepository,
                          LotRepository lotRepository,
                          UserRepository userRepository,
                          @Qualifier("stringRedisTemplate") StringRedisTemplate stringRedisTemplate,
                          JdbcTemplate jdbcTemplate) {
        this.settlementService = settlementService;
        this.dealOrderRepository = dealOrderRepository;
        this.lotRepository = lotRepository;
        this.userRepository = userRepository;
        this.stringRedisTemplate = stringRedisTemplate;
        this.jdbcTemplate = jdbcTemplate;
    }

    // ==================== confirmSettlement：编排成功路径 ====================

    /**
     * 【文章 27-16】结算页组装全字段 + 令牌键值/TTL：三源并行编排的成功闭环。
     *
     * <p>业务作用：竞得人打开结算页一次拿全数据。断言 VO 每个字段
     * 与夹具/种子对齐（拍品标题描述经仓储查回比对，不硬编码防漂移）；
     * ORDER_TOKEN 键=前缀+userId+":"+token、值=token 本身（COMPARE_AND_DEL
     * 的比对基准）、TTL∈(1700,1800]——SET 带 TTL 一条命令原子写入的证据。
     * 本测试同时实证编排成功路径：orderFuture/buyerFuture 并行、
     * lotFuture 依赖扇出、allOf 汇聚后 join 取值全部正确。
     */
    @Test
    void confirmAssemblesVoAndIssuesTokenWithTtl() {
        GavelUser buyer = loginAs("bidder_a");
        Lot lot = lotRepository.findById(1L).orElseThrow();
        long orderId = insertOrder(lot.getId(), buyer.getId(), "UNPAID");

        SettlementVO vo = confirmAndTrack(orderId, buyer);

        assertThat(vo.getOrderId()).isEqualTo(orderId);
        assertThat(vo.getOrderNo()).startsWith("TM4");
        assertThat(vo.getLotId()).isEqualTo(lot.getId());
        assertThat(vo.getLotTitle()).isEqualTo(lot.getTitle());
        assertThat(vo.getLotDescription()).isEqualTo(lot.getDescription());
        assertThat(vo.getAmount()).isEqualByComparingTo("8000.00");
        assertThat(vo.getStatus()).isEqualTo("UNPAID");
        assertThat(vo.getPayDeadline()).isNotNull();
        assertThat(vo.getBuyerId()).isEqualTo(buyer.getId());
        assertThat(vo.getBuyerNickname()).isEqualTo(buyer.getNickname());
        assertThat(vo.getOrderToken()).isNotBlank();

        String key = tokenKey(buyer.getId(), vo.getOrderToken());
        assertThat(stringRedisTemplate.opsForValue().get(key)).isEqualTo(vo.getOrderToken());
        Long ttl = stringRedisTemplate.getExpire(key, TimeUnit.SECONDS);
        assertThat(ttl).isNotNull().isGreaterThan(1700L).isLessThanOrEqualTo(1800L);
    }

    // ==================== confirmSettlement：门禁与异常归一化 ====================

    /**
     * 【文章 27-16】未登录 confirm：401 门禁在请求线程生效（编排根本不启动）。
     *
     * <p>业务作用：UserContext.get()==null 先拒——身份必须在请求线程
     * 捕获（ThreadLocal 不跨池线程），门禁放异步任务里会拿到 null 误判。
     */
    @Test
    void confirmWithoutLoginRejected() {
        assertThatThrownBy(() -> settlementService.confirmSettlement(1L))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(401);
                    assertThat(e.getMessage()).isEqualTo("未登录或令牌缺失");
                });
    }

    /**
     * 【文章 27-16】订单不存在：orderFuture 失败经 exceptionally 归一化保 404。
     *
     * <p>业务作用：异步编排的异常路径实证——supplyAsync 内 orElseThrow
     * 抛 BusinessException，allOf 以 CompletionException 包装失败，
     * asBusinessException 解包还原原始码值。若归一化把业务异常也包成
     * RuntimeException，这里会得 500 而非 404——码值断言即防回归。
     */
    @Test
    void confirmUnknownOrderRejected() {
        loginAs("bidder_a");
        assertThatThrownBy(() -> settlementService.confirmSettlement(999_999L))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(404);
                    assertThat(e.getMessage()).isEqualTo("订单不存在");
                });
    }

    /**
     * 【文章 27-16】拍品不存在：lotFuture 依赖链失败同样保 404。
     *
     * <p>业务作用：thenApplyAsync 扇出的下游任务失败，异常沿依赖链
     * 传播到 allOf——与独立 supplyAsync 失败走同一归一化收口。
     * 夹具 lotId=999999（deal_order 无外键，脏关联合法可插）。
     */
    @Test
    void confirmUnknownLotRejected() {
        GavelUser buyer = loginAs("bidder_a");
        long orderId = insertOrder(999_999L, buyer.getId(), "UNPAID");
        assertThatThrownBy(() -> settlementService.confirmSettlement(orderId))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(404);
                    assertThat(e.getMessage()).isEqualTo("拍品不存在");
                });
    }

    /**
     * 【文章 27-16】越权 confirm：他人订单 403（Long.equals 数值比较）。
     *
     * <p>业务作用：结算页只给竞得人本人看。bidder_a 登录结算
     * bidder_b 的订单→403。归属校验在汇聚之后（三源都查到才比对），
     * 令牌不签发——issuedTokenKeys 无新增即证据。
     */
    @Test
    void confirmOtherUsersOrderRejected() {
        GavelUser owner = userRepository.findByUsername("bidder_b").orElseThrow();
        loginAs("bidder_a");
        long orderId = insertOrder(1L, owner.getId(), "UNPAID");
        assertThatThrownBy(() -> settlementService.confirmSettlement(orderId))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(403);
                    assertThat(e.getMessage()).isEqualTo("无权操作他人订单");
                });
    }

    // ==================== payOrder：成功闭环与两种幂等语义 ====================

    /**
     * 【文章 27-16】支付成功：令牌消费（键消失）+ DB 推进 PAID + 首次标记 false。
     *
     * <p>业务作用：资金写操作的正路径全证据链——PayResult 四字段、
     * 数据库状态权威值、Redis 令牌键已被 COMPARE_AND_DEL 删除
     * （校验即消费，不是只 GET）。三处观察点对齐才算闭环。
     */
    @Test
    void payConsumesTokenAndAdvancesStatus() {
        GavelUser buyer = loginAs("bidder_a");
        long orderId = insertOrder(1L, buyer.getId(), "UNPAID");
        SettlementVO vo = confirmAndTrack(orderId, buyer);

        PayResult result = settlementService.payOrder(orderId, vo.getOrderToken());

        assertThat(result.getOrderId()).isEqualTo(orderId);
        assertThat(result.getStatus()).isEqualTo("PAID");
        assertThat(result.isAlreadyProcessed()).isFalse();
        assertThat(result.getMessage()).isEqualTo("支付成功");
        assertThat(dealOrderRepository.findById(orderId).orElseThrow().getStatus()).isEqualTo("PAID");
        assertThat(stringRedisTemplate.hasKey(tokenKey(buyer.getId(), vo.getOrderToken()))).isFalse();
    }

    /**
     * 【文章 27-16】同令牌重放：409 拒绝（凭证层防重放，不是幂等成功）。
     *
     * <p>业务作用：网络重试/双击带着同一令牌再来——键已删，脚本返回 0，
     * 统一 409"支付令牌无效或已使用"。这与"新令牌付已 PAID 订单"的
     * 幂等成功是两条不同语义路径（类头 payOrder 注释），测试分别实证。
     * DB 状态保持 PAID 不被二次推进。
     */
    @Test
    void paySameTokenReplayRejected() {
        GavelUser buyer = loginAs("bidder_a");
        long orderId = insertOrder(1L, buyer.getId(), "UNPAID");
        SettlementVO vo = confirmAndTrack(orderId, buyer);
        settlementService.payOrder(orderId, vo.getOrderToken());

        assertThatThrownBy(() -> settlementService.payOrder(orderId, vo.getOrderToken()))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(409);
                    assertThat(e.getMessage()).isEqualTo("支付令牌无效或已使用，请刷新结算页");
                });
        assertThat(dealOrderRepository.findById(orderId).orElseThrow().getStatus()).isEqualTo("PAID");
    }

    /**
     * 【文章 27-16】新令牌付已 PAID 订单：幂等成功 alreadyProcessed=true。
     *
     * <p>业务作用：用户支付成功后刷新结算页（confirm 再发新令牌）
     * 又点了一次支付——正常 UI 路径，不能报错吓用户。状态门禁发现
     * PAID→幂等返回 true+"订单已支付，无需重复操作"，DB 不变。
     * 幂等的定义：重复执行与执行一次效果相同。
     */
    @Test
    void payNewTokenOnPaidOrderIdempotent() {
        GavelUser buyer = loginAs("bidder_a");
        long orderId = insertOrder(1L, buyer.getId(), "UNPAID");
        SettlementVO first = confirmAndTrack(orderId, buyer);
        settlementService.payOrder(orderId, first.getOrderToken());

        SettlementVO second = confirmAndTrack(orderId, buyer);
        assertThat(second.getOrderToken()).isNotEqualTo(first.getOrderToken());
        PayResult result = settlementService.payOrder(orderId, second.getOrderToken());

        assertThat(result.getStatus()).isEqualTo("PAID");
        assertThat(result.isAlreadyProcessed()).isTrue();
        assertThat(result.getMessage()).isEqualTo("订单已支付，无需重复操作");
        assertThat(dealOrderRepository.findById(orderId).orElseThrow().getStatus()).isEqualTo("PAID");
    }

    // ==================== payOrder：状态门禁与拒绝分支 ====================

    /**
     * 【文章 27-16】CLOSED 订单：新令牌有效但状态门禁 409 拒绝。
     *
     * <p>业务作用：超时关单（M3 延时队列推进 CLOSED）后竞得人再付——
     * 拍品可能已释放重新上拍，收钱会产生权属纠纷。令牌层放行
     * （凭证有效）但状态层拒绝，两层防线职责分明。
     */
    @Test
    void payClosedOrderRejected() {
        GavelUser buyer = loginAs("bidder_a");
        long orderId = insertOrder(1L, buyer.getId(), "CLOSED");
        SettlementVO vo = confirmAndTrack(orderId, buyer);

        assertThatThrownBy(() -> settlementService.payOrder(orderId, vo.getOrderToken()))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(409);
                    assertThat(e.getMessage()).isEqualTo("订单已关闭，无法支付");
                });
        assertThat(dealOrderRepository.findById(orderId).orElseThrow().getStatus()).isEqualTo("CLOSED");
    }

    /**
     * 【文章 27-16】未知状态防御分支：状态机之外的脏值一律 409，绝不盲目推进。
     *
     * <p>业务作用：未来新增状态/脏数据落库时，支付不能把未知态
     * 当 UNPAID 放行——白名单式门禁（只认 UNPAID）比黑名单更保守。
     * 夹具 updateStatus("WEIRD") 造状态机外值。
     */
    @Test
    void payUnknownStatusRejected() {
        GavelUser buyer = loginAs("bidder_a");
        long orderId = insertOrder(1L, buyer.getId(), "WEIRD");
        SettlementVO vo = confirmAndTrack(orderId, buyer);

        assertThatThrownBy(() -> settlementService.payOrder(orderId, vo.getOrderToken()))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(409);
                    assertThat(e.getMessage()).isEqualTo("订单状态异常，无法支付");
                });
        assertThat(dealOrderRepository.findById(orderId).orElseThrow().getStatus()).isEqualTo("WEIRD");
    }

    /**
     * 【文章 27-16】无效令牌：随机 UUID 键不存在，脚本返回 0 统一 409。
     *
     * <p>业务作用：伪造/过期/已用三种情形不可区分（统一文案），
     * 不给攻击者探测信息。订单状态不受影响（消费失败即短路）。
     */
    @Test
    void payInvalidTokenRejected() {
        GavelUser buyer = loginAs("bidder_a");
        long orderId = insertOrder(1L, buyer.getId(), "UNPAID");

        assertThatThrownBy(() -> settlementService.payOrder(orderId, UUID.randomUUID().toString()))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(409);
                    assertThat(e.getMessage()).isEqualTo("支付令牌无效或已使用，请刷新结算页");
                });
        assertThat(dealOrderRepository.findById(orderId).orElseThrow().getStatus()).isEqualTo("UNPAID");
    }

    /**
     * 【文章 27-16】空白/缺失令牌：400 先行拒绝（省一次脚本往返）。
     */
    @Test
    void payBlankTokenRejected() {
        GavelUser buyer = loginAs("bidder_a");
        long orderId = insertOrder(1L, buyer.getId(), "UNPAID");

        assertThatThrownBy(() -> settlementService.payOrder(orderId, "   "))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(400);
                    assertThat(e.getMessage()).isEqualTo("支付令牌不能为空");
                });
        assertThatThrownBy(() -> settlementService.payOrder(orderId, null))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getCode()).isEqualTo(400));
    }

    /**
     * 【文章 27-16】未登录 pay：401 门禁最先（令牌根本不被触碰）。
     */
    @Test
    void payWithoutLoginRejected() {
        assertThatThrownBy(() -> settlementService.payOrder(1L, "any-token"))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(401);
                    assertThat(e.getMessage()).isEqualTo("未登录或令牌缺失");
                });
    }

    // ==================== payOrder：消费先于校验（防试探重放） ====================

    /**
     * 【文章 27-16】订单不存在但令牌有效：404 之前令牌已被消费。
     *
     * <p>业务作用：实证防线顺序——COMPARE_AND_DEL 在 findById 之前。
     * 手工 SET 一个有效令牌键（模拟 confirm 签发），pay 不存在的订单：
     * 回 404 且键已消失。失败不作废令牌的话，攻击者可拿同一凭证
     * 反复探测订单号存在性；消费先行让每次试探都烧掉一个凭证。
     */
    @Test
    void payUnknownOrderConsumesTokenFirst() {
        GavelUser buyer = loginAs("bidder_a");
        String token = UUID.randomUUID().toString();
        String key = tokenKey(buyer.getId(), token);
        stringRedisTemplate.opsForValue().set(key, token, TtlConstants.ORDER_TOKEN);
        issuedTokenKeys.add(key);

        assertThatThrownBy(() -> settlementService.payOrder(999_999L, token))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(404);
                    assertThat(e.getMessage()).isEqualTo("订单不存在");
                });
        assertThat(stringRedisTemplate.hasKey(key)).isFalse();
    }

    /**
     * 【文章 27-16】越权 pay：403 且令牌已烧、他人订单状态原封不动。
     *
     * <p>业务作用：bidder_a 拿自己的有效令牌付 bidder_b 的订单——
     * 归属校验拒绝，但令牌已消费（防拿他人订单反复试探）。
     * 键含 userId 命名空间：a 的令牌键在 b 的命名空间里不存在，
     * 即便 b 截获令牌串也消费不了（下一测试实证隔离）。
     */
    @Test
    void payOtherUsersOrderRejectedAndTokenBurned() {
        GavelUser owner = userRepository.findByUsername("bidder_b").orElseThrow();
        GavelUser attacker = loginAs("bidder_a");
        long orderId = insertOrder(1L, owner.getId(), "UNPAID");
        String token = UUID.randomUUID().toString();
        String key = tokenKey(attacker.getId(), token);
        stringRedisTemplate.opsForValue().set(key, token, TtlConstants.ORDER_TOKEN);
        issuedTokenKeys.add(key);

        assertThatThrownBy(() -> settlementService.payOrder(orderId, token))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(403);
                    assertThat(e.getMessage()).isEqualTo("无权操作他人订单");
                });
        assertThat(stringRedisTemplate.hasKey(key)).isFalse();
        assertThat(dealOrderRepository.findById(orderId).orElseThrow().getStatus()).isEqualTo("UNPAID");
    }

    /**
     * 【文章 27-16】userId 命名空间隔离：截获他人令牌串也消费不了。
     *
     * <p>业务作用：令牌键=前缀+操作者userId+":"+token——bidder_b
     * 拿 bidder_a 的令牌串支付，拼出的是 b 命名空间的键（不存在），
     * 脚本返回 0 拒绝；a 的原键完好无损（TTL 内 a 自己仍可用）。
     * 这是"令牌串泄露不等于可冒用"的结构防线（类头边界第 2 条）。
     */
    @Test
    void tokenNamespaceIsolatesUsers() {
        GavelUser owner = loginAs("bidder_a");
        long orderId = insertOrder(1L, owner.getId(), "UNPAID");
        SettlementVO vo = confirmAndTrack(orderId, owner);
        String ownerKey = tokenKey(owner.getId(), vo.getOrderToken());

        // 换 bidder_b 登录，拿 a 的令牌串付 a 的订单：键拼到 b 命名空间→不存在
        GavelUser other = loginAs("bidder_b");
        assertThatThrownBy(() -> settlementService.payOrder(orderId, vo.getOrderToken()))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getCode()).isEqualTo(409));
        // a 的原令牌未被触碰（b 拼的键与 a 的键不同名）
        assertThat(stringRedisTemplate.hasKey(ownerKey)).isTrue();

        // a 重新登录用原令牌支付成功——命名空间隔离不误伤本人
        loginAs("bidder_a");
        PayResult result = settlementService.payOrder(orderId, vo.getOrderToken());
        assertThat(result.isAlreadyProcessed()).isFalse();
        assertThat(result.getStatus()).isEqualTo("PAID");
        assertThat(other.getId()).isNotEqualTo(owner.getId());
    }

    // ==================== 夹具与清理 ====================

    /**
     * 【文章 27-16】模拟拦截器动作：查种子账号 + UserContext.set。
     * 服务层测试不走 HTTP，门禁输入由测试装配（拦截器行为另有
     * TokenInterceptorTest 经 MockMvc 实证）。种子经仓储查询取，
     * 不硬编码 id（防序列漂移——平台断言纪律）。
     */
    private GavelUser loginAs(String username) {
        GavelUser user = userRepository.findByUsername(username).orElseThrow();
        UserContext.set(user);
        return user;
    }

    /**
     * 【文章 27-16】订单夹具：冻结仓储 insert（status 走 DB 默认 UNPAID），
     * 非默认状态再 updateStatus 推进。orderNo="TM4"+UUID 前 20 位
     * （23≤VARCHAR(32)，UNIQUE 不撞号）；payDeadline 给 30 分钟窗口
     * （本模块不消费该字段，仅供 VO 透传断言非空）。主键入追踪列表。
     */
    private long insertOrder(long lotId, long userId, String status) {
        DealOrder order = new DealOrder();
        order.setOrderNo("TM4" + UUID.randomUUID().toString().replace("-", "").substring(0, 20));
        order.setLotId(lotId);
        order.setUserId(userId);
        order.setAmount(new BigDecimal("8000.00"));
        order.setPayDeadline(LocalDateTime.now().plusMinutes(30));
        long id = dealOrderRepository.insert(order);
        createdOrderIds.add(id);
        if (!"UNPAID".equals(status)) {
            dealOrderRepository.updateStatus(id, status);
        }
        return id;
    }

    /** 【文章 27-16】令牌键全名：冻结前缀 + userId 命名空间 + ":" + token */
    private static String tokenKey(long userId, String token) {
        return RedisKeyConstants.ORDER_TOKEN + userId + ":" + token;
    }

    /**
     * 【文章 27-16】confirm + 令牌键登记：成功签发的键立即入追踪列表
     * （payOrder 消费后键已不在，@AfterEach 再 DEL 不存在的键无害幂等）。
     */
    private SettlementVO confirmAndTrack(long orderId, GavelUser user) {
        SettlementVO vo = settlementService.confirmSettlement(orderId);
        issuedTokenKeys.add(tokenKey(user.getId(), vo.getOrderToken()));
        return vo;
    }

    /**
     * 【文章 27-16】每测清场（测试失败也执行）：①UserContext.remove
     * 防 ThreadLocal 残留串身份；②DELETE 订单夹具恢复 H2 基线
     * （共享内存库，残留会污染其他测试类的"0 订单"前提）；
     * ③批量 DEL 追踪令牌键（delete(Collection) 一次往返）。
     */
    @AfterEach
    void cleanFixtures() {
        UserContext.remove();
        for (Long id : createdOrderIds) {
            jdbcTemplate.update("DELETE FROM deal_order WHERE id = ?", id);
        }
        createdOrderIds.clear();
        if (!issuedTokenKeys.isEmpty()) {
            stringRedisTemplate.delete(issuedTokenKeys);
            issuedTokenKeys.clear();
        }
    }

    /** 【文章 27-16】类级兜底：CLEANUP 扫测试前缀（业务前缀键已由 @AfterEach 清） */
    @AfterAll
    static void cleanupKeys() {
        CLEANUP.cleanup();
    }
}