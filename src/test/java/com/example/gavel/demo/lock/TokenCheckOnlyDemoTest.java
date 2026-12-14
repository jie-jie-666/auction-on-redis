package com.example.gavel.demo.lock;

import com.example.gavel.common.RedisKeyConstants;
import com.example.gavel.lock.IdempotentTokenService;
import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.TestKeyLedger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【文章 27-16】【复杂】TokenCheckOnlyDemo 镜像测试：幂等令牌"只校验不消费"的重放漏洞实证。
 *
 * <p>验证什么（与反例主代码注释一一对应）：
 * <ol>
 *   <li>反例路径：同一张真令牌连续 3 次只 GET 比对不 DEL，全部通过
 *       （checkOnlySuccesses==3）——TTL 窗口内重放任意多次，防重形同虚设；</li>
 *   <li>正例路径：原子 consume 第一次 true（校验即消费，键已删）、
 *       第二次 false（重放必拒）——共享 Lua COMPARE_AND_DEL 的一次性语义；</li>
 *   <li>消费后键消失：hasKey==false，GET 校验路径从此也读不到票。</li>
 * </ol>
 *
 * <p>隔离纪律（登记清单机制，复用者必读）：本测试走<b>真实业务键</b>
 * IDEMPOTENT+requestId（不带测试前缀，TestKeyCleanup 的 SCAN 扫不到），
 * 故用 TestKeyLedger：requestId 每次 nanoTime 派生唯一（避开种子与上一轮残留），
 * 写入前 register 登记，@AfterAll 对登记清单精确 UNLINK——
 * 绝不 FLUSHDB/KEYS *。PER_CLASS 生命周期让 @AfterAll 可用非静态方法访问实例字段。
 *
 * <p>【复杂】复杂点：①Lua COMPARE_AND_DEL 原子消费对照——反例只 GET
 * 比对不 DEL（3 次全过，TTL 窗口内无限重放），正例共享 Lua 脚本比较+删除
 * 不可分割（首次 true 键即删、二次 false），一次性语义由 Redis 单线程
 * 执行模型保证；②真实业务键登记清单机制——IDEMPOTENT+requestId 不带
 * 测试前缀，TestKeyCleanup 的 SCAN 扫不到，必须 TestKeyLedger 写入前
 * register 登记（失败路径残留也被覆盖）、@AfterAll 对清单精确 UNLINK；
 * ③requestId 唯一化——900000 起步 + nanoTime 派生避开种子与上一轮残留；
 * ④PER_CLASS 生命周期——@AfterAll 非静态方法访问注入的 ledger 字段；
 * ⑤顺序不可颠倒——反例在前正例在后（反例不删键不影响正例首次消费）。
 * 读者需注意：本类与 demo/auth/TokenCheckOnlyDemoTest 同名不同文件——
 * auth 包那类对照支付令牌（ORDER_TOKEN 命名空间），本类对照幂等令牌
 * （IDEMPOTENT+requestId，复用生产 IdempotentTokenService 发真票）。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：幂等令牌"只校验不消费"的重放漏洞与原子消费正解
 *       对照，对应防重提交的一次性票根语义：反例 3 次重放全过
 *       （checkOnlySuccesses==3）；正例首次 true 二次 false；消费后键消失
 *       （hasKey==false，GET 校验路径从此也读不到票）。</li>
 *   <li><b>②怎么测</b>：真实 Redis + 容器 demo + 生产 IdempotentTokenService
 *       发真令牌；Outcome 三事实断言 + hasKey 直查 Redis 端键存在性
 *       （返回值与数据状态是两个独立事实）；freshRequestId 生成即登记
 *       业务键，@AfterAll ledger.unlinkRegistered() 精确清场。</li>
 *   <li><b>③为什么可以这样测</b>：Lua 原子性由 Redis 单线程保证，顺序
 *       调用即可证明一次性语义（并发裁决在脚本内完成）；反例不删键故
 *       反例在前正例在后的顺序是单一变量对照的前提；真实业务键必须
 *       登记清单精确删（平台隔离纪律：绝不 FLUSHDB/KEYS *）；写入前
 *       登记保证失败路径残留也被清理覆盖；nanoTime 派生唯一 id 避开
 *       种子与跨轮残留。</li>
 * </ul>
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TokenCheckOnlyDemoTest extends AbstractEmbeddedRedisTest {

    /** 反例主角：只 GET 校验不删除 vs 正例原子消费对照 */
    private final TokenCheckOnlyDemo demo;

    /** 正例服务：发真令牌（generate）与原子消费（consume） */
    private final IdempotentTokenService idempotentTokenService;

    /** 业务键登记清单：IDEMPOTENT+requestId 全部登记，@AfterAll 精确 UNLINK */
    private final TestKeyLedger ledger;

    /** 字符串模板：断言消费后键的存在性（Redis 端事实） */
    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 27-16】构造器注入：显式 @Autowired（测试构造器默认不自动装配） */
    @Autowired
    TokenCheckOnlyDemoTest(TokenCheckOnlyDemo demo,
                           IdempotentTokenService idempotentTokenService,
                           StringRedisTemplate stringRedisTemplate) {
        this.demo = demo;
        this.idempotentTokenService = idempotentTokenService;
        this.stringRedisTemplate = stringRedisTemplate;
        this.ledger = new TestKeyLedger(stringRedisTemplate);
    }

    /**
     * 【文章 27-16】唯一 requestId：900000 起步 + nanoTime 派生，避开种子数据；
     * 生成即登记对应业务键（写入前登记，失败路径残留也被清理覆盖）。
     */
    private String freshRequestId() {
        String requestId = String.valueOf(900_000L + System.nanoTime() % 1_000_000L);
        ledger.register(RedisKeyConstants.IDEMPOTENT + requestId);
        return requestId;
    }

    /**
     * 【文章 27-16】重放漏洞量化：反例 3 次全过 vs 正例第二次必拒。
     *
     * <p>语法点：反例循环里每次 GET 都读到同一个令牌（键从未被删），
     * equals 匹配即计数——"校验通过但票还在"就是病灶；正例 consume 执行
     * 共享 Lua，第一次返回 1 的同时 DEL 已生效，第二次 GET 为 nil 比较
     * 不匹配返回 0。顺序不可颠倒：反例在前正例在后（反例不删键，
     * 不影响正例首次消费）。
     */
    @Test
    void checkOnlyReplaysAllSucceedWhileConsumeIsOneShot() {
        String requestId = freshRequestId();

        TokenCheckOnlyDemo.Outcome outcome = demo.demonstrate(requestId);

        assertThat(outcome.getCheckOnlySuccesses())
                .as("只校验不消费：TTL 窗口内重放 3 次必须全部成功（防重失效实证）")
                .isEqualTo(3);
        assertThat(outcome.isConsumeFirst())
                .as("正例首次消费必须成功（校验即消费）").isTrue();
        assertThat(outcome.isConsumeSecond())
                .as("正例二次消费必须拒绝（票已销毁，重放必拒）").isFalse();
    }

    /**
     * 【文章 27-16】消费后键消失：原子 consume 成功的同时 DEL 已生效，
     * hasKey==false——此后连反例的 GET 校验路径也读不到票，重放窗口彻底关闭。
     *
     * <p>语法点："抛了异常/返回 true"与"数据状态"是两个独立事实，
     * 必须直接查键存在性才算完整实证（与返回值断言互为补充）。
     */
    @Test
    void consumedTokenKeyIsGone() {
        String requestId = freshRequestId();
        String token = idempotentTokenService.generate(requestId);
        String key = RedisKeyConstants.IDEMPOTENT + requestId;
        assertThat(stringRedisTemplate.hasKey(key)).as("发票后键必须存在").isTrue();

        assertThat(idempotentTokenService.consume(requestId, token)).isTrue();

        assertThat(stringRedisTemplate.hasKey(key))
                .as("原子消费成功后键必须已删除（校验即消费，不留重放窗口）").isFalse();
    }

    /** 【文章 27-16】类级清场：对登记清单精确 UNLINK（业务键不带测试前缀） */
    @AfterAll
    void cleanupLedger() {
        ledger.unlinkRegistered();
    }
}