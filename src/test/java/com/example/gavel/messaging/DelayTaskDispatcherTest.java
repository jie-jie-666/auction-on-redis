package com.example.gavel.messaging;

import com.example.gavel.auction.HammerFallService;
import com.example.gavel.common.BusinessException;
import com.example.gavel.entity.DealOrder;
import com.example.gavel.repository.DealOrderRepository;
import com.example.gavel.support.AbstractEmbeddedRedisTest;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 【文章 27-8】【复杂】DelayTaskDispatcher 镜像测试：延时消息分派的状态门禁与毒消息隔离。
 *
 * <p>验证什么：
 * <ol>
 *   <li>ORDER_CLOSE 状态门禁：仍 UNPAID 才关（CLOSED 落库）；
 *       已 PAID 绝不误关（支付与关单竞态，支付赢则消息空跑）；
 *       已 CLOSED 重复消费幂等跳过；</li>
 *   <li>订单不存在/缺 orderId/未知 type/非法 JSON 都返回 false 跳过
 *       ——毒消息不能卡死队列（生产纪律）；</li>
 *   <li>SESSION_END 委托 HammerFallService.hammerFall(sessionId)；</li>
 *   <li>★落槌异常不吞：hammerFall 抛 BusinessException 必须原样上抛
 *       ——整场落槌失败要暴露给队列侧告警，静默跳过会让拍品卡死。</li>
 * </ol>
 *
 * <p>装配手法：订单仓储用容器真实 Bean（H2 真插真查，状态门禁
 * 必须对着真数据库验证）；HammerFallService 用 Mockito mock——
 * 落槌事务的正确性归 HammerFallServiceTest，本测试只验证
 * "分派器把 sessionId 正确交给落槌服务、异常不吞"。
 *
 * <p>H2 纪律：订单号用纳秒时间戳保证 UNIQUE 不撞（共享内存库
 * 跨测试类存活）；本测试不写 Redis 键，无需 TestKeyCleanup。
 * ★但 DB 行必须清场：共享命名内存库（DB_CLOSE_DELAY=-1）叠加
 * Spring 上下文缓存复用，schema.sql 不会重跑——本类插的订单
 * （含 CLOSED/PAID 终态）若不清掉就永久残留，破坏后续复用同一
 * 上下文的测试类的"0 订单"种子基线。主键登记 + @AfterAll 定向
 * DELETE（同 SettlementServiceTest 纪律）；PER_CLASS 生命周期让
 * 非静态 @AfterAll 访问实例字段（同 BidServiceTest 模式）。
 *
 * <p>【复杂】复杂点：①支付/关单竞态状态门禁——用户第 29 分
 * 59 秒支付成功关单消息随后到点，若不分状态直接 UPDATE，
 * 已付款订单被关是资损事故；先 updateStatus(PAID) 模拟支付
 * 完成再 dispatch，门禁在更新之前（false 且仍 PAID）；②毒
 * 消息跳过 vs 落槌异常不吞的差异化处理——非法 JSON/未知
 * type/缺 id/订单不存在全 false 跳过（毒消息不能卡死队列）；
 * 但 hammerFall 抛 BusinessException 必须原样上抛（整场落槌
 * 失败要暴露给队列侧告警，静默跳过会让拍品永远卡 BIDDING）；
 * ③H2 共享库清场——共享命名内存库（DB_CLOSE_DELAY=-1）+
 * 上下文缓存复用不重跑 schema.sql，本类插的 CLOSED/PAID
 * 终态订单不清就永久残留，破坏后续类「0 订单」种子基线；
 * 主键登记+@AfterAll 定向 DELETE；④PER_CLASS+clearInvocations
 * ——构造器只跑一次 mock 跨测试共享，不清调用记录则
 * sessionEnd 的 hammerFall(42/43) 串进 poison 测试的
 * verify(never()) 视野（实测抓出）；clearInvocations 只清历史
 * 不动 stubbing。读者需注意：订单号纳秒时间戳保 UNIQUE 不撞；
 * 本测试不写 Redis 键无需 TestKeyCleanup；deal_order 无子表
 * 依赖单表 DELETE 即完整。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：延时消息分派的状态门禁与隔离纪律——
 *       ORDER_CLOSE 仍 UNPAID 才关（CLOSED 落库）/已 PAID 绝不
 *       误关/已 CLOSED 重复消费幂等跳过；毒消息与无效入参全
 *       false 不卡队列；SESSION_END 委托 hammerFall(sessionId)
 *       原样传递；落槌异常原样上抛不吞。</li>
 *   <li><b>②怎么测</b>：真实 Redis 基类+H2 真实仓储（状态门禁
 *       必须对着真数据库）+Mockito mock HammerFallService
 *       （thenThrow 模拟失败）；先 updateStatus(PAID) 制造竞态
 *       终态；verify(never()) 断言无效 sessionId 绝不触发；
 *       @AfterEach clearInvocations；主键登记 @AfterAll DELETE
 *       恢复种子基线；PER_CLASS 生命周期。</li>
 *   <li><b>③为什么可以这样测</b>：状态门禁是回查再更新的确定性
 *       逻辑，H2 真插真查精确断言终态；竞态用「预置终态」模拟
 *       而非真实并发时序（确定性复现支付赢分支）；异常上抛 vs
 *       毒消息跳过是生产纪律的两面（业务失败必须告警、脏数据
 *       必须跳过），mock 精确制造两种输入；H2 清场是共享库
 *       纪律——只删自己登记的主键，种子数据分毫不动。</li>
 * </ul>
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DelayTaskDispatcherTest extends AbstractEmbeddedRedisTest {

    /** 订单仓储：容器真实 Bean（H2 种子库） */
    private final DealOrderRepository orders;

    /** JDBC 模板：@AfterAll 按登记主键 DELETE 订单夹具（仓储无删除方法，冻结签名不动） */
    private final JdbcTemplate jdbc;

    /** 本类造的订单主键：@AfterAll 逐个 DELETE 恢复"0 订单"种子基线 */
    private final List<Long> createdOrderIds = new ArrayList<>();

    /** 落槌服务 mock：SESSION_END 分支的委托目标 */
    private final HammerFallService hammerFall;

    /** 被测分派器：真仓储 + mock 落槌 */
    private final DelayTaskDispatcher dispatcher;

    /** 【文章 27-8】构造器注入（测试构造器必须显式 @Autowired） */
    @Autowired
    DelayTaskDispatcherTest(DealOrderRepository orders, JdbcTemplate jdbc) {
        this.orders = orders;
        this.jdbc = jdbc;
        this.hammerFall = mock(HammerFallService.class);
        this.dispatcher = new DelayTaskDispatcher(orders, hammerFall);
    }

    /** 插一条 UNPAID 测试订单（status 不赋值——DB 默认 UNPAID，冻结契约）；主键登记供清场 */
    private long insertUnpaidOrder() {
        DealOrder order = new DealOrder();
        order.setOrderNo("DT" + System.nanoTime());
        order.setLotId(1L);
        order.setUserId(1L);
        order.setAmount(new BigDecimal("9000.00"));
        order.setPayDeadline(LocalDateTime.now().plusMinutes(30));
        long id = orders.insert(order);
        createdOrderIds.add(id);
        return id;
    }

    /**
     * 【文章 27-8】ORDER_CLOSE 正路径 + 重复消费幂等。
     * 业务：订单 30 分钟未支付，延时消息到点关单释放拍品。
     * 语法点：findById 回查状态门禁 → updateStatus 单列更新
     * int 必查（==1 才算成功）；第二次消费时状态已经 CLOSED，
     * 门禁拦截返回 false——at-least-once 投递下消费侧幂等的实现形态。
     */
    @Test
    void orderCloseClosesUnpaidAndIsIdempotent() {
        long orderId = insertUnpaidOrder();
        String payload = "{\"type\":\"ORDER_CLOSE\",\"orderId\":" + orderId + ",\"orderNo\":\"X\"}";

        assertThat(dispatcher.dispatch(payload)).isTrue();
        assertThat(orders.findById(orderId).orElseThrow().getStatus()).isEqualTo("CLOSED");

        // 重复消费：状态门禁拦截，幂等跳过
        assertThat(dispatcher.dispatch(payload)).isFalse();
        assertThat(orders.findById(orderId).orElseThrow().getStatus()).isEqualTo("CLOSED");
    }

    /**
     * 【文章 27-8】★已支付订单绝不误关（支付与关单竞态）。
     * 业务：用户在第 29 分 59 秒支付成功，关单消息随后到点——
     * 若不分状态直接 UPDATE，已付款订单被关是资损事故。
     * 手法：先 updateStatus(PAID) 模拟支付完成，再 dispatch，
     * 断言返回 false 且状态仍是 PAID（门禁在更新之前）。
     */
    @Test
    void paidOrderIsNeverClosedByDelayMessage() {
        long orderId = insertUnpaidOrder();
        assertThat(orders.updateStatus(orderId, "PAID")).isEqualTo(1);

        String payload = "{\"type\":\"ORDER_CLOSE\",\"orderId\":" + orderId + "}";
        assertThat(dispatcher.dispatch(payload)).isFalse();
        assertThat(orders.findById(orderId).orElseThrow().getStatus()).isEqualTo("PAID");
    }

    /**
     * 【文章 27-8】毒消息与无效入参全跳过（false 不抛异常）。
     * 业务：队列里混入脏数据（上游 bug/人工误投）不能卡死消费。
     * 覆盖：非法 JSON、未知 type、ORDER_CLOSE 缺 orderId、
     * 订单不存在、SESSION_END 缺 sessionId——全部 false，
     * 且落槌服务从未被无效 sessionId 触发。
     */
    @Test
    void poisonMessagesAndInvalidPayloadsAreSkipped() {
        assertThat(dispatcher.dispatch("这不是JSON")).isFalse();
        assertThat(dispatcher.dispatch("{\"type\":\"UNKNOWN_TYPE\"}")).isFalse();
        assertThat(dispatcher.dispatch("{\"type\":\"ORDER_CLOSE\"}")).isFalse();
        assertThat(dispatcher.dispatch("{\"type\":\"ORDER_CLOSE\",\"orderId\":999999999}")).isFalse();
        assertThat(dispatcher.dispatch("{\"type\":\"SESSION_END\"}")).isFalse();
        verify(hammerFall, never()).hammerFall(anyLong());
    }

    /**
     * 【文章 27-8】SESSION_END 委托落槌：sessionId 原样传递。
     * 业务：场次到点自动整场落槌（延时队列的第二类任务）。
     * 语法点：分派器只做路由不做业务——hammerFall 内部逐件
     * "有出价建单、无出价流拍"，事务边界在落槌服务内声明。
     */
    @Test
    void sessionEndDelegatesToHammerFall() {
        when(hammerFall.hammerFall(42L)).thenReturn(3);

        assertThat(dispatcher.dispatch("{\"type\":\"SESSION_END\",\"sessionId\":42}")).isTrue();
        verify(hammerFall).hammerFall(42L);
    }

    /**
     * 【文章 27-8】★落槌异常不吞：失败必须暴露。
     * 业务：场次不存在/数据库故障导致整场落槌失败——若分派器
     * 吞异常返回 false，队列侧只当"跳过"，整场拍品永远卡在
     * BIDDING 无人知晓。正确姿势：原样上抛，队列侧告警+人工介入。
     * 手法：mock hammerFall 抛 BusinessException(404)，
     * 断言 dispatch 原样抛出（不是返回 false）。
     */
    @Test
    void sessionEndFailurePropagatesInsteadOfSilentSkip() {
        when(hammerFall.hammerFall(43L)).thenThrow(new BusinessException(404, "场次不存在"));

        assertThatThrownBy(() -> dispatcher.dispatch("{\"type\":\"SESSION_END\",\"sessionId\":43}"))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("场次不存在");
    }

    /**
     * 【文章 27-8】每测重置 mock 调用记录：PER_CLASS 生命周期下构造器
     * 只跑一次，hammerFall mock 跨测试共享——若不清调用记录，
     * sessionEnd 测试的 hammerFall(42/43) 会串进 poison 测试的
     * verify(never()) 视野（实测抓出）。clearInvocations 只清调用
     * 历史不动 stubbing，等效恢复默认 PER_METHOD 每测新 mock 的语义。
     */
    @AfterEach
    void resetMockInvocations() {
        clearInvocations(hammerFall);
    }

    /**
     * 【文章 27-8】类级清场：按登记主键 DELETE 本类订单夹具，恢复"0 订单"种子基线。
     * 为什么需要：共享 H2 命名内存库跨上下文存活 + 上下文缓存复用不重跑
     * schema.sql，残留的 CLOSED/PAID 订单会污染后续测试类的种子行数前提。
     * 只删自己登记的主键，种子数据分毫不动；deal_order 无子表依赖，
     * 单表定向 DELETE 即完整；JUnit 保证测试失败也执行 @AfterAll。
     */
    @AfterAll
    void cleanupRows() {
        for (Long id : createdOrderIds) {
            jdbc.update("DELETE FROM deal_order WHERE id = ?", id);
        }
    }
}