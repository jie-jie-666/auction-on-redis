package com.example.gavel.auth;

/**
 * 【文章 27-16】登录成功响应载荷：Result.data 的内容，含 token 与展示信息。
 *
 * <p>【四问·是什么】登录/模拟第三方登录成功后返回给前端的 VO
 * （View Object，视图对象：按前端展示需要裁剪字段的数据对象）。
 * 三个字段：token（后续请求的认证凭证）、userId、nickname（页面右上角展示）。
 * 跨模块契约（冻结）：POST /api/auth/login 的 Result.data 必须含非空 token，
 * M5 流水线冒烟以 data.token 取值后放进名为 token 的请求头继续出价。
 *
 * <p>【四问·为什么需要它】若 data 直接回 GavelUser 实体，passwordHash 字段
 * 会随 Jackson 序列化进响应体——BCrypt 摘要虽不可逆，但泄露后可离线暴力碰撞，
 * 且暴露内部结构。VO 把"允许出网的字段"收窄到三个，摘要根本不在对象里，
 * 从结构上杜绝泄露（对比"序列化前临时置 null"的补丁式做法，VO 是白名单思维）。
 *
 * <p>【四问·替代方案】只列同等或更优：
 * <ol>
 *   <li><b>data 直接放 token 字符串</b>（同等）：契约只要求"含 token"，
 *       裸字符串也满足；附带 userId/nickname 让前端省一次 /api/auth/me 往返，
 *       属体验更优。两种形态都正确，本平台选对象形态便于后续扩展字段。</li>
 *   <li><b>Map&lt;String,Object&gt; 拼装</b>（同等但不推荐）：运行期等价，
 *       但键名拼错编译期不报错、取值无类型检查；VO 的 getter 让契约显式可审计。</li>
 * </ol>
 *
 * <p>【四问·边界与代价】token 是 opaque token（不透明令牌：随机字符串本身
 * 不携带任何信息，服务端凭 Redis 查回用户上下文）。它不是 JWT——
 * 没有自包含签名载荷，水平扩展时每个实例都要能访问同一 Redis；
 * 换来的是服务端可随时 DEL 撤销（退出即失效），这是 JWT 做不到的
 * （JWT 撤销需短 TTL + 黑名单，见 TokenAuthService 类头替代方案）。
 *
 * <p>语法机制：非 final POJO + 无参构造 + getter/setter，与全平台实体同一形态
 * （Jackson 标准绑定）。本类只经 Spring MVC 的 Jackson 出网、不进 Redis 缓存，
 * 但保持 POJO 形态让"任何载荷都可随时缓存"的演进不受阻。
 * 全参构造供 Service 一次装配；字段私有保证外部只能经访问器读取。
 */
public class LoginVO {

    /** 认证令牌（UUID 随机串）：前端存储后，受保护请求放进名为 token 的请求头；服务端 Redis 键 TOKEN+token，TTL 2 小时 */
    private String token;

    /** 登录用户 id：前端拼"我的订单"等路径用；与请求属性 gavelUserId 同源 */
    private Long userId;

    /** 展示昵称：页面右上角称谓；与登录名分离——登录名是凭证，昵称是门面 */
    private String nickname;

    /** 【文章 27-16】无参构造：Jackson 反序列化入口（测试读回响应体需要） */
    public LoginVO() {
    }

    /** 【文章 27-16】全参构造：Service 登录成功后一次装配三个字段 */
    public LoginVO(String token, Long userId, String nickname) {
        this.token = token;
        this.userId = userId;
        this.nickname = nickname;
    }

    /** 【文章 27-16】令牌访问器：M5 冒烟取 data.token 的契约字段 */
    public String getToken() {
        return token;
    }

    /** 【文章 27-16】令牌设置器：装配用 */
    public void setToken(String token) {
        this.token = token;
    }

    /** 【文章 27-16】用户 id 访问器 */
    public Long getUserId() {
        return userId;
    }

    /** 【文章 27-16】用户 id 设置器：装配用 */
    public void setUserId(Long userId) {
        this.userId = userId;
    }

    /** 【文章 27-16】昵称访问器 */
    public String getNickname() {
        return nickname;
    }

    /** 【文章 27-16】昵称设置器：装配用 */
    public void setNickname(String nickname) {
        this.nickname = nickname;
    }
}