package com.example.gavel.demo.auth;

import com.example.gavel.auth.TokenAuthService;
import com.example.gavel.common.RedisKeyConstants;
import com.example.gavel.entity.GavelUser;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * 【文章 27-16】反例演示：退出登录只清客户端、服务端令牌只靠 TTL 不删。
 *
 * <p>【四问·是什么】一个刻意保留缺陷的演示组件（demo 包专用，本体代码
 * 严禁此写法）。发证完全复用生产正解 TokenAuthService.issueToken
 * （UUID + SET 带 TTL 2 小时，单一来源），但"退出"方法
 * logoutWithoutDelete 是空操作——模拟真实事故形态：前端退出时只清了
 * 本地存储的 token，服务端接口没调 DEL（或后端 logout 实现漏了删键），
 * 令牌键在 Redis 里活到 TTL 自然过期。stillValid 提供存在性观察，
 * 让"退出后令牌仍有效"的缺陷可被测试实证。
 *
 * <p>【四问·为什么需要它（反例的警示价值）】"只发不销"是 opaque token
 * 方案最常见的实现缺陷：登录/校验都写了，退出只做了客户端清理。
 * 后果是退出后最长 2 小时窗口内，被窃取的令牌（XSS/日志泄露/公共电脑
 * 残留）仍能冒用身份出价、支付、改资料——用户以为已退出，实际凭证
 * 还活着。TTL 是"过期兜底"不是"撤销机制"：它保证令牌最终失效，
 * 不保证退出立即失效。本反例与 TokenAuthService.logout（DEL 即时撤销）
 * 对照，测试实证两者退出后的存在性差异。
 *
 * <p>【四问·替代方案】只列同等或更优：
 * <ol>
 *   <li><b>退出即 DEL（平台正解）</b>（更优）：TokenAuthService.logout
 *       一条命令把撤销延迟从"最长 2 小时"压到毫秒级，幂等（删不存在
 *       的键返回 0 不报错）。本反例存在的意义就是对照它。</li>
 *   <li><b>短 TTL + 刷新令牌</b>（同等安全性的另一形态）：访问令牌
 *       5 分钟过期、刷新令牌可撤销，泄露窗口被 TTL 压短；代价是
 *       客户端要维护续期逻辑。本平台 2 小时 TTL + 退出 DEL 已覆盖，
 *       无需续期复杂度。</li>
 * </ol>
 * 注意：把 TTL 调短<b>不是</b>本缺陷的合格修复——只要退出不删键，
 * 窗口依然存在（只是变短），撤销语义必须显式 DEL。
 *
 * <p>【四问·边界与代价】本反例复用生产发证逻辑（而非自写一套 SET），
 * 保证对照实验只有"退出删不删键"单一变量——发证若也不同，
 * 缺陷归因就混了。stillValid 用 EXISTS（hasKey）而非 GET 全值：
 * 存在性观察不需要反序列化用户对象，一次 O(1) 命令即可。
 * 演示产生的令牌键走业务前缀 gavel:token:*（冻结键名），
 * 测试必须自追踪令牌列表显式删除（TestKeyCleanup 只扫测试前缀）。
 *
 * <p>语法机制：空操作方法体保留一行注释而非 {}——刻意的"无操作"
 * 必须显式可审计，静默空体在代码评审里容易被当成漏写。
 * Boolean.TRUE.equals(hasKey(...)) 防 null 拆箱 NPE（连接异常时
 * 模板可能返回 null），防御式读取与平台统一纪律。
 */
@Component
public class TokenNoLogoutDemo {

    /** 生产令牌服务：发证复用它的 issueToken（对照实验单一变量纪律） */
    private final TokenAuthService tokenAuthService;

    /** 字符串模板：EXISTS 观察令牌键存在性（键是纯字符串操作） */
    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 27-16】构造器注入：final 不可变，单构造器自动装配 */
    public TokenNoLogoutDemo(TokenAuthService tokenAuthService,
                             StringRedisTemplate stringRedisTemplate) {
        this.tokenAuthService = tokenAuthService;
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 27-16】发证：与生产完全一致（UUID + TOKEN 键 + TTL 2 小时）。
     *
     * <p>业务作用：反例的"登录"半边没有缺陷——缺陷只在退出半边。
     * 复用 issueToken 保证写入的键形/值形/TTL 与正解逐字节一致，
     * 测试对照时唯一变量是"退出是否 DEL"。
     */
    public String issueToken(GavelUser user) {
        return tokenAuthService.issueToken(user);
    }

    /**
     * 【文章 27-16】反例退出：空操作——模拟"只清客户端、服务端不删键"。
     *
     * <p>缺陷本体：真实事故里这里往往是"前端 removeItem('token') 后
     * 根本没调后端"，或后端 logout 只写了清 Session/记日志漏了 DEL。
     * 服务端令牌键原样存活，TTL 窗口内被窃令牌仍可冒用。
     * 刻意空实现 + 显式注释：让缺陷在代码里可见可审计，
     * 测试以 stillValid 前后对照实证。
     */
    public void logoutWithoutDelete(String token) {
        // 刻意不做任何服务端操作：缺陷就是"退出后 gavel:token:{token} 依然存活"
    }

    /**
     * 【文章 27-16】观察令牌是否仍有效：EXISTS 令牌键。
     *
     * <p>业务作用：测试探针——退出前 true、反例退出后仍 true（缺陷实证）、
     * 正解 logout 后 false（对照）。用 hasKey 而非 getUserByToken：
     * 存在性观察不必反序列化用户对象，也不触发 401 异常路径，
     * 布尔断言更直接。
     */
    public boolean stillValid(String token) {
        return Boolean.TRUE.equals(
                stringRedisTemplate.hasKey(RedisKeyConstants.TOKEN + token));
    }
}