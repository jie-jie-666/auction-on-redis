package com.example.gavel.repository;

import com.example.gavel.entity.GavelUser;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.jdbc.JdbcTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DuplicateKeyException;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 【文章 27-16】UserRepository 切片测试：gavel_user 表 CRUD 往返实证。
 *
 * <p>验证什么：种子基线 3 行、按用户名检索（登录主路径）、插入往返
 * （生成键回填 + DB 默认值 created_at）、查空 Optional 语义、
 * UNIQUE 约束兜底（重复用户名必须被数据库拒绝）。
 *
 * <p>语法机制（三个注解各管一件事，初学者逐个理解）：
 * <ol>
 *   <li>@JdbcTest：切片测试——只装配 DataSource/JdbcTemplate/事务管理，
 *       不启动 Web 层与 Redis，毫秒级完成；默认每个测试方法包在事务里
 *       且结束后回滚，种子数据零污染，测试间互不干扰。</li>
 *   <li>@AutoConfigureTestDatabase(replace=NONE)：保留 application.yml 的
 *       H2 URL（jdbc:h2:mem:gavel;MODE=MySQL）。默认 ANY 会换成随机内存库，
 *       丢掉 MODE=MySQL 语义——生成键行为、LIMIT 占位符都依赖该模式。</li>
 *   <li>@Import(UserRepository.class)：切片测试不做组件扫描，
 *       @Repository 注解的类不会被自动发现，必须显式导入被测仓储。
 *       漏掉它容器里没有 UserRepository Bean，构造器注入直接失败。</li>
 * </ol>
 *
 * <p>断言纪律：生成主键只断言 isPositive() 不断言精确值——
 * @JdbcTest 回滚的是行数据，H2 自增序列不回滚（序列取号即消耗），
 * 同一上下文里第二个测试插入拿到的 id 会比第一个大，精确值断言必脆。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：gavel_user 表 CRUD 契约——种子 3 行基线、
 *       按用户名检索（登录主路径）、插入生成键回填+DB 默认 created_at、
 *       查空 Optional 语义、UNIQUE 约束兜底（重复用户名必被数据库拒绝）。</li>
 *   <li><b>②怎么测</b>：@JdbcTest 切片+replace=NONE+@Import 三注解
 *       （分工见上）；每方法事务回滚保种子；插入用占位哈希（BCrypt
 *       真实匹配实证在 H2SchemaSmokeTest，职责不重叠）；重复用户名用
 *       assertThatThrownBy 断言 DuplicateKeyException（异常翻译体系）。</li>
 *   <li><b>③为什么可以这样测</b>：事务回滚让每方法起点恒为种子状态，
 *       精确行数断言合法；生成键只断言正数是对「非确定量」的合法
 *       宽容而非放松契约——H2 序列取号即消耗不回滚，精确值必脆；
 *       UNIQUE 约束必须在数据库层测：应用层「先查后插」存在并发
 *       窗口（两请求同时查到用户名空闲），防重最后防线只能由唯一
 *       索引兜底，本测试钉的就是这道兜底真能拦住。</li>
 * </ul>
 */
@JdbcTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import(UserRepository.class)
class UserRepositoryTest {

    private final UserRepository userRepository;

    /**
     * 【文章 27-16】构造器注入被测仓储：@Autowired 必须显式标注——
     * Spring 测试构造器默认不自动装配（与主代码单构造器规则不同），
     * 漏标报 No ParameterResolver registered（骨架期实测踩坑）。
     */
    @Autowired
    UserRepositoryTest(UserRepository userRepository) {
        this.userRepository = userRepository;
    }

    /**
     * 【文章 27-16】种子基线 + 用户名检索：登录模块的主检索路径实证。
     * 业务作用：M4 登录按 username 查用户再比对 BCrypt；查无此人
     * 必须返回 empty 走"用户名或密码错误"分支，而不是抛异常。
     * 语法点：Optional 断言用 isPresent()/isEmpty()，取值后再逐字段比对。
     */
    @Test
    void seedBaselineAndFindByUsername() {
        assertThat(userRepository.findAll()).hasSize(3);

        Optional<GavelUser> bidderA = userRepository.findByUsername("bidder_a");
        assertThat(bidderA).isPresent();
        GavelUser user = bidderA.get();
        assertThat(user.getNickname()).isEqualTo("竞买人甲");
        // BCrypt 摘要形态：$2a$10$ 前缀（算法版本+强度），绝不明文
        assertThat(user.getPasswordHash()).startsWith("$2a$10$");
        // created_at 由数据库 DEFAULT CURRENT_TIMESTAMP 生成，必非空
        assertThat(user.getCreatedAt()).isNotNull();

        assertThat(userRepository.findByUsername("不存在的人")).isEmpty();
    }

    /**
     * 【文章 27-16】插入往返：生成键回填 + 全字段读回等值 + DB 默认值。
     * 业务作用：注册链路写库后必须能按生成 id 立即读回（会话初始化依赖它）。
     * 语法点：insert 返回 long 生成键；RowMapper 读回的实体逐字段比对，
     * 验证"写入列清单"与"读取列清单"没有漂移。
     */
    @Test
    void insertRoundTripAndGeneratedKey() {
        GavelUser user = new GavelUser();
        user.setUsername("bidder_test");
        // 仓储测试只验 JDBC 映射，哈希用占位文本即可（BCrypt 实证在 H2SchemaSmokeTest）
        user.setPasswordHash("test-hash-placeholder");
        user.setNickname("测试竞买人");

        long id = userRepository.insert(user);
        // 序列不回滚，只断言正数（见类注释断言纪律）
        assertThat(id).isPositive();

        Optional<GavelUser> back = userRepository.findById(id);
        assertThat(back).isPresent();
        assertThat(back.get().getUsername()).isEqualTo("bidder_test");
        assertThat(back.get().getPasswordHash()).isEqualTo("test-hash-placeholder");
        assertThat(back.get().getNickname()).isEqualTo("测试竞买人");
        assertThat(back.get().getCreatedAt()).isNotNull();
        // 事务内可见：种子 3 + 新插 1（方法结束回滚，不影响其他测试）
        assertThat(userRepository.findAll()).hasSize(4);
    }

    /**
     * 【文章 27-16】查空语义：不存在的主键返回 Optional.empty 而非异常。
     * 业务作用：上层据此返回 404 语义；若仓储抛异常，每个调用点都得
     * try-catch，空值语义被破坏。999999 远超种子与测试插入的 id 范围。
     */
    @Test
    void findByIdMissingReturnsEmpty() {
        assertThat(userRepository.findById(999_999L)).isEmpty();
    }

    /**
     * 【文章 27-16】UNIQUE 约束兜底：重复用户名必须被数据库拒绝。
     * 业务作用：注册防重的最后防线——即使应用层"先查后插"存在并发窗口
     * （两个请求同时查到用户名空闲），数据库唯一索引也只放行一个。
     * 语法点：JdbcTemplate 内置异常翻译把 SQLException 转成
     * DuplicateKeyException（DataAccessException 体系），无需额外配置。
     */
    @Test
    void duplicateUsernameRejectedByUniqueConstraint() {
        GavelUser duplicate = new GavelUser();
        duplicate.setUsername("bidder_a");
        duplicate.setPasswordHash("test-hash-placeholder");
        duplicate.setNickname("冒名者");

        assertThatThrownBy(() -> userRepository.insert(duplicate))
                .isInstanceOf(DuplicateKeyException.class);
    }
}