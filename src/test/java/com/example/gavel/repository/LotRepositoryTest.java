package com.example.gavel.repository;

import com.example.gavel.entity.Lot;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.jdbc.JdbcTest;
import org.springframework.context.annotation.Import;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【文章 27-16】LotRepository 切片测试：全平台最热表的 CRUD 与三个单列更新实证。
 *
 * <p>验证什么：种子基线 8 拍品、场次/分类两条关联检索（索引路径）、
 * 插入往返（11 列 RowMapper 无漂移 + status 默认 ON_VIEW）、
 * updateCurrentPrice/updateStatus/updateRandomCode 各自影响行数与读回。
 *
 * <p>语法机制：@JdbcTest 切片 + replace=NONE + @Import 三注解分工
 * 详见 UserRepositoryTest 类注释；每方法事务回滚保种子；
 * 生成键只断言正数（H2 自增序列不回滚）。
 *
 * <p>断言纪律（金额专用）：BigDecimal 断言一律 isEqualByComparingTo
 * 而非 isEqualTo——后者连标度一起比（8000.0 与 8000.00 判不等），
 * 而 DECIMAL(12,2) 读回标度固定 2，比较语义只关心数值。
 * 这正是实体注释强调"金额比较用 compareTo"的测试侧呼应。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：全平台最热表的 CRUD 与三个单列更新——种子
 *       8 拍品、场次/分类关联检索（索引路径）、11 列 RowMapper 无漂移+
 *       status 默认 ON_VIEW、updateCurrentPrice/updateStatus/
 *       updateRandomCode 各自影响行数与互不串列。</li>
 *   <li><b>②怎么测</b>：@JdbcTest 切片+事务回滚（三注解分工详见
 *       UserRepositoryTest）；金额一律 isEqualByComparingTo；description
 *       可空列写 null 读回必 null；两次单列更新后读回验证旧列不被
 *       覆盖（状态更新后短码更新，状态仍 BIDDING）；不存在 id 断言 0。</li>
 *   <li><b>③为什么可以这样测</b>：isEqualByComparingTo 只比数值不比
 *       标度是合法宽容——DECIMAL(12,2) 读回标度固定 2，金额契约关心
 *       数值不关心尾零个数（double 中转丢精度仍会被数值不等捕获）；
 *       单列 UPDATE 的写面纪律（不串列）用「更新后读回旧列」钉死；
 *       影响行数 0 必查与落槌 int 必查纪律同源；查空是布隆误判放行
 *       后的正常分支（空值缓存防穿透契约的前提）；事务回滚保种子，
 *       精确断言合法。</li>
 * </ul>
 */
@JdbcTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import(LotRepository.class)
class LotRepositoryTest {

    private final LotRepository lotRepository;

    /** 【文章 27-16】构造器注入：测试构造器必须显式 @Autowired（见 UserRepositoryTest） */
    @Autowired
    LotRepositoryTest(LotRepository lotRepository) {
        this.lotRepository = lotRepository;
    }

    /**
     * 【文章 27-16】种子基线 + 关联检索：场次维度 4 件、分类维度 2 件。
     * 业务作用：M1 场次索引（SESSION_INDEX）回源走 findBySessionId；
     * 按类浏览走 findByCategoryId。首件拍品全字段读回验证 11 列映射。
     * 语法点：关联 id 从首行实体取（不硬编码），金额 isEqualByComparingTo。
     */
    @Test
    void seedBaselineAndRelationQueries() {
        assertThat(lotRepository.findAll()).hasSize(8);

        Lot first = lotRepository.findAll().get(0);
        assertThat(first.getTitle()).isEqualTo("青釉缠枝莲纹瓶");
        assertThat(first.getStartPrice()).isEqualByComparingTo("8000.00");
        // 预展期无出价：当前价=起拍价（种子契约）
        assertThat(first.getCurrentPrice()).isEqualByComparingTo("8000.00");
        assertThat(first.getStatus()).isEqualTo("ON_VIEW");
        assertThat(first.getRandomCode()).isEqualTo("GV270001");
        assertThat(first.getCreatedAt()).isNotNull();
        assertThat(first.getUpdatedAt()).isNotNull();

        assertThat(lotRepository.findBySessionId(first.getSessionId())).hasSize(4);
        assertThat(lotRepository.findByCategoryId(first.getCategoryId())).hasSize(2);
    }

    /**
     * 【文章 27-16】插入往返：建拍品路径，status/时间列走 DB 默认值。
     * 业务作用：M1 建拍品后立即按生成 id 读回并预热缓存；
     * current_price 初始= start_price 是应用装配的业务约定（DB 不管）。
     * 语法点：description 可空列写 null 读回也必须是 null（getString 语义）。
     */
    @Test
    void insertRoundTripAndDefaults() {
        Lot seed = lotRepository.findAll().get(0);

        Lot lot = new Lot();
        lot.setSessionId(seed.getSessionId());
        lot.setCategoryId(seed.getCategoryId());
        lot.setTitle("测试拍品·青花小碗");
        lot.setDescription(null);
        lot.setStartPrice(new BigDecimal("1000.00"));
        lot.setCurrentPrice(new BigDecimal("1000.00"));
        lot.setRandomCode("GVTEST01");

        long id = lotRepository.insert(lot);
        assertThat(id).isPositive();

        Lot back = lotRepository.findById(id).orElseThrow();
        assertThat(back.getTitle()).isEqualTo("测试拍品·青花小碗");
        assertThat(back.getDescription()).isNull();
        assertThat(back.getStartPrice()).isEqualByComparingTo("1000.00");
        assertThat(back.getCurrentPrice()).isEqualByComparingTo("1000.00");
        assertThat(back.getStatus()).isEqualTo("ON_VIEW");
        assertThat(back.getRandomCode()).isEqualTo("GVTEST01");
        assertThat(back.getCreatedAt()).isNotNull();
        assertThat(back.getUpdatedAt()).isNotNull();
    }

    /**
     * 【文章 27-16】推进当前价：出价落库后的价格同步路径。
     * 业务作用：M2 锁内校验通过后调用；updated_at 由 CURRENT_TIMESTAMP
     * 刷新，M1 据此判断缓存陈旧度。不存在 id 返回 0，调用方必须检查。
     */
    @Test
    void updateCurrentPriceAffectedRows() {
        long id = lotRepository.findAll().get(0).getId();

        assertThat(lotRepository.updateCurrentPrice(id, new BigDecimal("9500.00"))).isEqualTo(1);
        Lot back = lotRepository.findById(id).orElseThrow();
        assertThat(back.getCurrentPrice()).isEqualByComparingTo("9500.00");
        assertThat(back.getUpdatedAt()).isNotNull();

        assertThat(lotRepository.updateCurrentPrice(999_999L, new BigDecimal("1.00"))).isZero();
    }

    /**
     * 【文章 27-16】状态推进与短码轮换：两个单列更新各自验证。
     * 业务作用：落槌置 DEAL（与订单同事务由 M3 编排）；疑似被爬时
     * 轮换 random_code——RANDOM_CODE+lotId→randomCode 映射键（lotId→码），
     * 换码时键名不变、由 M1 用新码 SET 覆盖值；预热优先用 DB 现值。
     * 语法点：两次更新后读回，验证互不串列——单列 UPDATE 的写面纪律。
     */
    @Test
    void updateStatusAndRandomCodeAffectedRows() {
        long id = lotRepository.findAll().get(0).getId();

        assertThat(lotRepository.updateStatus(id, "BIDDING")).isEqualTo(1);
        assertThat(lotRepository.findById(id).orElseThrow().getStatus()).isEqualTo("BIDDING");

        assertThat(lotRepository.updateRandomCode(id, "GVNEW001")).isEqualTo(1);
        Lot back = lotRepository.findById(id).orElseThrow();
        assertThat(back.getRandomCode()).isEqualTo("GVNEW001");
        // 状态更新不被短码更新覆盖：仍是 BIDDING
        assertThat(back.getStatus()).isEqualTo("BIDDING");

        assertThat(lotRepository.updateStatus(999_999L, "DEAL")).isZero();
        assertThat(lotRepository.updateRandomCode(999_999L, "GVNONE")).isZero();
    }

    /** 【文章 27-16】查空语义：布隆过滤器误判放行后查空是正常分支（空值缓存防穿透） */
    @Test
    void findByIdMissingReturnsEmpty() {
        assertThat(lotRepository.findById(999_999L)).isEmpty();
    }
}