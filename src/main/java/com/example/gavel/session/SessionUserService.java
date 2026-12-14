package com.example.gavel.session;

import com.example.gavel.common.BusinessException;
import com.example.gavel.entity.GavelUser;
import com.example.gavel.repository.UserRepository;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import org.springframework.stereotype.Service;

/**
 * 【文章 27-16】会话轨用户服务：HttpSession 里 loginUser 属性的写/读/销三操作。
 *
 * <p>【四问·是什么】浏览器 Cookie 轨的登录态操作封装。Spring Session 已把
 * HttpSession 的存储改道 Redis（SessionConfig 装配），本类用标准 Servlet API
 * 完成"登录写属性、请求读属性、退出毁会话"，调用方完全不感知 Redis 存在。
 *
 * <p>【四问·为什么需要它】会话轨的登录态若散落在各 Controller 里随手
 * setAttribute/getAttribute，属性名拼写漂移（loginUser/login_user 并存）、
 * 脱敏遗漏（带 passwordHash 的对象直接进会话）、会话固定攻击无人防护，
 * 三类问题都会出现。收敛成服务后：属性名单一来源、脱敏单点、
 * 登录必换会话 id——安全纪律可审计。不用它并非不能工作，而是纪律散落。
 *
 * <p>【四问·替代方案】只列同等或更优：
 * <ol>
 *   <li><b>token 轨（TokenAuthService）</b>（同等，双轨并存）：API 客户端
 *       用显式 token 头更合适；浏览器页面用 Cookie 自动携带更合适。
 *       两轨边界见 SessionConfig 类头，身份互不通用。</li>
 *   <li><b>Spring Security 的 SessionManagement</b>（生产更优的演进方向）：
 *       会话固定防护/并发会话控制/记住我全家桶声明式配置；
 *       本平台手写以保持每步可见，规模扩大后迁移。</li>
 * </ol>
 *
 * <p>【四问·边界与代价】
 * <ol>
 *   <li><b>会话固定攻击防护（本类完整保留）</b>：攻击者先取一个合法会话 id
 *       诱导受害者用它登录，登录后该 id 即携带受害者身份，攻击者凭已知 id 冒用。
 *       防护=登录成功即销毁旧会话、创建新 id（invalidate + getSession(true)），
 *       攻击者手里的旧 id 作废。这是生产级会话登录的必备步骤，不可省略。</li>
 *   <li>服务层依赖 HttpServletRequest 是会话轨的固有边界：会话的载体就是
 *       request 绑定的 HttpSession，无法像 token 轨那样纯参数化。
 *       token 轨服务（TokenAuthService）零 Servlet 依赖，两轨形态差异由此而来。</li>
 *   <li>脱敏与 token 轨同一纪律：进会话的 GavelUser 副本 passwordHash 恒 null，
 *       Redis Hash 被观察也拿不到摘要。</li>
 * </ol>
 *
 * <p>语法机制：request.getSession(false) 只取已有会话、无则返回 null
 * （不意外创建空会话）；getSession(true) 无则创建。Spring Session 的
 * SessionRepositoryFilter 已把 request 包装成 SessionRepositoryRequestWrapper，
 * 这两个调用实际读写 Redis：创建=HMSET 会话 Hash + SET expires 哨兵 +
 * SADD 分钟桶；invalidate 同步调 deleteById（★3.5.7 实测语义）：
 * DEL 哨兵 + 本体 maxInactiveInterval 置 0（findById 立即 null，逻辑销毁），
 * 本体 Hash 给 300s TTL 物理兜底，桶成员从过期桶迁入当前分钟清理桶——
 * 退出闭环由框架保证，旧 Cookie 立即未登录。属性值经 springSessionDefaultRedisSerializer
 * 写进 sessionAttr:loginUser field，读回按 @class 指纹还原 GavelUser。
 */
@Service
public class SessionUserService {

    /**
     * 【文章 27-16】会话属性名（单一来源）：loginUser。
     * Redis Hash 里实际 field 名是 sessionAttr:loginUser（框架加前缀），
     * 业务代码只认本常量，杜绝拼写漂移。
     */
    public static final String ATTRIBUTE_LOGIN_USER = "loginUser";

    /** 账号仓储：会话登录按 username 查账号（演示端点免密码，真实会话登录应走完整认证） */
    private final UserRepository userRepository;

    /** 【文章 27-16】构造器注入：final 不可变，单构造器自动装配 */
    public SessionUserService(UserRepository userRepository) {
        this.userRepository = userRepository;
    }

    /**
     * 【文章 27-16】会话登录：查账号 → 脱敏 → 换会话 id → 写 loginUser 属性。
     *
     * <p>业务作用：演示端点 POST /api/auth/session/login 的实现。
     * 返回脱敏后的用户（响应体与 Redis 里都无摘要）。
     *
     * <p>会话固定防护（关键步骤）：先 invalidate 旧会话再创建新会话——
     * 登录前后会话 id 必不同，攻击者预置的 id 作废（类头边界第 1 条）。
     * 旧会话不存在时 getSession(false) 返回 null，跳过销毁直接创建。
     *
     * <p>语法机制：orElseThrow 把 Optional 空值翻译成业务异常（404 账号不存在），
     * 与仓储"空是正常分支"的契约衔接。setAttribute 触发框架 HSET 写 Redis，
     * 值序列化由 SessionConfig 的 JSON 序列化器完成。
     */
    public GavelUser login(HttpServletRequest request, String username) {
        GavelUser user = userRepository.findByUsername(username)
                .orElseThrow(() -> new BusinessException(404, "账号不存在"));
        GavelUser safe = sanitize(user);
        HttpSession old = request.getSession(false);
        if (old != null) {
            old.invalidate();
        }
        HttpSession session = request.getSession(true);
        session.setAttribute(ATTRIBUTE_LOGIN_USER, safe);
        return safe;
    }

    /**
     * 【文章 27-16】读当前会话用户：无会话/无属性统一 401。
     *
     * <p>业务作用：GET /api/auth/session/me 回显登录态。
     * getSession(false) 不创建空会话——未登录访客不应产生会话键（省键空间）。
     * 属性读回经 @class 指纹还原 GavelUser，强转安全（属性只由本服务写入）。
     *
     * <p>语法机制：instanceof 模式匹配（Java 16+）——判断类型同时完成绑定，
     * 比"instanceof + 强转"两步少一行且无转错风险；属性被外部篡改写成
     * 异类型时走 401 分支而非 ClassCastException（防御式读取）。
     */
    public GavelUser currentUser(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        if (session == null) {
            throw new BusinessException(401, "会话未登录");
        }
        Object attribute = session.getAttribute(ATTRIBUTE_LOGIN_USER);
        if (attribute instanceof GavelUser user) {
            return user;
        }
        throw new BusinessException(401, "会话未登录");
    }

    /**
     * 【文章 27-16】会话退出：invalidate 逻辑销毁会话，幂等。
     *
     * <p>业务作用：POST /api/auth/session/logout 的实现。invalidate 同步触发
     * 框架 deleteById（★3.5.7 语义）：DEL expires 哨兵、本体 maxInactiveInterval
     * 置 0（读路径立即判过期）+ 300s TTL 物理兜底、分钟桶成员迁出过期桶
     * 进清理桶（SessionConfig 类头三键结构）。旧 Cookie 里的 id 查无会话
     * 即未登录——退出闭环。无会话时安静返回：重复退出/已过期都是正常分支，不报错。
     */
    public void logout(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        if (session != null) {
            session.invalidate();
        }
    }

    /**
     * 【文章 27-16】脱敏副本：与 TokenAuthService.sanitize 同一白名单纪律——
     * 新建对象逐字段复制可出网字段，passwordHash 恒 null。
     * 两轨各自持有一份而非抽公共工具：脱敏是安全关键路径，
     * 各轨显式可见比隐式共享更利于审计（字段白名单完全一致）。
     */
    private GavelUser sanitize(GavelUser source) {
        GavelUser safe = new GavelUser();
        safe.setId(source.getId());
        safe.setUsername(source.getUsername());
        safe.setNickname(source.getNickname());
        safe.setCreatedAt(source.getCreatedAt());
        // passwordHash 刻意不复制：会话 Hash 里绝不含摘要
        return safe;
    }
}