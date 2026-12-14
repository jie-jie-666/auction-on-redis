package com.example.gavel.entity;

import java.time.LocalDateTime;

/**
 * 【文章 27-16】拍品分类实体：与 schema.sql 的 lot_category 表逐列对应。
 *
 * <p>业务作用：拍品的类目树（瓷器/书画/玉器/杂项）。M1 的分类树缓存
 * （LOT_CATEGORY 键）与按类浏览都以它为数据源；parentId 支持多级类目，
 * 当前种子是一级四分类，结构上保留树形演进能力。
 *
 * <p>形态决策（实测记录）：record 隐式 final 会被 NON_FINAL 默认类型策略
 * 跳过 @class 指纹，缓存无类型读回失败（详见 GavelUser 类注释与
 * EntityJacksonRoundTripTest），故采用非 final POJO。
 *
 * <p>语法机制：无参构造 + getter/setter 是 Jackson 标准绑定形态；
 * 字段类型与 JDBC 列严格对应：BIGINT→Long、INT→Integer、
 * TIMESTAMP→LocalDateTime（JDBC 4.2 原生支持 java.time 映射）。
 */
public class LotCategory {

    /** 分类主键（BIGINT AUTO_INCREMENT）：LOT_CATEGORY 缓存键的业务后缀，插入前 null 由库生成 */
    private Long id;

    /** 分类名（VARCHAR(64)）：如"瓷器"，对外展示与检索用 */
    private String name;

    /** 父分类 id（BIGINT DEFAULT 0）：0 表示根分类——用 0 而非 NULL 作根标记，查根列表 WHERE parent_id=0 即可，免去 IS NULL 分支 */
    private Long parentId;

    /** 展示排序（INT DEFAULT 0）：越小越靠前；同层分类稳定排序，避免数据库返回顺序漂移导致前端类目忽前忽后 */
    private Integer sortOrder;

    /** 创建时间（TIMESTAMP DEFAULT CURRENT_TIMESTAMP）：数据库默认值生成，插入时不赋值 */
    private LocalDateTime createdAt;

    /** 【文章 27-16】无参构造：Jackson 反序列化先 new 空对象再逐字段 set，缺它则 JSON 还原失败 */
    public LotCategory() {
    }

    /** 【文章 27-16】主键访问器：拼分类缓存键 LOT_CATEGORY + id */
    public Long getId() {
        return id;
    }

    /** 【文章 27-16】主键设置器：RowMapper 回填生成键用 */
    public void setId(Long id) {
        this.id = id;
    }

    /** 【文章 27-16】分类名访问器：类目树展示文本 */
    public String getName() {
        return name;
    }

    /** 【文章 27-16】分类名设置器：建类/RowMapper 装配用 */
    public void setName(String name) {
        this.name = name;
    }

    /** 【文章 27-16】父分类访问器：M1 在内存按 parentId 分组建树（groupBy） */
    public Long getParentId() {
        return parentId;
    }

    /** 【文章 27-16】父分类设置器：0=根分类，非 0=挂在对应父类下 */
    public void setParentId(Long parentId) {
        this.parentId = parentId;
    }

    /** 【文章 27-16】排序访问器：同层类目按它升序输出 */
    public Integer getSortOrder() {
        return sortOrder;
    }

    /** 【文章 27-16】排序设置器：运营调整展示顺序用 */
    public void setSortOrder(Integer sortOrder) {
        this.sortOrder = sortOrder;
    }

    /** 【文章 27-16】创建时间访问器：类目审计信息 */
    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    /** 【文章 27-16】创建时间设置器：RowMapper 从数据库默认值列读回 */
    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }
}