package com.example.gavel;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.jdbc.JdbcTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【文章 27-16】H2 表结构与种子数据冒烟：schema.sql/data.sql 的实证。
 *
 * <p>验证什么：七张表建成、种子行数精确（3 用户/4 分类/2 场次/8 拍品/
 * 4 场馆/0 出价/0 订单）、BCrypt 哈希与演示密码真实匹配。
 * 模块 agent 的仓储测试都建立在这份种子数据上，行数契约必须先钉死。
 *
 * <p>语法机制：@JdbcTest 是切片测试——只装配 DataSource/JdbcTemplate/
 * 事务管理，不启动 Web 层与 Redis，毫秒级完成；默认每个测试方法事务回滚，
 * 测试间零污染。@AutoConfigureTestDatabase(replace=NONE) 保留 yml 里的
 * H2 MySQL 兼容模式 URL（默认 ANY 会换成随机内存库，丢掉 MODE=MySQL 语义）。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：schema.sql 七张表建成 + data.sql 种子行数公共
 *       契约（3 用户/4 分类/2 场次/8 拍品/4 场馆/0 出价/0 订单）+
 *       BCrypt 哈希与演示密码真实匹配（防手抄哈希抄错一位）。</li>
 *   <li><b>②怎么测</b>：@JdbcTest 切片（只装配 DataSource/JdbcTemplate/
 *       事务管理，不起 Web/Redis）+ replace=NONE 保留 MODE=MySQL；
 *       每方法事务回滚零污染；逐表 SELECT COUNT 精确断言；哈希用
 *       BCryptPasswordEncoder.matches 真实算法验证而非字符串比对。</li>
 *   <li><b>③为什么可以这样测</b>：行数是全部仓储测试共享的公共契约，
 *       必须先钉死（改 data.sql 须同步这里与各仓储测试，如
 *       VenueRepositoryTest 种子基线）；本类只读不写+事务回滚，无写入
 *       干扰，精确行数断言合法；BCrypt 每次加盐哈希不同，字符串比对
 *       必脆——matches 走真实算法（提取盐+重算比对）才是唯一正确验证
 *       方式；切片不启动 Redis/Web 是因为表结构与种子契约和它们无关，
 *       最轻装配即足够。</li>
 * </ul>
 */
@JdbcTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class H2SchemaSmokeTest {

    private final JdbcTemplate jdbc;

    /** 【文章 27-16】构造器注入 JdbcTemplate：切片容器提供的唯一数据访问入口 */
    @Autowired
    H2SchemaSmokeTest(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 【文章 27-16】种子行数契约：逐表 COUNT 断言。
     * 任何模块改 schema/data 都必须同步更新这里——行数是公共契约不是私有细节。
     */
    @Test
    void seedRowCountsMatchContract() {
        assertThat(count("gavel_user")).isEqualTo(3);
        assertThat(count("lot_category")).isEqualTo(4);
        assertThat(count("auction_session")).isEqualTo(2);
        assertThat(count("lot")).isEqualTo(8);
        assertThat(count("venue")).isEqualTo(4);
        assertThat(count("bid_record")).isZero();
        assertThat(count("deal_order")).isZero();
    }

    /**
     * 【文章 27-16】BCrypt 实证：data.sql 里的哈希必须真能匹配演示密码 123456。
     * 防止"手抄哈希抄错一位"导致后续认证模块全员登录失败。
     * 演示密码 123456 仅演示用，生产必须强随机。
     */
    @Test
    void bcryptHashMatchesDemoPassword() {
        String hash = jdbc.queryForObject(
                "SELECT password_hash FROM gavel_user WHERE username = ?",
                String.class, "bidder_a");
        assertThat(new BCryptPasswordEncoder().matches("123456", hash)).isTrue();
    }

    /** 【文章 27-16】COUNT 便捷方法：表名来自内部常量拼接，无注入面 */
    private long count(String table) {
        Long n = jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Long.class);
        return n == null ? 0 : n;
    }
}