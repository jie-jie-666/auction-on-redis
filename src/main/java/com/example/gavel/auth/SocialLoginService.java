package com.example.gavel.auth;

import com.example.gavel.common.BusinessException;
import com.example.gavel.entity.GavelUser;
import com.example.gavel.repository.UserRepository;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 【文章 27-16】模拟第三方登录：虚构平台"云江通行证"的授权码流程本地模拟。
 *
 * <p>【四问·是什么】OAuth2 授权码模式（authorization code grant）的<b>进程内模拟</b>。
 * 授权码模式是第三方登录的标准流程：用户在第三方页面同意授权 → 第三方回调
 * 本站带一次性 code → 本站后端拿 code 换用户身份 → 绑定/登录本地账号。
 * 本类把"第三方授权服务器"与"本站回调处理"两侧都模拟在同一个 JVM 里，
 * 用于演示流程骨架与令牌复用，<b>不发起任何真实网络调用</b>。
 *
 * <p>【四问·为什么需要它】拍卖行希望降低注册门槛：用户已有"云江通行证"
 * （虚构平台）即可一键入场，不必再记一套密码。不用第三方登录并非不能工作，
 * 而是每个用户都要走注册+记密码，转化率低。模拟的价值在于：
 * 流程骨架（发码→回调→一次性消费→绑定校验→复用 TOKEN 发证）与真实实现
 * 完全同构，将来接真实平台只需把 simulateAuthorize 换成真实跳转、
 * 把"查本地绑定"换成"code 换 access_token 再换 openid"，其余代码不动。
 *
 * <p>【四问·替代方案】只列同等或更优：
 * <ol>
 *   <li><b>真实 OAuth2/OIDC 客户端</b>（生产更优，本类的演进方向）：
 *       spring-security-oauth2-client 处理跳转/换 token/验签/nonce 防重放，
 *       安全性与合规性更优；代价是引入整套 Security 过滤器链与真实凭证管理。
 *       本演示刻意不引入真实凭证/域名——模拟边界见下。</li>
 *   <li><b>短信验证码登录</b>（同等）：同样免密码，正确性等价；
 *       依赖短信通道成本与到达率，且防刷需要限流配套（M2 RATE 键）。</li>
 * </ol>
 *
 * <p>【四问·边界与代价——模拟与真实的分界（必须讲清）】
 * <ol>
 *   <li>真实流程第①步：前端 302 跳转到<b>第三方域名</b>的授权页，
 *       带 client_id/redirect_uri/state（防 CSRF）/scope；
 *       本模拟用 simulateAuthorize 方法直接发码，省略跳转与用户同意页。</li>
 *   <li>真实流程第④步：后端以 code + client_secret 向第三方 token 端点
 *       做<b>服务器间</b>调用换 access_token/openid；
 *       本模拟用内存 Map 直接以 code 查出 username，省略换 token 与 userinfo。
 *       因此本类<b>没有任何真实 client_id/secret/第三方域名</b>，
 *       provider 名与账号全部虚构。</li>
 *   <li>真实绑定关系存"openid → 本地 userId"绑定表（一个本地账号可绑多个平台）；
 *       本模拟简化为"code 里带的 username 即预绑定本地账号"，
 *       查无此账号即"未绑定"拒绝——绑定校验的语义位置与真实一致。</li>
 *   <li>授权码一次性与短时效是真实 OAuth2 的硬要求（防截获重放），
 *       本模拟完整保留：ConcurrentHashMap.remove 原子取走（并发双回调只有一个成功），
 *       10 分钟时效校验。</li>
 * </ol>
 *
 * <p>语法机制：ConcurrentHashMap 而非 HashMap——回调可能并发到达，
 * remove(key) 是原子操作，返回被移除的值；两个线程同时 remove 同一 code，
 * 只有一个拿到非 null，另一个拿 null 走"码无效"分支，天然防重放。
 * 静态嵌套类 PendingAuthorization 承载"码→授权信息"的映射值
 * （嵌套类不单独成文件：它是本服务的私有实现细节，外部不可见）。
 * Instant 单调时间戳做时效判断（Duration.between 比较），不受系统时钟回拨影响
 * 的程度优于 LocalDateTime（Instant 是时间线上的绝对点）。
 */
@Service
public class SocialLoginService {

    /** 虚构第三方平台标识：云江通行证（与任何真实平台无关） */
    public static final String PROVIDER_YUNJIANG_PASS = "yunjiang-pass";

    /** 虚构第三方平台标识：云江邮箱（第二个虚构平台，供"平台不匹配"分支实证） */
    public static final String PROVIDER_YUNJIANG_MAIL = "yunjiang-mail";

    /** 支持的平台白名单：Set.of 不可变集合，contains 校验 O(1)；未知平台直接拒绝 */
    private static final Set<String> SUPPORTED_PROVIDERS =
            Set.of(PROVIDER_YUNJIANG_PASS, PROVIDER_YUNJIANG_MAIL);

    /** 授权码时效：10 分钟。真实 OAuth2 建议 code 寿命不超过 10 分钟，这里对齐 */
    private static final Duration CODE_TTL = Duration.ofMinutes(10);

    /**
     * 【文章 27-16】模拟"第三方授权服务器"的已发码登记表：code → 授权信息。
     * 真实世界这张表在第三方平台的数据库里；本模拟放进本站内存，
     * 仅为让流程可运行可测试。重启即清空（模拟边界，真实平台不会丢码）。
     */
    private final Map<String, PendingAuthorization> pendingCodes = new ConcurrentHashMap<>();

    /** 账号仓储：回调时校验"该第三方账号是否预绑定本地竞买人账号" */
    private final UserRepository userRepository;

    /** 令牌服务：复用 issueToken 单点发证，绝不另起第二套令牌存储 */
    private final TokenAuthService tokenAuthService;

    /** 【文章 27-16】构造器注入：final 依赖不可变，单构造器自动装配 */
    public SocialLoginService(UserRepository userRepository, TokenAuthService tokenAuthService) {
        this.userRepository = userRepository;
        this.tokenAuthService = tokenAuthService;
    }

    /**
     * 【文章 27-16】模拟授权端点：用户在"第三方页面"同意授权后，第三方签发一次性 code。
     *
     * <p>业务作用：演示流程的第①②③步（跳转/同意/发码）压缩成一次方法调用。
     * 真实世界本方法的位置在第三方服务器，本站只负责把用户重定向过去；
     * 这里由 AuthController 的 /api/auth/social/{provider}/authorize 暴露为演示端点。
     *
     * <p>语法机制：UUID 发码（强随机不可猜）；put 登记授权信息。
     * provider 白名单先行校验——未知平台连码都不发，防伪造平台参数。
     * username 空白拒绝：码必须指向一个明确的预绑定账号。
     */
    public String simulateAuthorize(String provider, String username) {
        if (!SUPPORTED_PROVIDERS.contains(provider)) {
            throw new BusinessException(400, "不支持的第三方平台");
        }
        if (username == null || username.isBlank()) {
            throw new BusinessException(400, "授权账号不能为空");
        }
        String code = UUID.randomUUID().toString();
        pendingCodes.put(code, new PendingAuthorization(provider, username, Instant.now()));
        return code;
    }

    /**
     * 【文章 27-16】回调处理：一次性消费 code → 校验平台/时效/绑定 → 复用 TOKEN 发证。
     *
     * <p>业务作用：真实流程第④⑤⑥步的模拟——以码换身份、查绑定、登录本地账号。
     * 返回 LoginVO 与账号密码登录完全同构：前端拿到 token 后走同一套
     * token 请求头契约，后续出价/结算无感知登录方式差异。
     *
     * <p>防重放核心：pendingCodes.remove(code) <b>原子取走</b>——
     * 同一 code 第二次回调拿到 null，直接拒绝。若用 get+remove 两步，
     * 并发双回调可能都通过 get 校验（竞态窗口），remove 的原子性堵死它。
     * 这与会话令牌 COMPARE_AND_DEL 的"校验即消费"是同一思想在不同存储上的体现。
     *
     * <p>校验顺序的作用：先平台支持（廉价）→ 再取码（原子消费）→
     * 再平台匹配/时效/绑定（业务）。取码放在匹配校验之前，
     * 保证"任何一次进入业务校验的码都已被消费"，失败也不留可重放的活码。
     */
    public LoginVO handleCallback(String provider, String code) {
        if (!SUPPORTED_PROVIDERS.contains(provider)) {
            throw new BusinessException(400, "不支持的第三方平台");
        }
        if (code == null || code.isBlank()) {
            throw new BusinessException(400, "授权码缺失");
        }
        PendingAuthorization pending = pendingCodes.remove(code);
        if (pending == null) {
            throw new BusinessException(400, "授权码无效或已使用");
        }
        if (!pending.provider().equals(provider)) {
            throw new BusinessException(400, "授权码与平台不匹配");
        }
        if (Duration.between(pending.issuedAt(), Instant.now()).compareTo(CODE_TTL) > 0) {
            throw new BusinessException(400, "授权码已过期，请重新授权");
        }
        GavelUser user = userRepository.findByUsername(pending.username())
                .orElseThrow(() -> new BusinessException(404, "该第三方账号未绑定本地竞买人账号"));
        String token = tokenAuthService.issueToken(user);
        return new LoginVO(token, user.getId(), user.getNickname());
    }

    /**
     * 【文章 27-16】授权登记条目：平台 + 预绑定用户名 + 发码时刻。
     * 私有静态嵌套 record——不可变三元组，record 自动生成构造/访问器/equals；
     * 它只在 JVM 内存活、不进 Redis，不受平台"非 final POJO"缓存契约约束
     * （该契约针对经 @class 指纹序列化进 Redis 的载荷，见 GavelUser 类注释）。
     */
    private record PendingAuthorization(String provider, String username, Instant issuedAt) {
    }
}