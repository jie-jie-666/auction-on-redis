package com.example.gavel.repository;

import com.example.gavel.entity.GavelUser;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

import java.sql.PreparedStatement;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/**
 * 【文章 27-16】竞买人账号仓储：gavel_user 表的唯一数据访问入口。
 *
 * <p>业务作用：M4 认证模块按 username 查账号做 BCrypt 校验，
 * 出价/订单模块按 id 回查竞买人昵称。收敛为单一仓储后，
 * SQL 只在这里出现——改表结构只改一处，模块不感知 SQL 细节。
 *
 * <p>语法机制：@Repository 是 @Component 的语义化特化，被组件扫描注册为 Bean，
 * 并享受持久层异常翻译（SQLException→DataAccessException 体系）。
 * 构造器注入 JdbcTemplate + final 字段：依赖在构造期一次给齐、不可变，
 * 不存在字段注入的"半初始化对象"窗口，也便于纯 JUnit 手动 new 测试。
 * 手写 RowMapper 而非 BeanPropertyRowMapper：列名→字段的映射显式可见，
 * 下划线转驼峰的隐式规则出错时难以排查，生产级代码宁可多写几行换确定性。
 */
@Repository
public class UserRepository {

    /** 查询列清单常量：SELECT 共用，避免各处手写列名漂移（漏列/错列静默丢字段） */
    private static final String COLUMNS =
            "id, username, password_hash, nickname, created_at";

    /**
     * 【文章 27-16】手写行映射器：ResultSet 一行 → GavelUser 一个对象。
     * 语法细节：rs.getObject("created_at", LocalDateTime.class) 是 JDBC 4.2
     * 的 java.time 原生映射，比 getTimestamp().toLocalDateTime() 少一次中间对象，
     * 且 NULL 列直接返回 null 不会 NPE；getLong 对 NOT NULL 主键安全。
     * 声明为 static final：无状态、线程安全、全仓储复用一份。
     */
    private static final RowMapper<GavelUser> ROW_MAPPER = (rs, rowNum) -> {
        GavelUser user = new GavelUser();
        user.setId(rs.getLong("id"));
        user.setUsername(rs.getString("username"));
        user.setPasswordHash(rs.getString("password_hash"));
        // nickname 可空：getString 对 NULL 列天然返回 null，无需 wasNull 判断
        user.setNickname(rs.getString("nickname"));
        user.setCreatedAt(rs.getObject("created_at", LocalDateTime.class));
        return user;
    };

    /** 唯一依赖：Spring 的 JDBC 门面，连接获取/语句创建/异常翻译/资源关闭全由它兜底 */
    private final JdbcTemplate jdbc;

    /** 【文章 27-16】构造器注入：单构造器 Spring 自动装配，final 保证依赖不可变 */
    public UserRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 【文章 27-16】按主键查账号。
     * 返回 Optional 而非 null：查无此人是正常业务分支（令牌里的 userId 失效），
     * Optional 强迫调用方显式处理空值，杜绝 NPE 散落各处。
     * query 返回 List 后取首元素：主键查询至多一行，语义与 findFirst 吻合。
     */
    public Optional<GavelUser> findById(long id) {
        return jdbc.query("SELECT " + COLUMNS + " FROM gavel_user WHERE id = ?",
                ROW_MAPPER, id).stream().findFirst();
    }

    /**
     * 【文章 27-16】按登录名查账号：M4 登录校验的主路径。
     * username 有 UNIQUE 约束，至多一行；查无返回 empty 由上层翻译为"账号或密码错误"
     * （不区分"账号不存在/密码错"，防账号枚举探测）。
     */
    public Optional<GavelUser> findByUsername(String username) {
        return jdbc.query("SELECT " + COLUMNS + " FROM gavel_user WHERE username = ?",
                ROW_MAPPER, username).stream().findFirst();
    }

    /** 【文章 27-16】全量账号：管理/测试场景用；按 id 升序保证输出确定性 */
    public List<GavelUser> findAll() {
        return jdbc.query("SELECT " + COLUMNS + " FROM gavel_user ORDER BY id", ROW_MAPPER);
    }

    /**
     * 【文章 27-16】注册新账号，返回数据库生成的主键。
     *
     * <p>生成键的既有坑（必须指定列名）：prepareStatement(sql, new String[]{"id"})
     * 显式声明"只回填 id 列"。若用 Statement.RETURN_GENERATED_KEYS 泛化写法，
     * H2 MySQL 模式会把带 DEFAULT 的列（如 created_at）也当生成键返回，
     * KeyHolder.getKey() 拿到多列时抛 InvalidDataAccessApiUsageException，
     * 或取到错误列的值——指定列名数组两端（H2/MySQL）行为一致。
     *
     * <p>created_at 不出现在 INSERT 列清单：交给数据库 DEFAULT CURRENT_TIMESTAMP，
     * 时间以服务端为准，客户端传值可伪造。
     * PreparedStatementCreator lambda 里 setString 占位符从 1 起（JDBC 历史约定），
     * 参数化绑定天然防 SQL 注入——绝不拼接用户输入进 SQL 文本。
     */
    public long insert(GavelUser user) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            PreparedStatement ps = connection.prepareStatement(
                    "INSERT INTO gavel_user (username, password_hash, nickname) VALUES (?, ?, ?)",
                    new String[]{"id"});
            ps.setString(1, user.getUsername());
            ps.setString(2, user.getPasswordHash());
            ps.setString(3, user.getNickname());
            return ps;
        }, keyHolder);
        // getKey() 取唯一生成键列；Number→long 拆箱，主键必非空
        return keyHolder.getKey().longValue();
    }
}