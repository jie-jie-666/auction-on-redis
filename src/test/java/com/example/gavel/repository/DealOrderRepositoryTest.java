package com.example.gavel.repository;

import com.example.gavel.entity.DealOrder;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.jdbc.JdbcTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DuplicateKeyException;

import java.math.BigDecimal;
import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 【文章 27-16】DealOrderRepository 切片测试：订单生成/状态推进/超时扫描实证。
 *
 * <p>验证什么：种子 0 订单基线、插入往返（status 默认 UNPAID）、
 * 订单号唯一约束兜底（防重最后防线）、updateStatus 影响行数、
 * findByStatusAndPayDeadlineBefore 的严格小于与状态过滤（兜底扫描
 * 只捞"该关而未关"）、findByUserId 最新在前。
 *
 * <p>语法机制：@JdbcTest 切片 + replace=NONE + @Import 三注解分工
 * 详见 UserRepositoryTest 类注释；每方法事务回滚保种子；
 * 生成键只断言正数（H2 自增序列不回滚）。
 *
 * <p>业务背景：延时关单主路径是 Redis 延时队列到点消费；消息丢失时
 * M3 定时任务用"UNPAID 且 pay_deadline < now"扫漏网订单补关——
 * 本测试把扫描语义的两个边界钉死：截止当秒不关（严格 <，避免与
 * 正在支付的请求竞态）、已支付的不关（状态过滤）。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：订单生成/状态推进/超时扫描契约——种子 0 订单、
 *       status 默认 UNPAID、订单号 UNIQUE 兜底（防重最后防线）、
 *       updateStatus 影响行数、兜底扫描两边界（严格&lt;截止当秒不关+
 *       状态过滤已支付不关）、findByUserId 最新在前。</li>
 *   <li><b>②怎么测</b>：@JdbcTest 切片+事务回滚（三注解分工详见
 *       UserRepositoryTest）；构造四单边界矩阵：A 截止前 1 分钟（该关）/
 *       B 恰截止（临界不关）/C 截止后（未到期）/D 已 PAID（不该关），
 *       containsExactly 断言扫描结果只剩 A；重复单号断言
 *       DuplicateKeyException；订单号全虚构 GVORDTEST 前缀不碰生产形态。</li>
 *   <li><b>③为什么可以这样测</b>：边界矩阵是穷举式确定性测试——用构造
 *       数据钉死 SQL 语义（严格&lt;把截止当秒留给下一轮，避免与正在
 *       支付的请求竞态），无需真实并发编排；UNIQUE 约束是资金安全
 *       最后防线：即使防重令牌被绕过（校验与下单间的并发窗口），
 *       数据库也只放行一单——资金安全不能只靠 Redis 单层；id DESC
 *       消除无排序时行序随执行计划漂移的非确定性。</li>
 * </ul>
 */
@JdbcTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import(DealOrderRepository.class)
class DealOrderRepositoryTest {

    private final DealOrderRepository dealOrderRepository;

    /** 【文章 27-16】构造器注入：测试构造器必须显式 @Autowired（见 UserRepositoryTest） */
    @Autowired
    DealOrderRepositoryTest(DealOrderRepository dealOrderRepository) {
        this.dealOrderRepository = dealOrderRepository;
    }

    /**
     * 【文章 27-16】装配便捷方法：订单号全虚构（GVORDTEST 前缀），
     * status/created_at 交给数据库默认值，payDeadline 由调用方按支付窗口传入。
     */
    private static DealOrder order(String orderNo, long userId, LocalDateTime payDeadline) {
        DealOrder order = new DealOrder();
        order.setOrderNo(orderNo);
        order.setLotId(1L);
        order.setUserId(userId);
        order.setAmount(new BigDecimal("9500.00"));
        order.setPayDeadline(payDeadline);
        return order;
    }

    /**
     * 【文章 27-16】插入往返 + 三条检索路径：落槌生成订单的主链路。
     * 业务作用：M3 落槌插订单（与拍品置 DEAL 同事务）；支付回调按
     * orderNo 检索；"我的订单"按 userId 检索。status 读回必须是
     * DB 默认 UNPAID——应用不写状态列，少一个忘赋值事故面。
     */
    @Test
    void insertDefaultsUnpaidAndRoundTrip() {
        assertThat(dealOrderRepository.findByUserId(1L)).isEmpty();

        DealOrder order = order("GVORDTEST0001", 1L, LocalDateTime.of(2027, 6, 1, 18, 30));
        long id = dealOrderRepository.insert(order);
        assertThat(id).isPositive();

        DealOrder back = dealOrderRepository.findById(id).orElseThrow();
        assertThat(back.getOrderNo()).isEqualTo("GVORDTEST0001");
        assertThat(back.getLotId()).isEqualTo(1L);
        assertThat(back.getUserId()).isEqualTo(1L);
        assertThat(back.getAmount()).isEqualByComparingTo("9500.00");
        assertThat(back.getStatus()).isEqualTo("UNPAID");
        assertThat(back.getPayDeadline()).isEqualTo(LocalDateTime.of(2027, 6, 1, 18, 30));
        assertThat(back.getCreatedAt()).isNotNull();

        // 订单号检索（支付回调主路径）与用户检索（我的订单）
        assertThat(dealOrderRepository.findByOrderNo("GVORDTEST0001").orElseThrow().getId())
                .isEqualTo(id);
        assertThat(dealOrderRepository.findByUserId(1L)).hasSize(1);
        assertThat(dealOrderRepository.findByOrderNo("不存在的单号")).isEmpty();
        assertThat(dealOrderRepository.findById(999_999L)).isEmpty();
    }

    /**
     * 【文章 27-16】订单号唯一约束：防重的最后防线。
     * 业务作用：即使防重令牌被绕过（校验与下单之间的并发窗口），
     * 重复订单号也会被数据库拒绝——资金安全不能只靠 Redis 单层。
     * 语法点：JdbcTemplate 异常翻译把唯一冲突转 DuplicateKeyException。
     */
    @Test
    void duplicateOrderNoRejectedByUniqueConstraint() {
        dealOrderRepository.insert(order("GVORDTEST0002", 1L,
                LocalDateTime.of(2027, 6, 1, 18, 30)));

        DealOrder duplicate = order("GVORDTEST0002", 2L,
                LocalDateTime.of(2027, 6, 1, 18, 30));
        assertThatThrownBy(() -> dealOrderRepository.insert(duplicate))
                .isInstanceOf(DuplicateKeyException.class);
    }

    /**
     * 【文章 27-16】状态推进：支付成功 UNPAID→PAID / 超时 UNPAID→CLOSED。
     * 影响行数 0=订单不存在，调用方必须检查；重复回调场景上层以
     * "先查状态再更新"或影响行数做幂等判定。
     */
    @Test
    void updateStatusAffectedRows() {
        long id = dealOrderRepository.insert(order("GVORDTEST0003", 1L,
                LocalDateTime.of(2027, 6, 1, 18, 30)));

        assertThat(dealOrderRepository.updateStatus(id, "PAID")).isEqualTo(1);
        assertThat(dealOrderRepository.findById(id).orElseThrow().getStatus()).isEqualTo("PAID");

        assertThat(dealOrderRepository.updateStatus(999_999L, "CLOSED")).isZero();
    }

    /**
     * 【文章 27-16】超时兜底扫描：严格小于 + 状态过滤两个边界钉死。
     * 构造四单：A 截止 17:59（该关）、B 截止恰 18:00（临界不关，
     * 留给下一轮避免与正在支付竞态）、C 截止 18:01（未到期）、
     * D 截止 17:00 但已 PAID（不该关）。扫描结果必须只有 A。
     */
    @Test
    void deadlineScanStrictLessAndStatusFilter() {
        LocalDateTime cutoff = LocalDateTime.of(2027, 6, 1, 18, 0);

        dealOrderRepository.insert(order("GVORDTEST_A", 1L, cutoff.minusMinutes(1)));
        dealOrderRepository.insert(order("GVORDTEST_B", 1L, cutoff));
        dealOrderRepository.insert(order("GVORDTEST_C", 1L, cutoff.plusMinutes(1)));
        long paidId = dealOrderRepository.insert(order("GVORDTEST_D", 1L, cutoff.minusHours(1)));
        dealOrderRepository.updateStatus(paidId, "PAID");

        assertThat(dealOrderRepository.findByStatusAndPayDeadlineBefore("UNPAID", cutoff))
                .extracting(DealOrder::getOrderNo)
                .containsExactly("GVORDTEST_A");
    }

    /**
     * 【文章 27-16】我的订单排序：id 降序=最新成交在前。
     * 业务作用：用户查看习惯是最新订单置顶；ORDER BY id DESC
     * 保证确定性（无排序时行序随执行计划漂移）。
     */
    @Test
    void findByUserIdNewestFirst() {
        dealOrderRepository.insert(order("GVORDTEST_OLD", 1L,
                LocalDateTime.of(2027, 6, 1, 18, 30)));
        dealOrderRepository.insert(order("GVORDTEST_NEW", 1L,
                LocalDateTime.of(2027, 6, 2, 18, 30)));

        assertThat(dealOrderRepository.findByUserId(1L))
                .extracting(DealOrder::getOrderNo)
                .containsExactly("GVORDTEST_NEW", "GVORDTEST_OLD");
    }
}