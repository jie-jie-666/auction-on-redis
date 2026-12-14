package com.example.gavel.repository;

import com.example.gavel.entity.AuctionSession;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.jdbc.JdbcTest;
import org.springframework.context.annotation.Import;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【文章 27-16】AuctionSessionRepository 切片测试：场次 CRUD 与状态推进实证。
 *
 * <p>验证什么：种子基线 2 场次、按状态筛选（SCHEDULED 待开拍清单，
 * 预留查询能力）、插入时 status 走 DB 默认值 SCHEDULED、updateStatus 影响
 * 行数语义（存在=1 / 不存在=0）。
 *
 * <p>语法机制：@JdbcTest 切片 + replace=NONE + @Import 三注解分工
 * 详见 UserRepositoryTest 类注释；每方法事务回滚保种子；
 * 生成键只断言正数（H2 自增序列不回滚）。
 *
 * <p>业务背景：场次是拍品的时间容器——M2 开拍门闩（LATCH_START 键）
 * 按场次 id 建，M3 落槌在场次时间窗内触发；状态机
 * SCHEDULED→ENDED 由落槌编排推进（开拍不写状态），仓储只提供单列更新。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：场次 CRUD 与状态推进契约——种子 2 场次、
 *       findByStatus（SCHEDULED 待开拍清单，预留查询能力）、插入 status 走
 *       DB 默认 SCHEDULED、updateStatus 影响行数语义（存在=1/不存在=0）。</li>
 *   <li><b>②怎么测</b>：@JdbcTest 切片+replace=NONE+@Import（分工详见
 *       UserRepositoryTest）；每方法事务回滚保种子；时间窗用
 *       LocalDateTime.isEqualTo 精确断言（java.time 值语义）；状态
 *       推进后读回验证+不存在 id（999999）断言返回 0。</li>
 *   <li><b>③为什么可以这样测</b>：影响行数是幂等判定的直接依据——
 *       返回 0 说明场次已被删/并发处理过，调用方必须检查而非盲目
 *       继续（与落槌 int 必查纪律同源）；DB 默认值用「INSERT 列清单
 *       不含 status」验证应用装配与数据库默认分工（少一个忘赋值
 *       事故面）；时间是冻结种子契约非测量值，精确断言合法；事务
 *       回滚保种子，行数/状态断言不受他测试干扰。</li>
 * </ul>
 */
@JdbcTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import(AuctionSessionRepository.class)
class AuctionSessionRepositoryTest {

    private final AuctionSessionRepository auctionSessionRepository;

    /** 【文章 27-16】构造器注入：测试构造器必须显式 @Autowired（见 UserRepositoryTest） */
    @Autowired
    AuctionSessionRepositoryTest(AuctionSessionRepository auctionSessionRepository) {
        this.auctionSessionRepository = auctionSessionRepository;
    }

    /**
     * 【文章 27-16】种子基线 + 状态筛选：时间窗与状态默认值的读回实证。
     * 业务作用：按 findByStatus("SCHEDULED") 捞待开场次清单（预留查询能力）；
     * 时间窗读回必须精确到分钟（门闩倒计时按 startTime 计算）。
     * 语法点：LocalDateTime 断言用 isEqualTo（java.time 值语义 equals）。
     */
    @Test
    void seedBaselineAndFindByStatus() {
        assertThat(auctionSessionRepository.findAll()).hasSize(2);
        assertThat(auctionSessionRepository.findByStatus("SCHEDULED")).hasSize(2);
        assertThat(auctionSessionRepository.findByStatus("RUNNING")).isEmpty();

        AuctionSession first = auctionSessionRepository.findAll().get(0);
        assertThat(first.getTitle()).isEqualTo("云江春拍·瓷玉专场");
        assertThat(first.getStartTime()).isEqualTo(LocalDateTime.of(2027, 6, 1, 10, 0));
        assertThat(first.getEndTime()).isEqualTo(LocalDateTime.of(2027, 6, 1, 18, 0));
        assertThat(first.getStatus()).isEqualTo("SCHEDULED");
        assertThat(first.getCreatedAt()).isNotNull();
    }

    /**
     * 【文章 27-16】插入往返：status 不在 INSERT 列清单，读回必须是
     * DB 默认值 SCHEDULED——验证"应用装配列"与"数据库默认列"分工正确。
     * 业务作用：新建场次默认待开拍，无需应用层显式赋状态，
     * 少写一列就少一个"忘赋值导致状态 NULL"的事故面。
     */
    @Test
    void insertDefaultsStatusToScheduled() {
        AuctionSession session = new AuctionSession();
        session.setTitle("测试场次·秋拍杂项专场");
        session.setStartTime(LocalDateTime.of(2027, 9, 1, 10, 0));
        session.setEndTime(LocalDateTime.of(2027, 9, 1, 18, 0));

        long id = auctionSessionRepository.insert(session);
        assertThat(id).isPositive();

        AuctionSession back = auctionSessionRepository.findById(id).orElseThrow();
        assertThat(back.getTitle()).isEqualTo("测试场次·秋拍杂项专场");
        assertThat(back.getStartTime()).isEqualTo(LocalDateTime.of(2027, 9, 1, 10, 0));
        assertThat(back.getEndTime()).isEqualTo(LocalDateTime.of(2027, 9, 1, 18, 0));
        assertThat(back.getStatus()).isEqualTo("SCHEDULED");
        assertThat(back.getCreatedAt()).isNotNull();
    }

    /**
     * 【文章 27-16】状态推进：影响行数断言（存在=1，不存在=0）。
     * 业务作用：状态推进行数语义探针（RUNNING 为任意测试值，非实现状态名；
     * 实现口径由落槌置 ENDED）；返回 0 说明场次已被删/并发
     * 处理过，调用方必须检查返回值而不是盲目继续。
     * 语法点：jdbc.update 返回 int 影响行数，是幂等判定的直接依据。
     */
    @Test
    void updateStatusAffectedRows() {
        long id = auctionSessionRepository.findAll().get(0).getId();

        assertThat(auctionSessionRepository.updateStatus(id, "RUNNING")).isEqualTo(1);
        assertThat(auctionSessionRepository.findById(id).orElseThrow().getStatus())
                .isEqualTo("RUNNING");

        assertThat(auctionSessionRepository.updateStatus(999_999L, "RUNNING")).isZero();
    }
}