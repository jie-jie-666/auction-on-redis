package com.example.gavel.repository;

import com.example.gavel.entity.LotCategory;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.jdbc.JdbcTest;
import org.springframework.context.annotation.Import;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【文章 27-16】LotCategoryRepository 切片测试：分类树 CRUD 往返实证。
 *
 * <p>验证什么：种子基线 4 个根分类、按 parent_id 查子分类（分类树
 * 逐层展开的主路径）、插入子分类往返（生成键 + DB 默认 created_at）、
 * 查空 Optional 语义。
 *
 * <p>语法机制：@JdbcTest 切片 + replace=NONE 保留 H2 MySQL 模式 +
 * @Import 显式导入仓储（切片不组件扫描 @Repository），三注解分工
 * 详见 UserRepositoryTest 类注释；每方法事务回滚保种子，
 * 生成键只断言正数（H2 自增序列不回滚）。
 *
 * <p>业务背景：分类树用 parent_id=0 表示根（不用 NULL——NULL 比较
 * 语义特殊，=0 是确定性等值查询）；M1 分类树缓存（LOT_CATEGORY 键）
 * 的回源数据全部来自本仓储。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：分类树 CRUD 契约——种子 4 根分类、按 parent_id
 *       查子分类（分类树逐层展开主路径）、插入子分类往返（生成键+
 *       DB 默认 created_at）、查空 Optional 语义。</li>
 *   <li><b>②怎么测</b>：@JdbcTest 切片+事务回滚（三注解分工详见
 *       UserRepositoryTest）；parentId 取种子首行真实 id 不硬编码；
 *       插入后 findByParentId 必查到新节点（父子关联写入验证）；
 *       不存在父 id（999999）断言空列表。</li>
 *   <li><b>③为什么可以这样测</b>：parent_id=0 表根而非 NULL 是建模
 *       决策——NULL 比较语义特殊（=NULL 恒 unknown），=0 是确定性
 *       等值查询，测试钉死这一决策；关联 id 取种子真实行而非硬编码
 *       1，对自增重置/种子变化更稳健；分类树是 M1 分类缓存
 *       （LOT_CATEGORY 键）的回源数据，父子关联正确是缓存正确的前提；
 *       事务回滚保种子，精确行数断言合法。</li>
 * </ul>
 */
@JdbcTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import(LotCategoryRepository.class)
class LotCategoryRepositoryTest {

    private final LotCategoryRepository lotCategoryRepository;

    /** 【文章 27-16】构造器注入：测试构造器必须显式 @Autowired（见 UserRepositoryTest） */
    @Autowired
    LotCategoryRepositoryTest(LotCategoryRepository lotCategoryRepository) {
        this.lotCategoryRepository = lotCategoryRepository;
    }

    /**
     * 【文章 27-16】种子基线 + 根分类检索：findAll 与 findByParentId(0)。
     * 业务作用：首页分类导航渲染根分类列表；sort_order 决定展示顺序。
     * 语法点：List 断言 hasSize；取首行用 get(0)（ORDER BY id 保证确定性）。
     */
    @Test
    void seedBaselineAndRootCategories() {
        List<LotCategory> all = lotCategoryRepository.findAll();
        assertThat(all).hasSize(4);

        LotCategory first = all.get(0);
        assertThat(first.getName()).isEqualTo("瓷器");
        assertThat(first.getParentId()).isZero();
        assertThat(first.getSortOrder()).isEqualTo(1);
        assertThat(first.getCreatedAt()).isNotNull();

        // 种子全是根分类：parent_id=0 查出 4 行；不存在的父 id 查出空列表
        assertThat(lotCategoryRepository.findByParentId(0L)).hasSize(4);
        assertThat(lotCategoryRepository.findByParentId(999_999L)).isEmpty();
    }

    /**
     * 【文章 27-16】插入子分类往返：分类树第二层的建节点路径。
     * 业务作用：运营给"瓷器"加子类"青花瓷"，前台按父 id 展开子层。
     * 语法点：parentId 取种子首行真实 id（不硬编码），插入后
     * findByParentId 必须能查到新节点——验证父子关联写入正确。
     */
    @Test
    void insertChildCategoryRoundTrip() {
        long parentId = lotCategoryRepository.findAll().get(0).getId();

        LotCategory child = new LotCategory();
        child.setName("青花瓷");
        child.setParentId(parentId);
        child.setSortOrder(1);

        long id = lotCategoryRepository.insert(child);
        assertThat(id).isPositive();

        LotCategory back = lotCategoryRepository.findById(id).orElseThrow();
        assertThat(back.getName()).isEqualTo("青花瓷");
        assertThat(back.getParentId()).isEqualTo(parentId);
        assertThat(back.getSortOrder()).isEqualTo(1);
        assertThat(back.getCreatedAt()).isNotNull();

        assertThat(lotCategoryRepository.findByParentId(parentId))
                .extracting(LotCategory::getName)
                .containsExactly("青花瓷");
    }

    /** 【文章 27-16】查空语义：不存在的主键返回 empty，上层翻译为"分类不存在" */
    @Test
    void findByIdMissingReturnsEmpty() {
        assertThat(lotCategoryRepository.findById(999_999L)).isEmpty();
    }
}