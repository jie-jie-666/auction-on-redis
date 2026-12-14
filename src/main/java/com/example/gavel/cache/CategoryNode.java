package com.example.gavel.cache;

import java.util.ArrayList;
import java.util.List;

/**
 * 【文章 27-16】类目树节点：分类缓存的树形载荷，LotCategory 的展示形态投影。
 *
 * <p>四问框架：
 * <ul>
 *   <li><b>为什么用 Redis</b>：类目树是"低频变更、高频读取"的字典数据——
 *       每个列表页都要渲染类目导航，每次查库建树是纯浪费。整棵树序列化后
 *       存一个 Redis 键，读侧一次 GET 拿到完整树，DB 只在失效后回源一次。</li>
 *   <li><b>利用 Redis 的什么性质</b>：① 内存速度——树再大也是一次 GET；
 *       ② TTL（1 小时）——分类极少变动，长 TTL 换高命中率，
 *       运营改分类时 @CacheEvict 主动失效兜住一致性。</li>
 *   <li><b>怎么实现</b>：本节点 = 分类四字段 + children 子节点列表。
 *       CategoryService.buildTree 全量拉分类后按 parentId 分组递归装配，
 *       整棵 List&lt;CategoryNode&gt; 作为 @Cacheable 的返回值写入缓存。</li>
 *   <li><b>同等或更优替代</b>：直接缓存平铺 List&lt;LotCategory&gt; 由前端建树——
 *       传输量略小但把装配成本转嫁每个客户端，且多端重复实现易漂移；
 *       服务端建树一次、多端共享更优。本地缓存（Caffeine）单机更快，
 *       但多实例各自持有、失效不联动，分类变更要等各自 TTL，
 *       不如 Redis 共享一份 + 主动失效全局生效。</li>
 * </ul>
 *
 * <p>语法机制：非 final POJO + 无参构造 + getter/setter——NON_FINAL 类型指纹
 * 会给每个节点写 @class，读回还原为 CategoryNode 而非 LinkedHashMap；
 * children 初始化为空 ArrayList 而非 null——叶子节点无需判空即可遍历，
 * Jackson 序列化空列表为 []，前端渲染逻辑统一。
 * 不用 record：隐式 final 丢 @class 指纹，缓存读回全员 ClassCastException
 * （与实体同一形态纪律，见 GavelUser 类注释的实测记录）。
 */
public class CategoryNode {

    /** 分类主键：与 LotCategory.id 一致，前端按类浏览的过滤参数 */
    private Long id;

    /** 分类名：导航栏展示文本 */
    private String name;

    /** 父分类 id：0=根节点；树装配完成后本字段仍保留，供前端回溯层级 */
    private Long parentId;

    /** 展示排序：同层节点按它升序排列（装配时已排好，前端无需再排） */
    private Integer sortOrder;

    /** 子节点列表：叶子为空列表（非 null），递归结构承载任意深度类目 */
    private List<CategoryNode> children = new ArrayList<>();

    /** 【文章 27-16】无参构造：Jackson 反序列化入口，先建空对象再逐字段 set */
    public CategoryNode() {
    }

    /** 【文章 27-16】主键访问器 */
    public Long getId() {
        return id;
    }

    /** 【文章 27-16】主键设置器：装配与反序列化用 */
    public void setId(Long id) {
        this.id = id;
    }

    /** 【文章 27-16】分类名访问器 */
    public String getName() {
        return name;
    }

    /** 【文章 27-16】分类名设置器 */
    public void setName(String name) {
        this.name = name;
    }

    /** 【文章 27-16】父分类访问器 */
    public Long getParentId() {
        return parentId;
    }

    /** 【文章 27-16】父分类设置器 */
    public void setParentId(Long parentId) {
        this.parentId = parentId;
    }

    /** 【文章 27-16】排序访问器 */
    public Integer getSortOrder() {
        return sortOrder;
    }

    /** 【文章 27-16】排序设置器 */
    public void setSortOrder(Integer sortOrder) {
        this.sortOrder = sortOrder;
    }

    /** 【文章 27-16】子节点访问器：递归遍历入口，叶子返回空列表 */
    public List<CategoryNode> getChildren() {
        return children;
    }

    /** 【文章 27-16】子节点设置器：树装配时挂接子层；Jackson 反序列化回填 */
    public void setChildren(List<CategoryNode> children) {
        this.children = children;
    }
}