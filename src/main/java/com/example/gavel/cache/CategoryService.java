package com.example.gavel.cache;

import com.example.gavel.common.BusinessException;
import com.example.gavel.entity.LotCategory;
import com.example.gavel.repository.LotCategoryRepository;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 【文章 27-16】分类服务：Spring Cache 注解式缓存的生产实现（策略三对照）。
 *
 * <p>四问框架：
 * <ul>
 *   <li><b>为什么用 Redis</b>：分类是全站每个页面都要读的字典数据，
 *       变更频率却极低（运营偶尔改名/调序）。把查询结果缓存进 Redis，
 *       读路径零 DB；与 LotCacheService 的手写 Cache-Aside 对照，
 *       这里用 Spring Cache 注解把"查缓存→未命中执行方法→写回缓存"
 *       的模板代码全部交给框架，业务方法只剩纯查询逻辑。</li>
 *   <li><b>利用 Redis 的什么性质</b>：① 内存速度；② 按缓存名独立 TTL
 *       （CacheConfig 给 lotCategory 配 1 小时，比详情 30 分钟更长——
 *       变更频率决定 TTL 长短）；③ DEL 原子失效——@CacheEvict 底层
 *       就是删键，多实例全局生效。</li>
 *   <li><b>怎么实现</b>：@Cacheable(value="lotCategory", key="#root.method.name")
 *       标在 findAll/buildTree 上——方法名即键后缀，两个方法各占一个键；
 *       @CacheEvict(allEntries=true) 标在 renameCategory 上——改名后
 *       清空本缓存名全部键（列表与树都含旧名，必须一起失效）。
 *       键全名 = CacheConfig 的 computePrefixWith(LOT_CATEGORY + 缓存名 + "::")
 *       + SpEL 键，如 gavel:lot:category:lotCategory::findAll。</li>
 *   <li><b>同等或更优替代</b>：手写 Cache-Aside（LotCacheService 模式）控制力
 *       更强（可自定义哨兵/布隆/逻辑过期），但模板代码多；注解式在
 *       "纯查询结果缓存"场景效果同等且代码更省，是更优选择。
 *       边界：null 结果默认也会被缓存（RedisCacheConfiguration 缺省允许
 *       缓存 null，防穿透；需排除时用 unless="#result == null"），
 *       且注解基于 AOP 代理——同类内部自调用绕过代理不生效，
 *       所以 buildTree 不复用本类 findAll 方法而是直接查仓储。</li>
 * </ul>
 *
 * <p>SpEL key 逐行解读（key = "#root.method.name"）：
 * <ul>
 *   <li>{@code #root}：SpEL 求值上下文的根对象（CacheExpressionRootObject），
 *       框架注入，携带 method/target/args/caches 等元数据；</li>
 *   <li>{@code .method}：根对象的 method 属性 = 当前被拦截的 java.lang.reflect.Method；</li>
 *   <li>{@code .name}：方法名字符串——findAll 方法求值为 "findAll"，
 *       buildTree 求值为 "buildTree"。无参方法用方法名做键最简单且无碰撞；
 *       有参方法应改用 "#参数名"（如 "#categoryId"），否则不同参数共享一键会串数据。</li>
 * </ul>
 *
 * <p>语法机制：@Cacheable 由 CacheInterceptor（AOP 环绕通知）驱动——
 * 先按 key 查 Cache.get，命中直接返回不执行方法体；未命中执行方法体，
 * 返回值经 RedisCacheWriter 写入 Redis。@CacheEvict 默认在方法<b>成功返回后</b>
 * 执行删除（beforeInvocation=false）——方法抛异常时不删缓存，
 * 避免"更新失败却把缓存清了"造成无谓回源。
 */
@Service
public class CategoryService {

    /**
     * 缓存名常量：@Cacheable/@CacheEvict 的 value 与 CacheConfig 的
     * 按名 TTL 配置共用本常量——散落字符串一旦拼错，TTL 配置静默落空
     * （落到 defaultCacheConfig），键前缀也会漂移。
     */
    public static final String CACHE_NAME = "lotCategory";

    /** 分类仓储：查询唯一入口（冻结契约只提供读与 insert，无 update） */
    private final LotCategoryRepository categoryRepository;

    /**
     * JDBC 门面：仅用于 renameCategory 的单列 UPDATE。
     * 为什么服务直接持 JDBC 而不走仓储：LotCategoryRepository 的冻结签名
     * 只有 findById/findAll/findByParentId/insert，没有 update 方法，
     * 契约禁止改仓储签名。改名是低频运营操作，单列 UPDATE 写面最小，
     * 在服务内收敛为一处并注释说明，不扩散到多处。
     */
    private final JdbcTemplate jdbc;

    /** 【文章 27-16】构造器注入：两个 final 依赖显式不可变，禁字段注入 */
    public CategoryService(LotCategoryRepository categoryRepository, JdbcTemplate jdbc) {
        this.categoryRepository = categoryRepository;
        this.jdbc = jdbc;
    }

    /**
     * 【文章 27-16】全量分类列表（缓存）：@Cacheable 声明式读路径。
     *
     * <p>业务作用：类目导航/筛选下拉的数据源。首次调用查库并写缓存，
     * 后续调用直接命中 Redis——方法体根本不执行（AOP 拦截短路）。
     *
     * <p>注解逐属性讲：value=CACHE_NAME 指定缓存名（决定键前缀与 TTL 配置）；
     * key="#root.method.name" 以方法名为键后缀（无参方法的最简键策略，
     * SpEL 逐行解读见类注释）。仓储 findAll 自带 ORDER BY sort_order, id，
     * 缓存内容顺序稳定，不会随执行计划漂移。
     */
    @Cacheable(value = CACHE_NAME, key = "#root.method.name")
    public List<LotCategory> findAll() {
        return categoryRepository.findAll();
    }

    /**
     * 【文章 27-16】类目树（缓存）：全量拉取后按 parentId 分组递归装配。
     *
     * <p>业务作用：前端多级类目导航需要树形结构；平铺转树是纯 CPU 装配，
     * 缓存整棵树让每个请求免去重复建树。
     *
     * <p>算法讲透：groupingBy(parentId) 一次分组得到"父 id → 子列表"映射，
     * 从根（parentId=0，schema 约定用 0 不用 NULL）出发递归挂接 children——
     * 每个节点只被装配一次，O(n) 完成；若用"对每个节点查一次子节点"的
     * 朴素递归是 O(n²) 次列表扫描。仓储返回已按 sortOrder 排序，
     * 分组后各层顺序天然正确，无需二次排序。
     *
     * <p>为什么直接查仓储而不复用本类 findAll()：@Cacheable 基于 AOP 代理，
     * this.findAll() 是同类自调用，绕过代理——缓存注解不生效，
     * 还会造成"树缓存命中但列表缓存未建"的错觉。直接查仓储语义最清晰。
     */
    @Cacheable(value = CACHE_NAME, key = "#root.method.name")
    public List<CategoryNode> buildTree() {
        List<LotCategory> all = categoryRepository.findAll();
        // 按父 id 分组：键 0 对应根分类列表（schema 用 0 作根标记，免 IS NULL 分支）
        Map<Long, List<LotCategory>> byParent = all.stream()
                .collect(Collectors.groupingBy(LotCategory::getParentId));
        return assemble(byParent, 0L);
    }

    /**
     * 【文章 27-16】递归装配子树：把"父 id → 子列表"映射转成节点树。
     *
     * <p>语法机制：getOrDefault(parentId, List.of()) 让叶子节点拿到空列表，
     * 递归自然终止；每个 LotCategory 投影为 CategoryNode（展示形态），
     * children 挂接下一层递归结果。深度受类目层级限制（当前一级，
     * 结构上支持任意深度），无栈溢出风险。
     */
    private List<CategoryNode> assemble(Map<Long, List<LotCategory>> byParent, long parentId) {
        List<CategoryNode> nodes = new ArrayList<>();
        for (LotCategory category : byParent.getOrDefault(parentId, List.of())) {
            CategoryNode node = new CategoryNode();
            node.setId(category.getId());
            node.setName(category.getName());
            node.setParentId(category.getParentId());
            node.setSortOrder(category.getSortOrder());
            node.setChildren(assemble(byParent, category.getId()));
            nodes.add(node);
        }
        return nodes;
    }

    /**
     * 【文章 27-16】分类改名 + 注解式失效（策略三）：@CacheEvict 对照手写 DEL。
     *
     * <p>业务作用：运营调整类目名称。与 LotConsistencyService 的手写
     * "更库后删键"对照：这里一行 @CacheEvict(allEntries=true) 完成
     * "方法成功后清空 lotCategory 缓存名下所有键"——列表与树两个键
     * 都含旧名，必须一起失效，allEntries 比逐键枚举更稳（新增缓存方法
     * 不需要回来补删键清单）。
     *
     * <p>执行时序：方法体先执行（UPDATE 落库），成功返回后 CacheInterceptor
     * 才删缓存——与手写"先更库再删缓存"同一顺序，一致性论证完全复用。
     * UPDATE 影响 0 行抛 404 业务异常：异常路径不触发删缓存
     * （beforeInvocation 默认 false），缓存原样保留，语义正确。
     *
     * <p>语法机制：单列 UPDATE 只 SET name，写面最小防丢失更新；
     * 冻结仓储无 update 方法，此处 JdbcTemplate 直达（见字段注释论证）。
     */
    @CacheEvict(value = CACHE_NAME, allEntries = true)
    public void renameCategory(long categoryId, String newName) {
        int rows = jdbc.update("UPDATE lot_category SET name = ? WHERE id = ?", newName, categoryId);
        if (rows == 0) {
            throw new BusinessException(404, "分类不存在，无法改名: " + categoryId);
        }
    }
}