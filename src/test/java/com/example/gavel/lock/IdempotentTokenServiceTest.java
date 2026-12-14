package com.example.gavel.lock;

import com.example.gavel.common.RedisKeyConstants;
import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.TestKeyLedger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【文章 27-16】【复杂】IdempotentTokenService 镜像测试：UUID+TTL 领票 / Lua 原子"校验即消费"。
 *
 * <p>验证什么：
 * <ol>
 *   <li>generate：令牌落盘（value=令牌本身）+ TTL≈30 分钟；</li>
 *   <li>consume 一次性：首次 true 且键消失，重放必 false（校验即消费）；</li>
 *   <li>错令牌拒绝且键原样保留（令牌是身份凭证，拿错票删不掉键）；</li>
 *   <li>键不存在（未领票/已过期）consume 统一 false；</li>
 *   <li>重新 generate 覆盖旧票：旧票作废、新票可用；</li>
 *   <li>并发 2 线程同时交同一张票：恰好 1 个 true（Lua 原子性实证）。</li>
 * </ol>
 *
 * <p>隔离纪律（leader 定向清理裁定）：requestId 用 ≥900000 的 nanoTime 派生
 * 唯一号避开种子数据；IDEMPOTENT+requestId 是真实业务键（不带测试前缀），
 * 写入前登记 TestKeyLedger，@AfterAll 精确 UNLINK——绝不 FLUSH/KEYS。
 * PER_CLASS 生命周期让非静态 @AfterAll 能访问实例字段 ledger。
 *
 * <p>【复杂】复杂点：①并发交票竞态——2 线程 CyclicBarrier 对齐同时
 * consume 同一张票恰 1 个 true：Lua 在 Redis 单线程内原子执行
 * 「GET 比对+DEL」，第一个脚本 DEL 后第二个 GET 已 nil；若「先 GET
 * 校验再 DEL」两步走，两线程可能同时通过校验双双下单（事故
 * 窗口）；②校验即消费一次性——返回 true 的同时键必须已消失
 * （TokenCheckOnlyDemo 反例的正例面，TTL 窗口内任意重放的漏洞
 * 从根上消失）；③错令牌防御——比对不匹配返回 0 不执行 DEL，
 * 伪造者破坏不了合法请求；④TTL 测量窗口 [29min,30min]。读者需
 * 注意：IDEMPOTENT 是真实业务键（无测试前缀），写入前必须登记
 * Ledger；重新 generate 覆盖旧票防旧页面残留票重放。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：UUID+TTL 领票/Lua 原子校验即消费全契约——
 *       generate 落盘 value=令牌本身 TTL≈30min、consume 一次性
 *       （首次 true 且键消失/重放必 false）、错令牌拒绝且键保留、
 *       键不存在统一 false、重新领票作废旧票、并发交同一票
 *       恰 1 个 true。</li>
 *   <li><b>②怎么测</b>：真实 Redis+Spring 上下文注入服务与
 *       StringRedisTemplate（直接观察键值/TTL/存在性）；requestId
 *       用 900000+nanoTime 派生唯一号，IDEMPOTENT 业务键写入前
 *       登记 TestKeyLedger、@AfterAll 精确 UNLINK（PER_CLASS 支持
 *       非静态清场）；TTL 用 getExpire 毫秒区间断言；并发用
 *       CyclicBarrier(2)+AtomicInteger+join(10s) 预算。</li>
 *   <li><b>③为什么可以这样测</b>：「恰 1 个 true」是与调度无关的
 *       原子性不变量——Lua 单线程执行保证无检查-消费竞态，性质
 *       断言合法；一次性/错票防御/覆盖作废是确定性契约精确断言；
 *       TTL 区间吸收执行耗时；唯一 requestId+Ledger 登记保证业务
 *       键不跨类碰撞且清场精确。</li>
 * </ul>
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class IdempotentTokenServiceTest extends AbstractEmbeddedRedisTest {

    private final IdempotentTokenService tokenService;

    /** 字符串模板：直接观察令牌键的值/TTL/存在性 */
    private final StringRedisTemplate stringRedisTemplate;

    /** 业务键登记清单：本类写入的全部 IDEMPOTENT 键，@AfterAll 精确清理 */
    private final TestKeyLedger ledger;

    /** 【文章 27-16】构造器注入：显式 @Autowired；ledger 用注入的模板构造（同库清理） */
    @Autowired
    IdempotentTokenServiceTest(IdempotentTokenService tokenService,
                               StringRedisTemplate stringRedisTemplate) {
        this.tokenService = tokenService;
        this.stringRedisTemplate = stringRedisTemplate;
        this.ledger = new TestKeyLedger(stringRedisTemplate);
    }

    /**
     * 唯一 requestId：900000 起步 + nanoTime 派生，跨测试/跨运行不碰撞。
     * 登记进 ledger——generate 会写 IDEMPOTENT+requestId，清场据此 UNLINK。
     */
    private String freshRequestId() {
        String requestId = String.valueOf(900_000L + System.nanoTime() % 1_000_000L);
        ledger.register(RedisKeyConstants.IDEMPOTENT + requestId);
        return requestId;
    }

    /**
     * 【文章 27-16】领票：UUID 令牌落盘且 value=令牌本身，TTL≈30 分钟。
     * 语法点：getExpire 毫秒断言 [29min, 30min]——SET 带 TTL 一条命令写入，
     * 过期自动作废，令牌不会无限堆积。
     */
    @Test
    void generateWritesUuidWithThirtyMinuteTtl() {
        String requestId = freshRequestId();

        String token = tokenService.generate(requestId);

        assertThat(token).as("令牌必须是不可预测的 UUID").isNotBlank();
        String key = RedisKeyConstants.IDEMPOTENT + requestId;
        assertThat(stringRedisTemplate.opsForValue().get(key))
                .as("value=令牌本身（存在性凭证+身份凭证双重职责）").isEqualTo(token);
        Long ttlMillis = stringRedisTemplate.getExpire(key, TimeUnit.MILLISECONDS);
        assertThat(ttlMillis).isNotNull()
                .isBetween(TimeUnit.MINUTES.toMillis(29), TimeUnit.MINUTES.toMillis(30));
    }

    /**
     * 【文章 27-16】校验即消费：首次 true 的同时键已被 Lua 删除，重放必 false。
     * 这是"只校验不删"反例（TokenCheckOnlyDemo）的正例面——
     * TTL 窗口内重放任意多次的漏洞从根上消失。
     */
    @Test
    void consumeIsOneShotAndDeletesKey() {
        String requestId = freshRequestId();
        String token = tokenService.generate(requestId);

        assertThat(tokenService.consume(requestId, token)).isTrue();
        assertThat(stringRedisTemplate.hasKey(RedisKeyConstants.IDEMPOTENT + requestId))
                .as("返回 true 的同时键必须已消失（原子比较删除）").isFalse();
        assertThat(tokenService.consume(requestId, token))
                .as("同一令牌第二次提交必然拒绝").isFalse();
    }

    /**
     * 【文章 27-16】错令牌拒绝且键保留：拿错票的人删不掉键，真票随后仍可用。
     * Lua GET 比对不匹配返回 0，不执行 DEL——伪造者无法破坏合法请求。
     */
    @Test
    void consumeRejectsWrongTokenAndKeepsKey() {
        String requestId = freshRequestId();
        String token = tokenService.generate(requestId);

        assertThat(tokenService.consume(requestId, "forged-token")).isFalse();
        assertThat(stringRedisTemplate.opsForValue().get(RedisKeyConstants.IDEMPOTENT + requestId))
                .as("拒绝后键值必须原样保留").isEqualTo(token);
        assertThat(tokenService.consume(requestId, token)).isTrue();
    }

    /**
     * 【文章 27-16】键不存在统一拒绝：未领票/已过期/已消费三种情况语义一致。
     * Lua GET 返回 false（nil），比对不成立返回 0——不存在的票绝不放行。
     */
    @Test
    void consumeReturnsFalseWhenKeyMissing() {
        String requestId = freshRequestId();

        assertThat(tokenService.consume(requestId, "any-token")).isFalse();
    }

    /**
     * 【文章 27-16】重新领票作废旧票：同 requestId 再 generate 覆盖旧值。
     * 旧页面残留票提交被拒（比较不匹配），新票正常消费——防旧票重放。
     */
    @Test
    void regenerateInvalidatesOldToken() {
        String requestId = freshRequestId();
        String oldToken = tokenService.generate(requestId);
        String newToken = tokenService.generate(requestId);

        assertThat(newToken).isNotEqualTo(oldToken);
        assertThat(tokenService.consume(requestId, oldToken))
                .as("旧票已被覆盖，提交必须拒绝").isFalse();
        assertThat(tokenService.consume(requestId, newToken)).isTrue();
    }

    /**
     * 【文章 27-16】并发交票恰一人成功：2 线程 CyclicBarrier 对齐后同时 consume。
     * Lua 脚本在 Redis 单线程内原子执行——第一个脚本 DEL 后第二个 GET 已 nil。
     * 若"先 GET 校验再 DEL"两步走，两线程可能同时通过校验双双下单（事故窗口）。
     */
    @Test
    void concurrentConsumeExactlyOneWins() throws Exception {
        String requestId = freshRequestId();
        String token = tokenService.generate(requestId);
        CyclicBarrier barrier = new CyclicBarrier(2);
        AtomicInteger successes = new AtomicInteger();

        Runnable submitter = () -> {
            try {
                barrier.await(5, TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
            if (tokenService.consume(requestId, token)) {
                successes.incrementAndGet();
            }
        };
        Thread a = new Thread(submitter, "token-a");
        Thread b = new Thread(submitter, "token-b");
        a.start();
        b.start();
        a.join(10_000);
        b.join(10_000);

        assertThat(successes.get()).as("原子校验即消费：并发重放恰 1 个成功").isEqualTo(1);
    }

    /** 【文章 27-16】类级清场：登记清单精确 UNLINK（库号跟随写连接，绝不越界） */
    @AfterAll
    void cleanupKeys() {
        ledger.unlinkRegistered();
    }
}