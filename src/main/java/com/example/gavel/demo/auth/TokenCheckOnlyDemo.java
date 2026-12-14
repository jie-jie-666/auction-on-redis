package com.example.gavel.demo.auth;

import com.example.gavel.common.RedisKeyConstants;
import com.example.gavel.common.RedisScripts;
import com.example.gavel.common.TtlConstants;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.UUID;

/**
 * 【文章 27-16】反例演示：防重令牌只 GET 校验存在性、不消费——TTL 窗口内可无限重放。
 *
 * <p>【四问·是什么】一个刻意保留缺陷的演示组件（demo 包专用，本体代码
 * 严禁此写法）。发证与生产 SettlementService 同构（UUID + ORDER_TOKEN
 * 键 userId 命名空间 + 值=token 本身 + TTL 30 分钟），但校验方法
 * checkOnly 只做 GET 比对、<b>不删键</b>——同一令牌在 TTL 窗口内
 * 每次校验都通过，防重形同虚设。consumeAtomically 提供正解对照
 * （共享 COMPARE_AND_DEL 脚本，校验即消费）。
 *
 * <p>【四问·为什么需要它（反例的警示价值）】"只校验不删"是防重令牌
 * 最常见的实现缺陷：开发者把令牌当"密码"校验（存在且匹配即放行），
 * 忘了它本质是"一次性票根"（检票即撕毁）。后果：用户双击/网络重试/
 * 恶意重放，同一令牌重复提交支付/下单全部通过——防重目标完全落空。
 * 更隐蔽的变体是"先 GET 比对、再 DEL"两步走：两条命令之间存在竞态
 * 窗口，并发双请求可同时通过 GET 校验双双放行（与 M2 锁释放
 * "GET 比对后 DEL 删掉别人的锁"同构缺陷）。本反例让两种形态的
 * 缺陷都可被测试实证：checkOnly 连续两次 true 证明可重放；
 * consumeAtomically 第二次返回 false 证明原子消费堵死重放。
 *
 * <p>【四问·替代方案】只列同等或更优：
 * <ol>
 *   <li><b>Lua COMPARE_AND_DEL 校验即消费（平台正解）</b>（更优）：
 *       Redis 单线程执行脚本期间不插队，比较+删除不可分割，
 *       并发双提交只有一个返回 1。RedisScripts 共享脚本单一来源，
 *       严禁自写字符串副本（冻结契约）。</li>
 *   <li><b>GETDEL 命令（Redis 6.2+）</b>（同等原子性）：取值即删，
 *       调用方比对取回值；一条命令同样无竞态窗口。代价是版本门槛
 *       （内嵌 5.0.14 不支持，需 @RequiresRedisVersion("6.2") 守卫），
 *       且"先删后比"语义下比对失败令牌也已作废——与脚本方案一致。
 *       本平台统一走 Lua 脚本，5.x/7.x/8.x 全版本可用。</li>
 *   <li><b>数据库唯一约束兜底</b>（更优的持久正确性）：支付流水表
 *       UNIQUE(orderId) 让重复推进在数据库层被拒，重启不丢；
 *       令牌层防重放 + 数据库层防重复是纵深防御，两者叠加最稳。</li>
 * </ol>
 *
 * <p>【四问·边界与代价】键形与 SettlementService 完全一致
 * （ORDER_TOKEN+userId+":"+token，值=token 本身）：userId 命名空间
 * 让他人即便拿到令牌串也拼不出存在的键。checkOnly 的 GET 比对
 * 用 equals 而非 ==（字符串内容比较）；键不存在时 GET 返回 null，
 * token.equals(null) 恒 false——"过期/已消费/伪造"统一拒绝，
 * 与脚本方案的语义一致，差别只在"消费不消费"。
 * 演示键走业务前缀 gavel:order:token:*（冻结键名），测试自追踪
 * 键列表显式删除（TestKeyCleanup 只扫测试前缀）。
 *
 * <p>语法机制：stringRedisTemplate.execute(script, List.of(key), argv)
 * 首次 EVAL 之后自动 EVALSHA；返回 Long（1=消费成功，0=拒绝），
 * null 防御同判拒绝。List.of 不可变列表传 KEYS——键必须走 KEYS
 * 而非拼进脚本文本（Cluster 槽位路由依赖它）。
 */
@Component("authTokenCheckOnlyDemo")
public class TokenCheckOnlyDemo {

    /** 字符串模板：令牌是纯字符串值，SET/GET/脚本全用它（无需 JSON 序列化器） */
    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 27-16】构造器注入：final 不可变，单构造器自动装配 */
    public TokenCheckOnlyDemo(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 27-16】发证：与生产 SettlementService 同构的一次性支付令牌。
     *
     * <p>业务作用：反例的"发证"半边没有缺陷——键形/值形/TTL 与正解
     * 逐字节一致，对照实验唯一变量是"校验时消不消费"。
     * SET 带 TTL 一条命令原子完成写值+设过期（30 分钟决策窗口）。
     */
    public String issueOrderToken(long userId) {
        String token = UUID.randomUUID().toString();
        String key = RedisKeyConstants.ORDER_TOKEN + userId + ":" + token;
        stringRedisTemplate.opsForValue().set(key, token, TtlConstants.ORDER_TOKEN);
        return token;
    }

    /**
     * 【文章 27-16】反例校验：只 GET 比对、不删键——令牌可无限重放。
     *
     * <p>缺陷本体：存在且匹配即放行，令牌在 TTL 窗口内每次校验都 true。
     * 用户双击/网络重试/恶意重放全部通过，防重目标落空。
     * 刻意保留 GET-only 形态 + 显式注释：让缺陷可见可审计，
     * 测试以"连续两次 checkOnly 均 true"实证。
     *
     * <p>语法点：GET 不存在返回 null，token.equals(null) 恒 false，
     * 无 NPE；equals 内容比较（== 是引用比较，字符串池外必不等）。
     */
    public boolean checkOnly(long userId, String token) {
        String key = RedisKeyConstants.ORDER_TOKEN + userId + ":" + token;
        String stored = stringRedisTemplate.opsForValue().get(key);
        // 刻意只比对不删除：缺陷就是"校验通过后令牌依然存活，可重放"
        return token.equals(stored);
    }

    /**
     * 【文章 27-16】正解对照：共享 Lua 脚本校验即消费（原子，无竞态窗口）。
     *
     * <p>业务作用：与 checkOnly 同一令牌对照——首次消费返回 true
     * （键已删），第二次返回 false（键不存在），重放被堵死。
     * 脚本取自 RedisScripts 共享常量（冻结契约：严禁自写副本），
     * 与 SettlementService.payOrder 用的是同一条。
     *
     * <p>语法点：返回 Long 可能为 null（连接异常），null 与 0 同判
     * 拒绝——防御式读取；consumed == 1L 拆箱比较（Long 与 long
     * 比较自动拆箱，null 已先行排除）。
     */
    public boolean consumeAtomically(long userId, String token) {
        String key = RedisKeyConstants.ORDER_TOKEN + userId + ":" + token;
        Long consumed = stringRedisTemplate.execute(
                RedisScripts.COMPARE_AND_DEL_SCRIPT, List.of(key), token);
        return consumed != null && consumed == 1L;
    }
}