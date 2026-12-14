package com.example.gavel.config;

import com.example.gavel.common.RedisKeyConstants;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.jsontype.impl.LaissezFaireSubTypeValidator;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.data.redis.serializer.GenericJackson2JsonRedisSerializer;
import org.springframework.data.redis.serializer.RedisSerializer;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.session.data.redis.config.ConfigureRedisAction;
import org.springframework.session.data.redis.config.annotation.web.http.EnableRedisIndexedHttpSession;
import org.springframework.session.web.http.CookieSerializer;
import org.springframework.session.web.http.DefaultCookieSerializer;

/**
 * 【文章 27-16】Spring Session 会话装配：浏览器 Cookie 轨的登录态落 Redis。
 *
 * <p>【四问·是什么】@EnableRedisIndexedHttpSession 开启"HttpSession 存 Redis"：
 * 原本 HttpSession 住在单机 Tomcat 内存里，开启后 Spring Session 用
 * SessionRepositoryFilter 把 request 包装一层，getSession/setAttribute 等
 * 调用全部改道 Redis——代码还是标准 Servlet API，存储已换成共享内存。
 * 本类同时装配三件配套：会话值 JSON 序列化器、会话 Cookie 策略、BCrypt 编码器。
 *
 * <p>【四问·为什么需要它】多实例部署时登录态必须共享：用户请求被负载均衡
 * 分到实例 A 登录，下一个请求落到实例 B——若会话在 A 的内存里，B 认为未登录。
 * 落 Redis 后所有实例读同一份会话，实例无状态可随意扩缩。
 * 不用它并非不能工作（单机内存会话在单实例下完全正确），
 * 而是水平扩展即失效；本平台与 token 轨<b>双轨并存</b>，边界见下。
 *
 * <p>【四问·替代方案】只列同等或更优：
 * <ol>
 *   <li><b>JWT 无状态会话</b>（水平扩展更优）：签名载荷自包含，实例连 Redis
 *       都不必查；但撤销弱（退出/封号在 exp 前天然有效），需短 TTL+刷新令牌
 *       或黑名单补边界。本平台 token 轨已按"撤销强优先"选了 opaque token，
 *       会话轨服务浏览器页面，Spring Session 的 Cookie 自动携带更贴合。</li>
 *   <li><b>数据库会话表</b>（同等正确性）：持久性更优（重启不丢），
 *       但每请求查库，速度远逊内存；会话是高频读低频写场景，
 *       Redis 的内存速度+TTL 自动过期更契合，故不选。</li>
 * </ol>
 * sticky session（负载均衡粘滞+单机内存会话）故障转移差——实例宕机登录态全丢，
 * <b>不列为同等替代</b>，仅作为"为什么必须共享会话"的反面背景。
 *
 * <p>【四问·边界与代价——双轨并存的分界（冻结契约）】
 * <ul>
 *   <li><b>token 轨</b>（TokenAuthService）：API/应用客户端。凭证是显式 token
 *       请求头，服务端可 DEL 即时撤销；适合移动端/跨域/服务间调用（无 Cookie 依赖）。</li>
 *   <li><b>会话轨</b>（本类 + SessionUserService）：浏览器页面。凭证是 Cookie
 *       自动携带，HttpSession API 写读；适合服务端渲染/同域页面。
 *       两轨身份互不通用：token 登录不产生会话，会话登录不发 token——
 *       各自闭环，演示端点 /api/auth/session/* 专走会话轨。</li>
 *   <li>会话轨的撤销靠 invalidate（逻辑销毁，见下）或 30 分钟不活动过期；
 *       Cookie 被窃取同样可冒用，HTTPS 是两轨共同前提。</li>
 * </ul>
 *
 * <p>利用的 Redis 性质——<b>Hash 会话结构</b>（键空间全貌，namespace=gavel:session）：
 * <ol>
 *   <li>{@code gavel:session:sessions:{id}}：Hash，会话本体。field 包括
 *       creationTime、lastAccessedTime、maxInactiveInterval（1800；
 *       Spring Session 3.x 的 field 名，2.x 旧版叫 maxInactiveIntervalInSeconds，
 *       测试按实际版本断言）、
 *       sessionAttr:loginUser（业务属性，值经本类 JSON 序列化器写入）。
 *       Hash 让"改一个属性"只 HSET 一个 field，不必整会话读写。</li>
 *   <li>{@code gavel:session:sessions:expires:{id}}：空字符串值 + TTL（1800s）的哨兵键。
 *       它先到期触发 Redis keyspace 通知，Spring Session 监听后清理会话本体——
 *       过期语义主要由哨兵承载。★3.5 实测：本体 Hash 也带 TTL
 *       （maxInactiveInterval+300s 缓冲，实测 2100s）作最后兜底——即便通知丢失、
 *       桶扫描漏掉，本体也会自动过期，不会永久残留。</li>
 *   <li>{@code gavel:session:expirations:{分钟时间戳}}：Set（注意桶键直接在
 *       namespace 下，与本体/哨兵的 sessions: 前缀不同层），成员是该分钟到期的
 *       "expires:{id}" 短格式（非含 namespace 的完整键名；★成员是 String，
 *       经本类 JSON 序列化器写入时包一层双引号，字符串模板 SMEMBERS 读回
 *       带引号，匹配前需剥引号）。定时清理任务按分钟桶
 *       批量兜底——keyspace 通知可能丢失（Redis 重启/通知未开启），分钟桶扫描是
 *       第二道保险。三键协作="通知即时清 + 定时兜底清 + 本体 TTL 自清"三重保险。</li>
 * </ol>
 *
 * <p>★invalidate/logout 销毁语义（3.5.7 字节码+实测校准）：
 * HttpSession.invalidate() 同步调 deleteById——DEL 哨兵、本体
 * maxInactiveInterval 置 0（findById 立即返回 null，逻辑销毁），本体 Hash
 * 不立即 DEL 而是给 300s TTL 物理兜底；桶成员从过期桶 SREM 后重新
 * SADD 进当前分钟清理桶，待定时任务 touch（hasKey 触发惰性过期）。
 * "退出立即未登录"由逻辑销毁保证，物理清理是异步兜底——测试若断言
 * "旧本体键立即消失"会在本版本落空（实测踩坑）。另两个实测细节：
 * ①桶首次创建 ttl=-1——源码 EXPIRE 先于 SADD 执行，对不存在键 EXPIRE
 * 落空，后续 save 才补上 TTL；②哨兵值为空串，过期语义全在 TTL。
 *
 * <p>语法机制：@EnableRedisIndexedHttpSession 是 @Import(RedisIndexedHttpSessionConfiguration)
 * 的开关组合注解——maxInactiveIntervalInSeconds=1800 声明 30 分钟不活动过期
 * （每次请求刷新 lastAccessedTime，活跃会话永不掉线）；redisNamespace 指定键前缀，
 * 取 RedisKeyConstants.SESSION_NAMESPACE 常量（编译期常量可进注解），
 * 与 application.yml 的 spring.session.redis.namespace 同值，键空间可全局审计。
 * Boot 的 SessionAutoConfiguration 检测到容器已有 SessionRepository Bean 即退让，
 * 显式 @Enable 与自动装配不冲突。
 *
 * <p>★版本适配（实测校准）：Spring Session 3.5 把会话存储拆成两种仓储——
 * {@code @EnableRedisHttpSession} 注册非 indexed 的 RedisSessionRepository
 * （单 Hash 键自带 TTL，无哨兵/分钟桶）；{@code @EnableRedisIndexedHttpSession}
 * 注册 RedisIndexedSessionRepository（本类注释的三键结构：本体 Hash +
 * expires 哨兵 + expirations 分钟桶，另带 keyspace 通知监听与定时清理兜底）。
 * 本平台要演示"三键协作"的过期清理机制，必须用 indexed 注解——
 * 3.5 里用 @EnableRedisHttpSession 只会得到单键，哨兵/桶断言全落空（测试实测踩坑）。
 *
 * <p>★服务器配置（任务23，会话过期链路的命门）——notify-keyspace-events：
 * 三键协作的第一道保险"通知即时清"依赖 Redis 键空间通知：哨兵键被 DEL
 * （logout/invalidate）或 TTL 到期时，服务端向 __keyevent@{db}__:del /
 * __keyevent@{db}__:expired 频道广播，本仓储订阅后即时清理会话本体。
 * <ul>
 *   <li><b>directive</b>：notify-keyspace-events（Redis 2.8+），默认空串=关闭
 *       （省 CPU，不产生任何事件）。会话链路最小配方 Egx：E=keyevent 通道、
 *       g=通用命令事件（del/expire/rename）、x=expired 事件——del 属 g 类，
 *       只配 Ex 会漏掉哨兵 DEL 事件（logout 即时清理失效）。</li>
 *   <li><b>不设的后果</b>：哨兵过期/被删不广播→"通知即时清"整道保险失效，
 *       会话清理只剩分钟桶 cron + 本体 TTL 兜底（分钟级延迟）。</li>
 *   <li><b>启动自动配置机制</b>（3.5.7 字节码实证）：默认
 *       ConfigureNotifyKeyspaceEventsAction 启动时 CONFIG GET 当前值→
 *       缺 E 补 E、缺 g 补 g、缺 x 补 x→有变化才 CONFIG SET（空串合并为 Egx）。
 *       仅运行时生效，Redis 重启丢失，应用每次重启会重设；CONFIG 被禁/ACL
 *       无权限时抛 IllegalStateException 启动失败（fail-fast，绝非警告跳过）。</li>
 *   <li><b>设置三态</b>：①CONFIG SET notify-keyspace-events Egx 运行时立即生效
 *       （重启丢失，可 CONFIG REWRITE 回写 conf）；②redis.conf 持久化＋重启
 *       （生产姿势，deploy/redis-production.conf 已补 G1 段）；③本项非 immutable，
 *       两态皆可。验证：redis-cli PSUBSCRIBE '__keyevent@0__:*' 后 DEL/EXPIRE
 *       测试键应收到 del/expired 事件。互引：文章 27 ch18、下方
 *       configureRedisAction Bean（生产 NO_OP 配套）。</li>
 * </ul>
 */
@Configuration
@EnableRedisIndexedHttpSession(
        maxInactiveIntervalInSeconds = 1800,
        redisNamespace = RedisKeyConstants.SESSION_NAMESPACE)
public class SessionConfig {

    /**
     * 【文章 27-16】★生产加固（任务23 G8，与 G1/G7 三连配套）：prod profile 下
     * 关闭 Spring Session 的运行时 CONFIG 调用，键空间通知改由服务端 conf 预置。
     *
     * <p>为什么生产必须关掉默认动作：生产 ACL 的 gavel 应用用户按最小权限
     * -@dangerous（见 deploy/acl-users.acl），没有 CONFIG 权限——而默认的
     * ConfigureNotifyKeyspaceEventsAction 启动时<b>无条件</b> CONFIG GET
     * notify-keyspace-events（即使 conf 已预置 Egx 也要先读），NOPERM→
     * IllegalStateException→应用启动失败（fail-fast，字节码实证，绝非
     * "记一条警告并跳过"）。所以 conf 预置 Egx（G1）必须与本 NO_OP Bean（G8）
     * 配套，缺一不可；acl 模板注释（G7）已同步修正。
     *
     * <p>NO_OP 机理（字节码实证）：RedisIndexedHttpSessionConfiguration 的
     * setConfigureRedisAction 是 @Autowired(required=false) setter——容器里
     * 有 ConfigureRedisAction Bean 就注入替换默认动作；
     * EnableRedisKeyspaceNotificationsInitializer.afterPropertiesSet 先比对
     * configure==NO_OP→直接 return，整个启动过程零 CONFIG 调用。
     * 通知配置责任移交服务端：redis-production.conf 的 notify-keyspace-events Egx
     * 持久化在位，重启不丢，应用无需也不再去改服务器配置。
     *
     * <p>为什么 @Profile("prod") 条件化（硬约束：保本地会话过期测试绿）：
     * 默认 profile（本地内嵌）不注册本 Bean→Spring Session 保留默认动作，
     * 启动自动 CONFIG SET Egx 到内嵌实例（内嵌无 ACL 限制，全权限）→
     * 会话过期清理链路与加固前完全一致；external 云测试同样不激活 prod，
     * 行为零变化。只有真实生产部署（--spring.profiles.active=prod）才启用
     * NO_OP——测试与生产的配置姿势各得其所，无需给内嵌预置 Egx。
     *
     * <p>验收口径（云侧复跑确证）：prod 启动成功＋CONFIG GET
     * notify-keyspace-events=Egx（conf 预置值）＋应用零 CONFIG 调用＋
     * PSUBSCRIBE 收 del/expired＋会话过期清理闭环。互引：文章 27 ch18、
     * deploy/redis-production.conf（G1 段）、deploy/acl-users.acl（gavel 用户段）。
     */
    @Bean
    @Profile("prod")
    public ConfigureRedisAction configureRedisAction() {
        return ConfigureRedisAction.NO_OP;
    }

    /**
     * 【文章 27-16】会话值序列化器：GenericJackson2JsonRedisSerializer（JSON 文本）。
     *
     * <p>业务作用：sessionAttr:loginUser 存的是 GavelUser 对象，必须序列化进
     * Redis Hash 的 field 值。Bean 名<b>必须</b>是 springSessionDefaultRedisSerializer——
     * Spring Session 按这个固定名字找会话序列化器（约定优于配置），改名即失效。
     *
     * <p>为什么不用默认的 JdkSerializationRedisSerializer：
     * ①载荷类必须 implements Serializable（GavelUser 没实现，直接报错）；
     * ②二进制不可读，redis-cli 里 HGET 出来是乱码，线上排查无从观察；
     * ③类字段演进后 serialVersionUID 变化，旧会话反序列化即抛异常，发布掉线全员。
     * JSON 文本 + @class 指纹 + 忽略未知字段，三条全解（与 RedisConfig 同一决策）。
     *
     * <p>语法机制：ObjectMapper 定制与 RedisConfig.jsonSerializer 完全同构——
     * JavaTimeModule 让 LocalDateTime 可读；关 WRITE_DATES_AS_TIMESTAMPS 输出
     * ISO 文本而非 epoch 数组；FAIL_ON_UNKNOWN_PROPERTIES=false 类加字段旧会话仍可读；
     * activateDefaultTyping(NON_FINAL) 给非 final 业务类写 @class 指纹，
     * 读回还原具体类型（GavelUser 非 final，指纹生效；String 等 final 类不包裹）。
     * LaissezFaireSubTypeValidator 放行所有子类型——会话值全是本站写入的可信数据，
     * 与 RedisConfig 同一安全边界（混入外部输入必须换白名单校验器）。
     */
    @Bean(name = "springSessionDefaultRedisSerializer")
    public RedisSerializer<Object> springSessionDefaultRedisSerializer() {
        ObjectMapper mapper = new ObjectMapper();
        mapper.registerModule(new JavaTimeModule());
        mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        mapper.configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
        mapper.activateDefaultTyping(
                LaissezFaireSubTypeValidator.instance,
                ObjectMapper.DefaultTyping.NON_FINAL,
                JsonTypeInfo.As.PROPERTY);
        return new GenericJackson2JsonRedisSerializer(mapper);
    }

    /**
     * 【文章 27-16】会话 Cookie 策略：GAVELSESSION + HttpOnly + SameSite=Lax。
     *
     * <p>业务作用：会话 id 经 Cookie 在浏览器与服务器间往返，Cookie 属性
     * 决定它的安全性。三个定制各挡一类攻击：
     * <ul>
     *   <li>cookieName=GAVELSESSION：弃用默认 JSESSIONID——默认名暴露
     *       "这是 Java 站"的技术指纹，且与容器默认会话名撞车易混淆；
     *       自定义名让会话来源一目了然。</li>
     *   <li>useHttpOnlyCookie=true：浏览器禁止 JS 经 document.cookie 读取——
     *       XSS 脚本偷不到会话 id（HttpOnly 不防 XSS 本身，防的是窃取凭证）。</li>
     *   <li>sameSite=Lax：跨站请求不携带 Cookie（顶层导航 GET 除外）——
     *       CSRF 攻击页诱导浏览器发出的跨站 POST 拿不到会话，攻击失效。
     *       不选 Strict：从外站链接跳回本站会丢登录态，体验差；
     *       Lax 在安全与体验间取平衡，是会话 Cookie 的社区默认推荐。</li>
     * </ul>
     *
     * <p>语法机制：DefaultCookieSerializer 是 Spring Session 的 Cookie 写入器，
     * 声明为 Bean 后 SpringHttpSessionConfiguration 自动装配它（缺省才用默认实例）。
     * 流式 setter 返回 this，可链式调用；这里逐行 set 便于每行挂注释。
     */
    @Bean
    public CookieSerializer cookieSerializer() {
        DefaultCookieSerializer serializer = new DefaultCookieSerializer();
        serializer.setCookieName("GAVELSESSION");
        serializer.setUseHttpOnlyCookie(true);
        serializer.setSameSite("Lax");
        return serializer;
    }

    /**
     * 【文章 27-16】BCrypt 密码编码器：登录校验的唯一哈希实现。
     *
     * <p>业务作用：TokenAuthService.login 用 matches 比对明文与库内摘要。
     * BCrypt 三特性：①自带随机盐（内嵌在输出串里，同密码每次哈希不同，
     * 彩虹表失效）；②成本因子可调（默认强度 10=2^10 轮迭代，单次约百毫秒，
     * 暴力破解成本随硬件升级可调高）；③matches 常量时间比较，防计时侧信道。
     * 种子 bidder_a/b/c 的 $2a$10$ 哈希即由本编码器对演示密码 123456 生成
     * （仅演示用，生产必须强随机）。
     *
     * <p>为什么只引 spring-security-crypto 不引整套 Spring Security：
     * 本平台认证链手写（TokenInterceptor），只需要这一个算法类；
     * 整套 Security 会自动装配过滤器链接管全部请求，与手写链冲突且复杂度陡增。
     * Bean 化而非每次 new：编码器无状态线程安全，单例复用；
     * 声明在会话/认证配置类里，与双轨装配同处可审计。
     */
    @Bean
    public BCryptPasswordEncoder bCryptPasswordEncoder() {
        return new BCryptPasswordEncoder();
    }
}