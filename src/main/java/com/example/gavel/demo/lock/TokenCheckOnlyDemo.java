package com.example.gavel.demo.lock;

import com.example.gavel.common.RedisKeyConstants;
import com.example.gavel.lock.IdempotentTokenService;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * 【文章 27-16】反例 Demo：幂等令牌只 GET 校验不删除——TTL 窗口内重放任意多次全部成功。
 * （演进对照：IdempotentTokenService.consume 的共享 Lua"校验即消费"，第二次必拒）
 *
 * <p>═══ 类头四问 ═══
 *
 * <p><b>① 为什么用它（不用会怎样）</b>：本类是<b>刻意保留的反例</b>。
 * 幂等校验最直觉的写法是"GET 出令牌比对，匹配就放行"——校验通过后键还在，
 * 同一个令牌在 TTL（30 分钟）内可以重放任意多次：双击提交、超时重试、
 * 恶意重放全部穿透，防重形同虚设。更隐蔽的变体是"先 GET 校验再 DEL"两步走：
 * 两个并发请求可能同时通过 GET 校验、双双执行业务——检查与消费之间的窗口
 * 就是事故窗口。反例把"重放 3 次全成功"量化实证，与原子 consume 的
 * "第一次 true、第二次 false"对照，讲清"校验即消费"为什么必须原子。
 *
 * <p><b>② 利用 Redis 的什么性质</b>：
 * <ul>
 *   <li><b>GET 只读不销毁</b>（反例暴露的性质）：读操作不改变键的存在性，
 *       校验通过≠令牌已消费，重放者看到的键与原请求一模一样；</li>
 *   <li><b>EVAL 脚本原子性</b>（正例性质）：共享脚本 COMPARE_AND_DEL 把
 *       "值匹配才删除"压成一个命令，返回 1 的同时键已消失——两个并发
 *       重放只有一个能拿到 1，窗口从根上消失。</li>
 * </ul>
 *
 * <p><b>③ 怎么实现</b>：demonstrate 先用正例 IdempotentTokenService.generate
 * 发一张真令牌（键=IDEMPOTENT+requestId，value=令牌，TTL 30 分钟）；
 * 反例路径连续 3 次只 GET 比对不 DEL，统计成功次数（=3，重放实证）；
 * 正例路径 consume 两次（第一次 true 且键已删、第二次 false，一次性实证）。
 * 注意顺序：反例在前正例在后——反例不删键，不影响正例首次消费。
 *
 * <p><b>④ 同等或更优替代（只列同等或更好，附边界）</b>：
 * <ul>
 *   <li><b>Lua 原子比较并删除（更优，正例）</b>：IdempotentTokenService.consume
 *       执行共享脚本 RedisScripts.COMPARE_AND_DEL_SCRIPT，校验即消费；</li>
 *   <li><b>DB 唯一约束（持久性更优）</b>：请求唯一号建 UNIQUE 索引，重复插入
 *       违反约束被拒，防重记录永久落盘不怕 Redis 丢键——资金场景的最终防线，
 *       与令牌方案常组合使用（令牌挡交互式重放，唯一约束兜底）；</li>
 *   <li><b>Redis 8.4+ DELEX key IFEQ value（原生更优）</b>：原生比较并删除，
 *       语义等价更简洁；当前云端 8.2.13 尚无此命令，升级后应迁移。</li>
 * </ul>
 *
 * <p>语法机制：反例的 GET 用 StringRedisTemplate（与令牌写入同一序列化器，
 * 字节级一致才能 equals 匹配）；requestId 必须每次演示唯一（测试用
 * nanoTime 派生），否则上一轮残留令牌会污染本轮断言。本类只在 demo 包
 * 与测试中出现，主链路绝不引用。
 */
@Component("lockTokenCheckOnlyDemo")
public class TokenCheckOnlyDemo {

    /** 反例重放次数：3 次——足以实证"窗口内任意多次"，又不浪费测试时间 */
    private static final int REPLAY_TIMES = 3;

    /** 字符串模板：反例直接裸 GET 比对（不走正例的原子消费封装） */
    private final StringRedisTemplate stringRedisTemplate;

    /** 正例服务：发真令牌+原子消费，作对照（反例与正例共用同一张票） */
    private final IdempotentTokenService idempotentTokenService;

    /** 【文章 27-16】构造器注入：双依赖 final 不可变 */
    public TokenCheckOnlyDemo(StringRedisTemplate stringRedisTemplate,
                              IdempotentTokenService idempotentTokenService) {
        this.stringRedisTemplate = stringRedisTemplate;
        this.idempotentTokenService = idempotentTokenService;
    }

    /**
     * 【文章 27-16】反例实测结果：重放成功次数与正例两次消费的事实。
     * checkOnlySuccesses=3（重放全成功，防重失效实证）；
     * consumeFirst=true、consumeSecond=false（校验即消费，一次性实证）。
     */
    public static class Outcome {

        /** 反例"只校验不删"路径的重放成功次数（==REPLAY_TIMES 即事故成立） */
        private final int checkOnlySuccesses;

        /** 正例首次消费结果（true=校验通过且键已删） */
        private final boolean consumeFirst;

        /** 正例二次消费结果（false=重放必拒） */
        private final boolean consumeSecond;

        /** 【文章 27-16】全参构造：事实一次给齐，只读 */
        public Outcome(int checkOnlySuccesses, boolean consumeFirst, boolean consumeSecond) {
            this.checkOnlySuccesses = checkOnlySuccesses;
            this.consumeFirst = consumeFirst;
            this.consumeSecond = consumeSecond;
        }

        /** 【文章 27-16】重放成功次数访问器 */
        public int getCheckOnlySuccesses() {
            return checkOnlySuccesses;
        }

        /** 【文章 27-16】首次消费事实访问器 */
        public boolean isConsumeFirst() {
            return consumeFirst;
        }

        /** 【文章 27-16】二次消费事实访问器 */
        public boolean isConsumeSecond() {
            return consumeSecond;
        }
    }

    /**
     * 【文章 27-16】反例主方法：同一张令牌，反例重放 3 次全过 vs 正例第二次必拒。
     *
     * <p>业务作用（反例演示）：量化"只校验不消费"的重放漏洞——30 分钟 TTL
     * 内攻击者拿着截获的令牌可无限次提交；正例 consume 第一次收票即销毁，
     * 后续一律拒绝。两个路径共用同一张票，对照才有说服力。
     *
     * <p>语法机制：反例循环里每次 GET 都读到同一个令牌（键从未被删），
     * equals 匹配即计数——这正是"校验通过但票还在"的病灶；正例 consume
     * 执行共享 Lua，第一次返回 1 的同时 DEL 已生效，第二次 GET 为 nil
     * 比较不匹配返回 0。顺序不可颠倒：若正例先消费，反例读不到键，
     * 重放演示就失真了。
     *
     * @param requestId 业务请求唯一号（测试必须传唯一值，键=IDEMPOTENT+requestId）
     * @return 三个断言事实（测试断言 3/true/false）
     */
    public Outcome demonstrate(String requestId) {
        // 正例发一张真令牌：键 IDEMPOTENT+requestId，值=令牌本身，TTL 30 分钟
        String token = idempotentTokenService.generate(requestId);
        String key = RedisKeyConstants.IDEMPOTENT + requestId;

        // 反例路径：连续 3 次只 GET 比对不 DEL——键一直在，重放全成功
        int checkOnlySuccesses = 0;
        for (int i = 0; i < REPLAY_TIMES; i++) {
            String stored = stringRedisTemplate.opsForValue().get(key);
            if (token.equals(stored)) {
                // 病灶：校验通过就放行业务，票没被收走——下一次重放照样通过
                checkOnlySuccesses++;
            }
        }

        // 正例路径：原子"校验即消费"。第一次 true（键已删），第二次 false
        boolean consumeFirst = idempotentTokenService.consume(requestId, token);
        boolean consumeSecond = idempotentTokenService.consume(requestId, token);

        return new Outcome(checkOnlySuccesses, consumeFirst, consumeSecond);
    }
}