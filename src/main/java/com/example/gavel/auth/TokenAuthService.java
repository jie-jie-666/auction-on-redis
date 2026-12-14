package com.example.gavel.auth;

import com.example.gavel.common.BusinessException;
import com.example.gavel.common.RedisKeyConstants;
import com.example.gavel.common.TtlConstants;
import com.example.gavel.entity.GavelUser;
import com.example.gavel.repository.UserRepository;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;

import java.util.Optional;
import java.util.UUID;

/**
 * 【文章 27-16】令牌认证服务：登录发证 / 退出销证 / 凭证查人的完整闭环。
 *
 * <p>【四问·是什么】opaque token（不透明令牌）方案的服务端实现。
 * "不透明"指令牌本身只是一串随机字符（UUID），不携带任何用户信息；
 * 用户上下文存在服务端 Redis（键 TOKEN+token → 用户 JSON，TTL 2 小时），
 * 每次请求凭令牌查回身份。三个动作构成闭环：
 * login 发证（SET 带 TTL）→ getUserByToken 验证（GET）→ logout 销证（DEL）。
 *
 * <p>【四问·为什么需要它】HTTP 无状态：服务器处理完一个请求就"忘记"客户端，
 * 下一个请求凭什么知道你是谁？必须有凭证机制。不用会话凭证，
 * 每个受保护接口都得重新提交用户名密码——密码反复出网、反复做 BCrypt 慢哈希
 * （单次约百毫秒级），既不安全也不可用。令牌把"慢校验"收敛到登录一次，
 * 之后每请求只做一次 Redis GET（内存速度，微秒级）。
 * 利用的 Redis 性质：<b>TTL 会话过期</b>（2 小时不活动强制重登，安全窗口兜底）、
 * <b>内存速度</b>（每请求身份查询不打数据库）、<b>DEL 即时撤销</b>（退出立即失效）。
 *
 * <p>【四问·替代方案】只列同等或更优：
 * <ol>
 *   <li><b>JWT 自包含令牌</b>（水平扩展更优）：签名载荷自带 userId/过期时间，
 *       验证只需本地验签，无需每请求访问 Redis，无状态水平扩展能力更强。
 *       但撤销弱是硬边界：签发后在 exp 之前天然有效，退出/封号无法即时生效，
 *       必须叠加"短 TTL + 刷新令牌"或"Redis 黑名单"补撤销——
 *       一旦加黑名单，又回到每请求查 Redis，扩展优势打折。
 *       本平台选 opaque token：拍卖场景要求退出即失效（号牌操作敏感），
 *       撤销强优先于免查库；Redis 本就是全平台底座，查一次成本可忽略。</li>
 *   <li><b>Spring Session 服务端会话</b>（同等，本平台双轨并存）：
 *       会话 id 经 Cookie 自动携带，Spring Session 把 HttpSession 落 Redis。
 *       正确性等价，适合浏览器页面轨；API/应用客户端轨用显式 token 头更清晰
 *       （不依赖 Cookie 策略，跨域/移动端无 Cookie 兼容问题）。
 *       两轨边界见 SessionConfig 类注释。</li>
 * </ol>
 * sticky session（负载均衡按 ip 粘滞到固定实例、会话存单机内存）故障转移差
 * （实例宕机登录态全丢），<b>不列为同等替代</b>。
 *
 * <p>【四问·边界与代价】
 * <ol>
 *   <li>Redis 不可用则全员无法验证身份——认证对 Redis 强依赖；
 *       生产以主从+哨兵/集群保可用，本平台的骨架已按单机+连接池装配。</li>
 *   <li>令牌在 TTL 内被窃取即可冒用（任何 bearer 凭证的通病）：
 *       传输必须 HTTPS，退出必须 DEL（只靠 TTL 的反例见 TokenNoLogoutDemo）。</li>
 *   <li>passwordHash 置 null 是纵深防御：即便 Redis 被拖库或值被误出网，
 *       摘要也不在其中；登录校验只在数据库行上做。</li>
 * </ol>
 *
 * <p>语法机制（多模板共存，冻结契约）：构造器注入两个模板并按 @Qualifier 区分——
 * RedisTemplate&lt;String,Object&gt;（Bean 名 redisTemplate）值走 JSON 序列化器，
 * 存用户对象：写入自动带 @class 类型指纹，读回自动还原 GavelUser；
 * StringRedisTemplate（Bean 名 stringRedisTemplate）键值全字符串，
 * 做 DEL/原始 JSON 观察/脚本执行。两个模板的 key 序列化器都是
 * StringRedisSerializer，所以同一个键两边都能操作——
 * JSON 模板写入的用户，字符串模板能读到可读 JSON 原文（测试实证）。
 * 漏写 @Qualifier 时 Spring 按类型找到多个候选直接报 NoUniqueBeanDefinitionException。
 *
 * <p>构造器注入 + final 字段：依赖构造期一次给齐、不可变，
 * 无字段注入的"半初始化对象"窗口，纯 JUnit 可直接 new 测试（平台统一纪律）。
 */
@Service
public class TokenAuthService {

    /** 账号仓储：登录按 username 查行做 BCrypt 比对（冻结签名，Optional 空是正常分支） */
    private final UserRepository userRepository;

    /** BCrypt 编码器：matches 做常量时间比对（Bean 定义在 SessionConfig，强度 10 与种子哈希一致） */
    private final BCryptPasswordEncoder passwordEncoder;

    /** JSON 模板：用户对象 ↔ 带 @class 指纹的 JSON，存 TOKEN 键的值 */
    private final RedisTemplate<String, Object> redisTemplate;

    /** 字符串模板：DEL 销证、原始 JSON 观察、Lua 脚本执行 */
    private final StringRedisTemplate stringRedisTemplate;

    /**
     * 【文章 27-16】构造器注入四依赖：@Qualifier 按 Bean 名消歧双模板。
     * 单构造器 Spring 自动装配（主代码规则）；测试构造器则必须显式 @Autowired。
     */
    public TokenAuthService(UserRepository userRepository,
                            BCryptPasswordEncoder passwordEncoder,
                            @Qualifier("redisTemplate") RedisTemplate<String, Object> redisTemplate,
                            @Qualifier("stringRedisTemplate") StringRedisTemplate stringRedisTemplate) {
        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
        this.redisTemplate = redisTemplate;
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 27-16】账号密码登录：查账号 → BCrypt 比对 → 发证，返回 LoginVO。
     *
     * <p>业务作用：全平台身份入口。种子 bidder_a/b/c 配演示密码 123456
     * （仅演示用，生产必须强随机）可直接登录。
     *
     * <p>安全细节（防账号枚举）：账号不存在与密码错误回<b>同一句</b>
     * "用户名或密码错误"、同一个码 401。若分别提示"账号不存在"/"密码错误"，
     * 攻击者可批量探测哪些用户名已注册。语法点：Optional.isPresent 与
     * matches 用 &amp;&amp; 短路——账号不存在时绝不执行 matches（哈希为 null 会 NPE）。
     * BCrypt matches 内部常量时间比较，防按位计时侧信道；
     * 盐内嵌在哈希串里（$2a$10$ 后 22 字符），无需单独存盐列。
     *
     * <p>语法机制：BusinessException 是非受检异常，沿调用栈上抛到
     * GlobalExceptionHandler 翻译成 Result.fail(401, message)，HTTP 状态恒 200
     * （平台契约：成败由业务码表达）。
     */
    public LoginVO login(String username, String rawPassword) {
        Optional<GavelUser> found = userRepository.findByUsername(username);
        boolean matched = found.isPresent()
                && passwordEncoder.matches(rawPassword, found.get().getPasswordHash());
        if (!matched) {
            throw new BusinessException(401, "用户名或密码错误");
        }
        GavelUser user = found.get();
        String token = issueToken(user);
        return new LoginVO(token, user.getId(), user.getNickname());
    }

    /**
     * 【文章 27-16】签发令牌：脱敏副本 → UUID → SET 带 TTL。供登录与模拟第三方登录共用。
     *
     * <p>业务作用：TOKEN 存储的<b>单点入口</b>——两种登录方式发的是同一种令牌、
     * 走同一套校验/退出逻辑，绝不另起第二套令牌体系（散落体系必然语义漂移）。
     *
     * <p>利用的 Redis 性质：SET key value EX 秒数 是<b>一条命令</b>，
     * "写值+设过期"原子完成——不存在"写了值还没设 TTL"的中间态
     * （若分 SET+EXPIRE 两步，中间进程崩溃会留下永不过期的令牌键）。
     * TTL 2 小时（TtlConstants.TOKEN）对齐会话安全窗口：到期键自动消失，
     * getUserByToken 查空即"登录过期"，无需任何定时清理任务。
     *
     * <p>语法机制：UUID.randomUUID 内部用 SecureRandom（密码学强随机），
     * 122 位随机性不可枚举猜测；toString 得 36 字符标准形态。
     * opsForValue() 取 String 类型操作视图（RedisTemplate 按数据结构分视图：
     * opsForHash/opsForList/opsForZSet 等），set(key, value, Duration) 的
     * Duration 类型安全表达时长，杜绝秒/毫秒单位混淆。
     *
     * <p>脱敏（关键防线）：写入 Redis 的是<b>新建副本</b>且 passwordHash=null。
     * 为什么新建而不直接改查回的对象：仓储每次查询返回新实例，直接置 null
     * 在本流程也安全，但"新建副本"让脱敏不依赖调用链上游的对象来源——
     * 即便未来有人传入共享/缓存对象，也不会污染源头。
     */
    public String issueToken(GavelUser user) {
        GavelUser safe = sanitize(user);
        String token = UUID.randomUUID().toString();
        redisTemplate.opsForValue().set(RedisKeyConstants.TOKEN + token, safe, TtlConstants.TOKEN);
        return token;
    }

    /**
     * 【文章 27-16】退出登录：DEL 令牌键，立即撤销——补全"只发不销"的闭环。
     *
     * <p>业务作用：用户点退出后，旧令牌必须<b>立刻</b>失效。
     * 只靠 TTL 自然过期是缺陷（反例 TokenNoLogoutDemo 有测试实证）：
     * 退出后 2 小时窗口内，被窃取的令牌仍能冒用身份出价/支付。
     * DEL 把撤销延迟从"最长 2 小时"压到"一条命令"。
     *
     * <p>幂等语义：DEL 不存在的键返回 0、不报错——重复退出/令牌已过期
     * 都安静成功，调用方无需特判。null/空白令牌直接返回（无可销对象）。
     *
     * <p>语法机制：delete(key) 返回 Boolean（是否删掉了键），
     * 本方法不关心返回值——退出语义是"确保不存在"，而非"必须删到"。
     * 用字符串模板执行 DEL：键是纯字符串操作，与值序列化器无关，
     * 两个模板删同一个键效果一致（key 序列化器同为 StringRedisSerializer）。
     */
    public void logout(String token) {
        if (token == null || token.isBlank()) {
            return;
        }
        stringRedisTemplate.delete(RedisKeyConstants.TOKEN + token);
    }

    /**
     * 【文章 27-16】凭令牌查回登录用户：GET → 空则 401，非空还原 GavelUser。
     *
     * <p>业务作用：TokenInterceptor 每请求调它做身份校验；
     * /api/auth/me 也经它回显当前用户。这是"每请求一次内存查询"
     * 替代"每请求一次 BCrypt+数据库"的性能支点。
     *
     * <p>利用的 Redis 性质：GET 不存在返回 nil（模板转 Java null）——
     * "令牌过期/已退出/伪造"三种情况统一表现为 null，一个分支全覆盖，
     * 无需区分（区分反而给攻击者探测信息）。
     *
     * <p>语法机制：redisTemplate 值序列化器是 GenericJackson2JsonRedisSerializer，
     * 写入时带 "@class":"com.example.gavel.entity.GavelUser" 指纹，
     * 读回按指纹实例化具体类型，所以 (GavelUser) 强转安全——
     * 键空间只有本服务写入（TOKEN 前缀单一来源），不存在混入异类型的可能。
     * 空白令牌先行拒绝：省一次无意义的 Redis 往返。
     */
    public GavelUser getUserByToken(String token) {
        if (token == null || token.isBlank()) {
            throw new BusinessException(401, "未登录或令牌缺失");
        }
        Object value = redisTemplate.opsForValue().get(RedisKeyConstants.TOKEN + token);
        if (value == null) {
            throw new BusinessException(401, "登录已过期，请重新登录");
        }
        return (GavelUser) value;
    }

    /**
     * 【文章 27-16】从请求头值提取裸令牌：兼容 "Bearer xxx" 与裸串两种形态。
     *
     * <p>业务作用：跨模块契约冻结认证头名称为 token；值通常是裸 UUID，
     * 但部分 HTTP 客户端习惯加 Bearer 前缀（RFC 6750  bearer 方案写法），
     * 统一在这里剥壳，拦截器与 Controller 共用一份逻辑（单一来源防漂移）。
     *
     * <p>语法机制：static 工具方法（无状态，不依赖实例字段）；
     * strip 去首尾空白（Java 11+，比 trim 多识别 Unicode 空白）；
     * regionMatches(true, ...) 做忽略大小写的定长前缀比较，
     * 比 toLowerCase+startsWith 少一次整串拷贝。null/空白归一为 null，
     * 调用方以 null 判"未携带凭证"。
     *
     * <p>边界（测试实证的缺陷修复）：strip 先行会把 "Bearer "（只有前缀
     * 没有令牌）变成 "Bearer"——若按 7 字符 "Bearer " 比较恒不匹配，
     * "Bearer" 会被当裸令牌漏出去。正解：比 6 字符 "Bearer" 前缀，
     * 剥壳后余部必须为空或以空白开头才认 Bearer 形态（"Bearerabc"
     * 是裸令牌不误剥）， lone 前缀归一为 null（未携带凭证）。
     */
    public static String extractToken(String headerValue) {
        if (headerValue == null) {
            return null;
        }
        String value = headerValue.strip();
        if (value.regionMatches(true, 0, "Bearer", 0, 6)) {
            String rest = value.substring(6);
            // 余部为空（lone 前缀）或以空白开头（标准 Bearer 形态）才剥壳
            if (rest.isEmpty() || Character.isWhitespace(rest.charAt(0))) {
                value = rest.strip();
            }
        }
        return value.isEmpty() ? null : value;
    }

    /**
     * 【文章 27-16】脱敏副本：新建 GavelUser，只复制可出网字段，passwordHash 恒 null。
     *
     * <p>业务作用：写 Redis 前的最后一道闸——摘要绝不进缓存。
     * 逐字段显式复制（而非 BeanUtils.copyProperties 反射全拷）：
     * 白名单式复制让"哪些字段允许出去"一目了然，实体将来加敏感字段
     * （如手机号）不会被动跟着泄露——反射全拷会静默带上新字段，白名单不会。
     * createdAt 一并复制：会话里展示"注册时间"用，非敏感。
     */
    private GavelUser sanitize(GavelUser source) {
        GavelUser safe = new GavelUser();
        safe.setId(source.getId());
        safe.setUsername(source.getUsername());
        safe.setNickname(source.getNickname());
        safe.setCreatedAt(source.getCreatedAt());
        // passwordHash 刻意不复制：保持 null，Redis 与任何下游都拿不到摘要
        return safe;
    }
}