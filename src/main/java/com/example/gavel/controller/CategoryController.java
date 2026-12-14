package com.example.gavel.controller;

import com.example.gavel.cache.CategoryNode;
import com.example.gavel.cache.CategoryService;
import com.example.gavel.common.Result;
import com.example.gavel.entity.LotCategory;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 【文章 27-16】分类接口：列表/树（注解缓存读路径）与改名（@CacheEvict 写路径）。
 *
 * <p>四问框架：
 * <ul>
 *   <li><b>为什么用 Redis</b>：分类字典每页必读、极少变更，
 *       CategoryService 的 @Cacheable 把查询结果存 Redis（1 小时 TTL），
 *       控制器背后的读路径零 DB；改名经 @CacheEvict 全局失效。</li>
 *   <li><b>利用 Redis 的什么性质</b>：经服务层间接利用内存速度、
 *       按名 TTL、DEL 原子失效（论证见 CategoryService/CacheConfig）。</li>
 *   <li><b>怎么实现</b>：GET /api/categories 平铺列表、GET /api/categories/tree
 *       树形导航、PUT /api/categories/{id} 改名。请求体 @Valid + @NotBlank
 *       校验——空名在入口被拒（400），不进服务层污染缓存。</li>
 *   <li><b>同等或更优替代</b>：树装配放前端可省服务端 CPU，但多端重复实现
 *       易漂移，服务端建树一次多端共享更优（见 CategoryNode 论证）。
 *       改名属运营操作，生产应叠加 M4 权限拦截（当前为公开契约演示路径，
 *       受保护路径由 M4 拦截器统一接管，经 request 属性 gavelUserId 传身份）。</li>
 * </ul>
 *
 * <p>语法机制：@RequestBody 把 JSON 请求体反序列化为 RenameRequest；
 * @Valid 触发 Bean Validation，失败抛 MethodArgumentNotValidException，
 * GlobalExceptionHandler 翻译成 400 + 字段错误明细——控制器零校验代码。
 */
@RestController
@RequestMapping("/api/categories")
public class CategoryController {

    /** 分类服务：注解缓存的读与失效全在服务层（AOP 代理） */
    private final CategoryService categoryService;

    /** 【文章 27-16】构造器注入：单依赖 final 不可变 */
    public CategoryController(CategoryService categoryService) {
        this.categoryService = categoryService;
    }

    /**
     * 【文章 27-16】分类平铺列表：@Cacheable 缓存路径的 Web 出口。
     * 首次请求查库写缓存，后续直接命中 Redis——方法体不执行。
     */
    @GetMapping
    public Result<List<LotCategory>> list() {
        return Result.success(categoryService.findAll());
    }

    /**
     * 【文章 27-16】类目树：服务端装配的树形导航数据。
     * 与平铺列表各占一个缓存键（key=#root.method.name），互不串数据。
     */
    @GetMapping("/tree")
    public Result<List<CategoryNode>> tree() {
        return Result.success(categoryService.buildTree());
    }

    /**
     * 【文章 27-16】分类改名：触发 @CacheEvict(allEntries=true) 全键失效。
     *
     * <p>业务作用：运营调整类目名。服务层 UPDATE 成功后注解自动清空
     * lotCategory 缓存名下所有键（列表+树都含旧名，必须一起失效），
     * 下次读回源拿新名——与手写"先更库再删缓存"同一时序（策略三对照）。
     * 分类不存在时服务层抛 404，异常路径不删缓存（beforeInvocation=false）。
     */
    @PutMapping("/{id}")
    public Result<Void> rename(@PathVariable long id, @Valid @RequestBody RenameRequest request) {
        categoryService.renameCategory(id, request.name());
        return Result.success();
    }

    /**
     * 【文章 27-16】改名请求体：单字段 name，@NotBlank 拒绝 null/空串/纯空白。
     * record 合法场景：HTTP 请求体由 Spring MVC 的 Jackson 反序列化
     * （支持 record 构造器绑定），不进 Redis 缓存序列化，
     * 不受 NON_FINAL 类型指纹纪律约束。
     */
    public record RenameRequest(@NotBlank(message = "分类名不能为空") String name) {
    }
}