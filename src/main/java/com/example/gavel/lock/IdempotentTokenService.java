package com.example.gavel.lock;

import com.example.gavel.common.RedisKeyConstants;
import com.example.gavel.common.RedisScripts;
import com.example.gavel.common.TtlConstants;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.UUID;

/**
 * 【文章 27-12】【文章 27-16】【文章 29-8】幂等令牌服务：UUID+TTL 生成，Lua 原子"校验即消费"。
 * （本类消费路径执行共享 Lua 脚本 RedisScripts.COMPARE_AND_DEL_SCRIPT，故含 Lua 类三标注）
 *
 * <p>═══ 类头四问 ═══
 *
 * <p><b>① 为什么用它（不用会怎样）</b>：用户双击提交、网络超时重试、前端重复
 * 发起请求，都会让同一笔业务被执行多次——重复下单、重复扣款。幂等令牌把
 * "一次业务机会"物化成一张一次性票：进入表单页先领票（generate），提交时交票
 * （consume），票被收走后再提交一律拒绝。没有它，防重只能靠业务字段拼唯一键，
 * 覆盖不了"无天然唯一键"的操作。
 *
 * <p><b>② 利用 Redis 的什么性质</b>：
 * <ul>
 *   <li><b>SET + TTL</b>：令牌键带过期（30 分钟，对齐"浏览→提交"决策时长），
 *       过期自动作废，不会无限堆积；</li>
 *   <li><b>EVAL 脚本原子性</b>：consume 执行共享脚本 COMPARE_AND_DEL——
 *       "值匹配才删除"一个原子命令完成，<b>校验即消费</b>：返回 1 的同时键已消失，
 *       同一令牌第二次提交必然返回 0。两个并发请求同时交票，只有一个能拿到 1。</li>
 * </ul>
 *
 * <p><b>③ 怎么实现</b>：generate(requestId) 生成 UUID 令牌，SET 到
 * IDEMPOTENT+requestId（value=令牌本身），返回给前端；consume(requestId, token)
 * 以令牌为期望值执行比较并删除，1=校验通过且已消费，0=拒绝（令牌错/已消费/过期）。
 *
 * <p><b>④ 同等或更优替代（只列同等或更好，附边界）</b>：
 * <ul>
 *   <li><b>DB 唯一约束（持久性更优）</b>：业务表对请求唯一号建 UNIQUE 索引，
 *       重复插入直接违反约束被拒——防重记录随业务数据永久落盘，不受 TTL 限制、
 *       不怕 Redis 故障丢键。适合"必须永久防重"的资金场景；令牌方案胜在
 *       交互式预发放（先领票后提交）与跨服务通用，两者常组合使用；</li>
 *   <li><b>Redis 8.4+ DELEX key IFEQ value（原生更优）</b>：8.4 起原生
 *       "比较并删除"命令，无需维护 Lua 脚本、无 EVALSHA 缓存管理，语义与本方案
 *       完全等价且更简洁。当前云端 8.2.13 尚无此命令，Lua 是 8.4 之前的正解；
 *       升级后应迁移到 DELEX IFEQ（更简单优先）。</li>
 * </ul>
 *
 * <p>═══ 修正"只校验不删"的重放坑（反例见 demo.lock.TokenCheckOnlyDemo） ═══
 * 若 consume 只 GET 比对存在性而不删除：TTL 窗口内同一令牌可重放任意多次，
 * 防重形同虚设。若先 GET 校验再 DEL 两步走：两个并发请求可能同时通过 GET
 * 校验、双双下单——检查与消费之间的窗口就是事故窗口。原子比较删除让
 * "校验+消费"不可分割，窗口从根上消失。
 *
 * <p>语法机制：value=令牌本身（而非固定占位值）——consume 的期望值就是令牌，
 * 拿错令牌的人即使知道 requestId 也删不掉键（比较不匹配返回 0），
 * 令牌同时承担"存在性凭证"与"身份凭证"双重职责。
 */
@Component
public class IdempotentTokenService {

    /** 唯一依赖：字符串模板（令牌是 UUID 纯字符串，与 Lua GET 字节级一致） */
    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 27-16】构造器注入：final 不可变，显式可测试 */
    public IdempotentTokenService(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 27-16】生成幂等令牌：UUID + TTL 写入 IDEMPOTENT+requestId，返回令牌。
     *
     * <p>业务作用：进入提交页时调用，前端把令牌随表单一起提交。requestId 是
     * 业务请求唯一号（如页面会话号），同一 requestId 重复 generate 会<b>覆盖</b>
     * 旧令牌——重新领票即作废旧票，旧票提交将被拒绝（防止旧页面残留票重放）。
     *
     * <p>语法机制：SET 带 TTL 一条命令写入（TtlConstants.ORDER_TOKEN=30 分钟，
     * 过期自动作废）；UUID.randomUUID 碰撞概率可忽略，不可预测防伪造。
     *
     * @param requestId 业务请求唯一号（键后缀）
     * @return 一次性令牌字符串（前端保存，提交时回传）
     */
    public String generate(String requestId) {
        String token = UUID.randomUUID().toString();
        // value=令牌本身：consume 时以它为期望值做比较并删除
        stringRedisTemplate.opsForValue().set(
                RedisKeyConstants.IDEMPOTENT + requestId, token, TtlConstants.ORDER_TOKEN);
        return token;
    }

    /**
     * 【文章 27-12】【文章 27-16】【文章 29-8】消费令牌：Lua 原子"校验即消费"，重放必拒。
     *
     * <p>业务作用：提交业务前调用，返回 true 才放行执行；执行失败是否补发令牌
     * 由业务决定（本服务只管票的一次性）。同一令牌第二次调用必然 false——
     * 键在第一次消费时已被脚本删除。
     *
     * <p>语法机制：execute(COMPARE_AND_DEL_SCRIPT, List.of(key), token)：
     * 脚本内 GET 比对==token 才 DEL，返回 Long 1=成功（键已删）/0=拒绝
     * （令牌不匹配、已被消费、已过期三种情况统一拒绝，语义都正确）。
     * 严禁自写脚本字符串副本——共享常量是原子语义的单一来源。
     *
     * @param requestId 业务请求唯一号（与 generate 时一致）
     * @param token     前端回传的令牌
     * @return true=校验通过且已消费（可执行业务）；false=拒绝（重复/伪造/过期）
     */
    public boolean consume(String requestId, String token) {
        Long result = stringRedisTemplate.execute(
                RedisScripts.COMPARE_AND_DEL_SCRIPT,
                List.of(RedisKeyConstants.IDEMPOTENT + requestId), token);
        return result != null && result == 1L;
    }
}