package com.example.gavel.repository;

import com.example.gavel.entity.LotCategory;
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
 * 【文章 27-16】拍品分类仓储：lot_category 表的唯一数据访问入口。
 *
 * <p>业务作用：M1 分类树缓存的数据源——启动/失效时从这里全量拉取，
 * 在内存按 parentId 分组建树后整体写入 LOT_CATEGORY 缓存。
 * 分类是低频变更、高频读取的典型字典数据，最适合整表缓存。
 *
 * <p>语法机制：@Repository 组件扫描注册 + 持久层异常翻译；
 * 构造器注入 JdbcTemplate、final 字段不可变；手写 RowMapper 显式映射
 * 下划线列名→驼峰字段，杜绝隐式转换规则出错时的静默丢字段。
 */
@Repository
public class LotCategoryRepository {

    /** 查询列清单常量：与 schema.sql 列一一对应，SELECT 共用防漂移 */
    private static final String COLUMNS =
            "id, name, parent_id, sort_order, created_at";

    /**
     * 【文章 27-16】手写行映射器：ResultSet 一行 → LotCategory。
     * parent_id/sort_order 用 getLong/getInt：NOT NULL（有 DEFAULT）列安全；
     * created_at 走 JDBC 4.2 的 getObject(col, LocalDateTime.class) 原生 java.time 映射。
     * static final 无状态复用，线程安全。
     */
    private static final RowMapper<LotCategory> ROW_MAPPER = (rs, rowNum) -> {
        LotCategory category = new LotCategory();
        category.setId(rs.getLong("id"));
        category.setName(rs.getString("name"));
        category.setParentId(rs.getLong("parent_id"));
        category.setSortOrder(rs.getInt("sort_order"));
        category.setCreatedAt(rs.getObject("created_at", LocalDateTime.class));
        return category;
    };

    /** 唯一依赖：JDBC 门面，资源关闭/异常翻译全由它兜底 */
    private final JdbcTemplate jdbc;

    /** 【文章 27-16】构造器注入：单构造器自动装配，final 不可变 */
    public LotCategoryRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 【文章 27-16】按主键查分类：详情回查与缓存键后缀校验用。
     * Optional 表达"可能不存在"，调用方必须显式处理空分支。
     */
    public Optional<LotCategory> findById(long id) {
        return jdbc.query("SELECT " + COLUMNS + " FROM lot_category WHERE id = ?",
                ROW_MAPPER, id).stream().findFirst();
    }

    /**
     * 【文章 27-16】全量分类：M1 建类目树的输入。
     * ORDER BY sort_order, id：先按运营排序、同序按 id 稳定 tie-break——
     * 不加 ORDER BY 时数据库返回顺序不保证，缓存内容会随执行计划漂移。
     */
    public List<LotCategory> findAll() {
        return jdbc.query("SELECT " + COLUMNS + " FROM lot_category ORDER BY sort_order, id",
                ROW_MAPPER);
    }

    /**
     * 【文章 27-16】按父分类查子分类：parentId=0 取根分类列表。
     * 用 0 而非 NULL 作根标记（schema 约定），WHERE 等值比较免去 IS NULL 分支，
     * 索引友好且语义直白。
     */
    public List<LotCategory> findByParentId(long parentId) {
        return jdbc.query("SELECT " + COLUMNS
                        + " FROM lot_category WHERE parent_id = ? ORDER BY sort_order, id",
                ROW_MAPPER, parentId);
    }

    /**
     * 【文章 27-16】新建分类，返回生成主键。
     * prepareStatement(sql, new String[]{"id"}) 显式指定生成键列名——
     * H2 MySQL 模式泛化 RETURN_GENERATED_KEYS 会把 DEFAULT 列当生成键返回（既有坑），
     * 指定列名后 H2/MySQL 行为一致。created_at 交给数据库默认值。
     */
    public long insert(LotCategory category) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            PreparedStatement ps = connection.prepareStatement(
                    "INSERT INTO lot_category (name, parent_id, sort_order) VALUES (?, ?, ?)",
                    new String[]{"id"});
            ps.setString(1, category.getName());
            ps.setLong(2, category.getParentId());
            ps.setInt(3, category.getSortOrder());
            return ps;
        }, keyHolder);
        return keyHolder.getKey().longValue();
    }
}