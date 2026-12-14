package com.example.gavel.repository;

import com.example.gavel.entity.BidRecord;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.jdbc.JdbcTest;
import org.springframework.context.annotation.Import;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【文章 27-16】BidRecordRepository 切片测试：出价流水只增不改的实证。
 *
 * <p>验证什么：种子 0 出价基线、插入往返（生成键 + DB 默认 created_at）、
 * 排行榜排序双键（amount DESC, id ASC——同额先出价者优先）、LIMIT 参数化、
 * findTopByLotId 的 Optional 空语义（流拍分支）、出价次数统计。
 *
 * <p>语法机制：@JdbcTest 切片 + replace=NONE + @Import 三注解分工
 * 详见 UserRepositoryTest 类注释；每方法事务回滚保种子；
 * 生成键只断言正数（H2 自增序列不回滚）。
 *
 * <p>业务背景：流水表是拍卖证据链——仓储 API 刻意没有 update/delete，
 * 本测试也只演 insert/select。排行榜（BID_RANK ZSET）与历史缓存
 * （BID_HISTORY）的回源都走本仓储，排序语义必须与 ZSET 一致：
 * 同分时先出价者领先，所以 SQL 侧用 id ASC 做第二排序键。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：出价流水只增不改契约——种子 0 出价、插入往返
 *       （生成键+DB 默认 created_at）、排行榜双键排序（amount DESC,
 *       id ASC 同额先出价者优先）、LIMIT 参数化、findTopByLotId 空语义
 *       （流拍分支）、出价次数统计（频率风控库侧兜底）。</li>
 *   <li><b>②怎么测</b>：@JdbcTest 切片+事务回滚（三注解分工详见
 *       UserRepositoryTest）；刻意构造同额场景（用户 1/3 都出 9000，
 *       用户 1 先落库）用 containsExactly 有序断言钉死先后；仓储 API
 *       无 update/delete，测试也只演 insert/select（证据链只增不改）。</li>
 *   <li><b>③为什么可以这样测</b>：单键 ORDER BY amount DESC 在同额时
 *       顺序随执行计划漂移——双键排序从根上消除非确定性，有序精确
 *       断言才合法（第二键 id ASC 即落库时间序）；排序语义必须与
 *       BID_RANK ZSET 一致（同分先出价者领先），排行榜/历史缓存回源
 *       都走本仓储，回源一致性是缓存正确的前提；金额用
 *       isEqualByComparingTo 只比数值不比标度（合法宽容非精度放松）。</li>
 * </ul>
 */
@JdbcTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import(BidRecordRepository.class)
class BidRecordRepositoryTest {

    private final BidRecordRepository bidRecordRepository;

    /** 【文章 27-16】构造器注入：测试构造器必须显式 @Autowired（见 UserRepositoryTest） */
    @Autowired
    BidRecordRepositoryTest(BidRecordRepository bidRecordRepository) {
        this.bidRecordRepository = bidRecordRepository;
    }

    /**
     * 【文章 27-16】装配便捷方法：流水只有三个业务列（lotId/userId/amount），
     * created_at 交给数据库。测试数据全虚构，lotId 用种子拍品 id
     * （schema 幂等重建会重置自增，种子 id 恒为 1-8）。
     */
    private static BidRecord bid(long lotId, long userId, String amount) {
        BidRecord record = new BidRecord();
        record.setLotId(lotId);
        record.setUserId(userId);
        record.setAmount(new BigDecimal(amount));
        return record;
    }

    /**
     * 【文章 27-16】插入往返 + 时间序列表：出价落库主路径。
     * 业务作用：M2 锁内校验通过后落库；findByLotId 按 id 升序=时间序，
     * 出价历史展示直接用。语法点：两次插入生成键必不同（序列单调）。
     */
    @Test
    void insertRoundTripAndFindByLotId() {
        // 种子契约：预展期零出价
        assertThat(bidRecordRepository.findByLotId(1L)).isEmpty();

        long first = bidRecordRepository.insert(bid(1L, 1L, "9000.00"));
        long second = bidRecordRepository.insert(bid(1L, 2L, "9500.00"));
        assertThat(first).isPositive();
        assertThat(second).isPositive();
        assertThat(second).isNotEqualTo(first);

        List<BidRecord> history = bidRecordRepository.findByLotId(1L);
        assertThat(history).hasSize(2);
        // id 升序=落库时间序：先出的 9000 在前
        assertThat(history.get(0).getUserId()).isEqualTo(1L);
        assertThat(history.get(0).getAmount()).isEqualByComparingTo("9000.00");
        assertThat(history.get(0).getCreatedAt()).isNotNull();
        assertThat(history.get(1).getUserId()).isEqualTo(2L);
        assertThat(history.get(1).getAmount()).isEqualByComparingTo("9500.00");
    }

    /**
     * 【文章 27-16】排行榜排序双键 + LIMIT：同额先出价者优先的确定性实证。
     * 业务作用：领先者展示/排行榜回源。构造同额场景——用户 1 与用户 3
     * 都出 9000，用户 1 先落库（id 小）必须排前；单键 ORDER BY amount DESC
     * 在同额时顺序随执行计划漂移，"谁领先"会不确定，双键从根上钉死。
     * 语法点：extracting 提取 userId 列做 containsExactly 有序断言。
     */
    @Test
    void rankingOrderTieBreakAndLimit() {
        bidRecordRepository.insert(bid(1L, 1L, "9000.00"));
        bidRecordRepository.insert(bid(1L, 2L, "9500.00"));
        bidRecordRepository.insert(bid(1L, 3L, "9000.00"));

        // 全量排序：9500(用户2) → 9000(用户1,先出) → 9000(用户3,后出)
        assertThat(bidRecordRepository.findByLotIdOrderByAmountDesc(1L, 10))
                .extracting(BidRecord::getUserId)
                .containsExactly(2L, 1L, 3L);

        // LIMIT 2 参数化：只取前两名
        assertThat(bidRecordRepository.findByLotIdOrderByAmountDesc(1L, 2))
                .extracting(BidRecord::getUserId)
                .containsExactly(2L, 1L);
    }

    /**
     * 【文章 27-16】最高出价检索：落槌生成订单的直接输入。
     * 业务作用：M3 落槌取 findTopByLotId——有人出价走成交分支，
     * empty 走流拍（PASSED）分支。没有 Optional 空语义这里就是 NPE 事故。
     */
    @Test
    void findTopByLotIdEmptyAndPresent() {
        // 种子拍品 2 无人出价：流拍分支
        assertThat(bidRecordRepository.findTopByLotId(2L)).isEmpty();

        bidRecordRepository.insert(bid(1L, 1L, "9000.00"));
        bidRecordRepository.insert(bid(1L, 2L, "9500.00"));

        BidRecord top = bidRecordRepository.findTopByLotId(1L).orElseThrow();
        assertThat(top.getUserId()).isEqualTo(2L);
        assertThat(top.getAmount()).isEqualByComparingTo("9500.00");
    }

    /**
     * 【文章 27-16】出价次数统计：频率风控的库侧兜底。
     * 业务作用：Redis 限流是快路径，本计数是慢路径审计——
     * 缓存被清/故障时仍能按流水核算。语法点：COUNT 聚合必返回一行，
     * 仓储内部 queryForObject 取 Long 再收窄 int。
     */
    @Test
    void countByLotIdAndUserId() {
        assertThat(bidRecordRepository.countByLotIdAndUserId(1L, 1L)).isZero();

        bidRecordRepository.insert(bid(1L, 1L, "9000.00"));
        bidRecordRepository.insert(bid(1L, 1L, "9500.00"));
        bidRecordRepository.insert(bid(1L, 2L, "9800.00"));

        assertThat(bidRecordRepository.countByLotIdAndUserId(1L, 1L)).isEqualTo(2);
        assertThat(bidRecordRepository.countByLotIdAndUserId(1L, 2L)).isEqualTo(1);
        assertThat(bidRecordRepository.countByLotIdAndUserId(2L, 1L)).isZero();
    }
}