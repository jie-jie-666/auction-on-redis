package com.example.gavel;

import com.example.gavel.common.RedisScripts;
import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.TestKeyCleanup;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【文章 27-16】【复杂】共享 Lua 脚本契约实测：COMPARE_AND_DEL_SCRIPT 三分支 + 令牌重放拒绝。
 *
 * <p>验证什么（脚本语义的完整真值表）：
 * <ol>
 *   <li>值匹配 → 返回 1 且键消失（锁安全释放 / 令牌消费成功）；</li>
 *   <li>值不匹配 → 返回 0 且键值原样保留（绝不误删他人锁）；</li>
 *   <li>键不存在 → 返回 0（锁已过期 / 令牌已被消费，同样拒绝）；</li>
 *   <li>同一令牌二次提交 → 第二次返回 0（校验即消费，TTL 内重放被拒）。</li>
 * </ol>
 *
 * <p>业务作用：这条脚本是 M2 锁释放与 M4 防重令牌的共同地基，
 * 语义错一个分支就是生产事故（误删他人锁→互斥失效；只校验不消费→
 * 重复下单）。契约冻结前必须把四个场景全部实测钉死。
 *
 * <p>语法机制：execute(script, keys, args...) 是 RedisTemplate 的脚本入口——
 * keys 走 KEYS 数组（Cluster 路由依据），args 走 ARGV 数组；
 * StringRedisTemplate 键值都是 StringRedisSerializer，期望值直接传字符串。
 * 返回 Long 由脚本 setResultType(Long.class) 声明（Redis 整数回复→Long）。
 * 首次 EVAL 之后客户端自动改走 EVALSHA（服务端脚本缓存），本测试
 * 四个方法连续执行同脚本，顺带覆盖 EVALSHA 路径。
 *
 * <p>接入方式：继承 AbstractEmbeddedRedisTest 获得完整容器 + 内嵌 Redis；
 * 键一律 TestKeyCleanup 前缀，@AfterAll 定向清场（SCAN+UNLINK，只删自己）。
 *
 * <p>【复杂】复杂点：Lua 原子性语义——「比较+删除」在服务端单线程原子
 * 执行不可分割，这是 M2 锁释放不误删他人锁、M4 令牌校验即消费的根基。
 * 为什么这样测：原子性由 Redis 执行模型保证，无需并发编排去「证明」；
 * 本测试钉的是脚本分支逻辑的完整真值表（含 Lua 类型语义：GET 不存在
 * 返回 false，false==字符串恒假走 else，无需特判键缺失）。读者需注意：
 * 重放拒绝是时序性质——第二次调用必在第一次删除之后，确定性成立；
 * 返回值 Long 由 setResultType 声明决定，首次 EVAL 后客户端自动改走
 * EVALSHA（服务端脚本缓存），四方法连续执行顺带覆盖缓存路径。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：COMPARE_AND_DEL_SCRIPT 四分支真值表：值匹配→1
 *       且键消失；值不匹配→0 且键值原样；键不存在→0；同令牌二次提交
 *       →0（校验即消费，TTL 内重放被拒）——M2 锁释放与 M4 防重的共同地基。</li>
 *   <li><b>②怎么测</b>：继承基类获完整容器+真实内嵌 Redis（非模拟桩，
 *       脚本在真实服务端执行）；StringRedisTemplate.execute 直发脚本
 *       （keys→KEYS 数组供 Cluster 路由，args→ARGV）；每分支断言返回值+
 *       键状态（hasKey/GET 读回）双证据；键走 runId 前缀，@AfterAll
 *       SCAN+UNLINK 定向清场；timeout=30s 预算基类继承。</li>
 *   <li><b>③为什么可以这样测</b>：脚本语义是确定性契约——四分支可穷举，
 *       单线程顺序调用即覆盖全部输入形态，精确断言合法；拒绝分支后
 *       GET 读回原值证明脚本无副作用（只校验不删的误实现会在重放
 *       断言处红）；真实服务端而非 mock 是必需的：EVAL/EVALSHA 缓存、
 *       Lua 类型转换都是服务端行为，桩测不到；语义错一个分支就是生产
 *       事故（误删他人锁→互斥失效；只校验不消费→重复下单），契约
 *       冻结前必须四场景全部实测钉死。</li>
 * </ul>
 */
class RedisScriptsTest extends AbstractEmbeddedRedisTest {

    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    private final StringRedisTemplate stringRedisTemplate;

    /**
     * 【文章 27-16】构造器注入字符串模板：@Autowired 必须显式标注
     * （Spring 测试构造器默认不自动装配，漏标报 No ParameterResolver）。
     * 脚本操作的是纯字符串值（UUID/token），StringRedisTemplate 最合适。
     */
    @Autowired
    RedisScriptsTest(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 27-16】分支一：值匹配 → 1 且键消失。
     * 业务场景：M2 锁释放——加锁 value=持有者 UUID，解锁传同一 UUID，
     * 比较通过才删。语法点：execute 返回 Long，hasKey 验证键已不存在。
     */
    @Test
    void matchingValueDeletesKey() {
        String key = CLEANUP.keyPrefix() + "lock:lot:1";
        String owner = UUID.randomUUID().toString();
        stringRedisTemplate.opsForValue().set(key, owner);

        Long result = stringRedisTemplate.execute(
                RedisScripts.COMPARE_AND_DEL_SCRIPT, List.of(key), owner);

        assertThat(result).isEqualTo(1L);
        assertThat(stringRedisTemplate.hasKey(key)).isFalse();
    }

    /**
     * 【文章 27-16】分支二：值不匹配 → 0 且键值原样保留。
     * 业务场景：锁已过期被他人抢走（value 换成新持有者 UUID），
     * 旧持有者来解锁——必须拒绝，否则删掉别人的锁互斥失效。
     * 语法点：拒绝后 GET 读回仍是原值，证明脚本没有副作用。
     */
    @Test
    void mismatchedValueKeepsKey() {
        String key = CLEANUP.keyPrefix() + "lock:lot:2";
        stringRedisTemplate.opsForValue().set(key, "owner-A");

        Long result = stringRedisTemplate.execute(
                RedisScripts.COMPARE_AND_DEL_SCRIPT, List.of(key), "owner-B");

        assertThat(result).isZero();
        assertThat(stringRedisTemplate.opsForValue().get(key)).isEqualTo("owner-A");
    }

    /**
     * 【文章 27-16】分支三：键不存在 → 0。
     * 业务场景：锁 TTL 到期自动消失后持有者才来解锁；或令牌已被消费。
     * Lua 语义：GET 不存在返回 false，false == 字符串恒假走 else——
     * "键没了"与"值不对"同样拒绝，无需特判。
     */
    @Test
    void missingKeyReturnsZero() {
        String key = CLEANUP.keyPrefix() + "lock:expired";

        Long result = stringRedisTemplate.execute(
                RedisScripts.COMPARE_AND_DEL_SCRIPT, List.of(key), "any-owner");

        assertThat(result).isZero();
    }

    /**
     * 【文章 27-16】令牌消费复用同脚本：校验即消费，重放被拒。
     * 业务场景：M4 下单防重——第一次提交令牌匹配返回 1（同时键已删），
     * 同一令牌第二次提交返回 0 被拒。若脚本"只校验不删"，TTL 窗口内
     * 可重放任意多次，防重形同虚设；本断言把"消费"语义钉死。
     */
    @Test
    void tokenConsumedOnceAndReplayRejected() {
        String key = CLEANUP.keyPrefix() + "order:token:1";
        String token = UUID.randomUUID().toString();
        stringRedisTemplate.opsForValue().set(key, token);

        Long first = stringRedisTemplate.execute(
                RedisScripts.COMPARE_AND_DEL_SCRIPT, List.of(key), token);
        Long second = stringRedisTemplate.execute(
                RedisScripts.COMPARE_AND_DEL_SCRIPT, List.of(key), token);

        assertThat(first).isEqualTo(1L);
        assertThat(second).isZero();
        assertThat(stringRedisTemplate.hasKey(key)).isFalse();
    }

    /** 【文章 27-16】类级清场：只删本类 runId 前缀键，共享内嵌实例零污染 */
    @AfterAll
    static void cleanupKeys() {
        CLEANUP.cleanup();
    }
}