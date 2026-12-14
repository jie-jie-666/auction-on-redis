package com.example.gavel.repository;

import com.example.gavel.entity.Venue;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.jdbc.JdbcTest;
import org.springframework.context.annotation.Import;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【文章 27-16】VenueRepository 切片测试：场馆 CRUD 与坐标精度实证。
 *
 * <p>验证什么：种子基线 4 场馆、插入往返（生成键 + 经纬度六位小数
 * 精度无损）、查空 Optional 语义。
 *
 * <p>语法机制：@JdbcTest 切片 + replace=NONE + @Import 三注解分工
 * 详见 UserRepositoryTest 类注释；每方法事务回滚保种子；
 * 生成键只断言正数（H2 自增序列不回滚）。
 *
 * <p>业务背景：M3 用 findAll 预热 GEO 集合（VENUE_GEO，member=venueId），
 * GEOSEARCH 命中后 findById 回查名称/地址。坐标精度必须钉死：
 * DECIMAL(10,6) 六位小数约 0.1 米精度，若 JDBC 映射经 double 中转
 * 会引入末位漂移——本测试用 scale()==6 断言读回仍是精确十进制。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：场馆 CRUD 与坐标精度契约——种子 4 场馆基线、
 *       插入往返（生成键+经纬度六位小数精度无损）、查空 Optional
 *       语义（GEO 成员与 DB 短暂不一致时回查空是正常分支）。</li>
 *   <li><b>②怎么测</b>：@JdbcTest 切片+事务回滚（三注解分工详见
 *       UserRepositoryTest）；坐标用虚构值 120.123456/30.654321，
 *       isEqualByComparingTo 比数值 + scale()==6 断言标度双证据；
 *       种子行全字段读回（行数是公共契约与 H2SchemaSmokeTest 同步）。</li>
 *   <li><b>③为什么可以这样测</b>：scale()==6 证明 DECIMAL(10,6)→
 *       getBigDecimal 全程十进制直达——若经 double 中转，末位漂移
 *       会被数值/标度断言捕获（精度契约是精确断言非容忍窗口）；
 *       六位小数约 0.1 米精度是 M3 GEO 附近搜索正确的前提（GEOADD
 *       经度在前纬度在后，读回无损才能正确入集合）；查空对应
 *       「场馆刚删但 GEO 未清」的正常分支，上层跳过而非 NPE。</li>
 * </ul>
 */
@JdbcTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import(VenueRepository.class)
class VenueRepositoryTest {

    private final VenueRepository venueRepository;

    /** 【文章 27-16】构造器注入：测试构造器必须显式 @Autowired（见 UserRepositoryTest） */
    @Autowired
    VenueRepositoryTest(VenueRepository venueRepository) {
        this.venueRepository = venueRepository;
    }

    /**
     * 【文章 27-16】种子基线：4 个虚构场馆（云江市），首行全字段读回。
     * 业务作用：GEO 预热的数据源契约——行数是公共契约，
     * 任何模块改 data.sql 都必须同步更新这里与 H2SchemaSmokeTest。
     * 语法点：经纬度 isEqualByComparingTo 只比数值不比标度。
     */
    @Test
    void seedBaseline() {
        assertThat(venueRepository.findAll()).hasSize(4);

        Venue first = venueRepository.findAll().get(0);
        assertThat(first.getName()).isEqualTo("云江国际会议中心");
        assertThat(first.getAddress()).isEqualTo("云江市滨江大道 88 号");
        assertThat(first.getLongitude()).isEqualByComparingTo("120.152300");
        assertThat(first.getLatitude()).isEqualByComparingTo("30.241500");
    }

    /**
     * 【文章 27-16】插入往返 + 精度断言：建场馆路径。
     * 业务作用：插入成功后 M3 立即 GEOADD（经度在前纬度在后，
     * member=生成 id）；读回坐标必须与写入完全等值。
     * 语法点：scale()==6 证明 DECIMAL(10,6) → getBigDecimal 全程
     * 十进制直达，没有经过 double 中转丢精度。
     */
    @Test
    void insertRoundTripKeepsCoordinatePrecision() {
        Venue venue = new Venue();
        venue.setName("测试预展厅");
        venue.setAddress("云江市测试路 1 号");
        venue.setLongitude(new BigDecimal("120.123456"));
        venue.setLatitude(new BigDecimal("30.654321"));

        long id = venueRepository.insert(venue);
        assertThat(id).isPositive();

        Venue back = venueRepository.findById(id).orElseThrow();
        assertThat(back.getName()).isEqualTo("测试预展厅");
        assertThat(back.getAddress()).isEqualTo("云江市测试路 1 号");
        assertThat(back.getLongitude()).isEqualByComparingTo("120.123456");
        assertThat(back.getLatitude()).isEqualByComparingTo("30.654321");
        assertThat(back.getLongitude().scale()).isEqualTo(6);
        assertThat(back.getLatitude().scale()).isEqualTo(6);
    }

    /**
     * 【文章 27-16】查空语义：GEO 成员与数据库短暂不一致时
     * （场馆刚删但 GEO 未清）回查返回 empty，上层跳过该结果而非 NPE。
     */
    @Test
    void findByIdMissingReturnsEmpty() {
        assertThat(venueRepository.findById(999_999L)).isEmpty();
    }
}