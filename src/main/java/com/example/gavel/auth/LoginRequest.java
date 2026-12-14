package com.example.gavel.auth;

import jakarta.validation.constraints.NotBlank;

/**
 * 【文章 27-16】登录请求体：POST /api/auth/login 的 JSON 绑定目标。
 *
 * <p>【四问·是什么】一个只承载"用户名 + 密码"两个字段的入参 DTO
 * （Data Transfer Object，数据传输对象：专用于跨边界搬运数据的简单对象，
 * 不含业务逻辑）。前端提交 {"username":"bidder_a","password":"123456"}，
 * Spring MVC 经 Jackson 把 JSON 反序列化成本类实例交给 Controller。
 *
 * <p>【四问·为什么需要它】若 Controller 直接收 GavelUser 实体做入参，
 * 调用方就能提交 id/passwordHash/nickname 等任意字段——
 * 恶意构造 passwordHash 可能绕过校验逻辑（批量赋值漏洞，mass assignment）。
 * 专用 DTO 把"允许客户端提交的字段"收窄到白名单两个，多余字段根本无处绑定。
 * 不用 DTO 并非不能登录，而是把实体内部结构暴露成了攻击面。
 *
 * <p>【四问·替代方案】只列同等或更优：
 * <ol>
 *   <li><b>@RequestParam 表单参数</b>（同等）：两个字段用请求参数也能收，
 *       正确性等价；JSON 请求体是本平台前后端既定契约（Result 外壳同源），
 *       且密码出现在 URL 查询串会进访问日志——请求体更安全。</li>
 *   <li><b>Java record</b>（同等偏优的语法形态）：record 不可变、代码更短，
 *       校验注解同样生效。但本平台实体/VO 统一非 final POJO
 *       （Redis @class 类型指纹契约，见 GavelUser 类注释），
 *       DTO 与全家保持同一形态，降低读者切换成本；本类不进 Redis，
 *       用 record 在技术上可行，属风格取舍而非正确性差异。</li>
 * </ol>
 *
 * <p>【四问·边界与代价】DTO 只解决"字段白名单 + 格式校验"，
 * 不解决"内容正确性"——用户名是否存在、密码是否匹配是 TokenAuthService 的职责。
 * 校验失败由 GlobalExceptionHandler 统一翻译成 code=400 的 Result，
 * Controller 不写一行 if 判空。
 *
 * <p>语法机制：@NotBlank 是 Bean Validation 注解——null、空串、纯空白都拒绝
 * （对比 @NotNull 只拒 null、@NotEmpty 拒 null 与空串但放行纯空白）。
 * 注解本身只是元数据，真正执行校验的是 Controller 参数上的 @Valid：
 * Spring 见到 @Valid 才触发 Hibernate Validator（validation starter 提供实现），
 * 失败抛 MethodArgumentNotValidException。漏写 @Valid 则注解是摆设。
 * 无参构造 + setter 是 Jackson 反序列化的标准入口：先 new 空对象再逐字段 set。
 */
public class LoginRequest {

    /** 登录名：必填非空白。与 gavel_user.username 对应，种子 bidder_a/b/c 可直接登录（演示密码 123456 仅演示用） */
    @NotBlank(message = "用户名不能为空")
    private String username;

    /**
     * 明文密码：必填非空白。只在本次请求内存活——
     * 服务端拿它与 BCrypt 摘要比对后立即丢弃，绝不落库、绝不进日志、绝不进 Redis。
     */
    @NotBlank(message = "密码不能为空")
    private String password;

    /** 【文章 27-16】无参构造：Jackson 反序列化入口 */
    public LoginRequest() {
    }

    /** 【文章 27-16】用户名访问器：Jackson 序列化/测试装配用 */
    public String getUsername() {
        return username;
    }

    /** 【文章 27-16】用户名设置器：Jackson 按 JSON 字段名逐字段绑定 */
    public void setUsername(String username) {
        this.username = username;
    }

    /** 【文章 27-16】密码访问器：仅供 TokenAuthService 比对使用 */
    public String getPassword() {
        return password;
    }

    /** 【文章 27-16】密码设置器：Jackson 绑定用；业务代码不得把本字段外传 */
    public void setPassword(String password) {
        this.password = password;
    }
}