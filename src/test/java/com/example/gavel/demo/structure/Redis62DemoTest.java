package com.example.gavel.demo.structure;

import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.RequiresRedisVersion;
import com.example.gavel.support.TestKeyCleanup;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【文章 27-9】Redis62Demo 镜像测试：6.2 新命令族守卫实证。
 *
 * <p>验证什么（每命令一个测试，全部 ≥6.2 守卫）：
 * <ol>
 *   <li>GETDEL 原子读走即删：第二次必 nil（一次性令牌消费）；</li>
 *   <li>GETEX PERSIST 读值转永久：值不变、TTL 清除；</li>
 *   <li>COPY 服务端复制：目标已存在不带 REPLACE 回 0 不覆盖，
 *       带 REPLACE 回 1 覆盖，TTL 随值带走；</li>
 *   <li>SMISMEMBER 批量判定：逐成员 1/0 数组与入参等长；</li>
 *   <li>ZADD GT/LT 条件更新：GT 只涨不跌、LT 只跌不涨，
 *       新成员总是加入（出价排行榜防旧价回放的原生护栏）；</li>
 *   <li>ZDIFF/ZUNION 服务端集合代数：差集/并集成员正确。</li>
 * </ol>
 *
 * <p>★守卫纪律：全部命令 6.2+，内嵌 5.0.14 自动 skip，云端真跑。
 * 守卫标方法级（ExecutionCondition 求值早于容器 refresh）。
 * 每测试独立子前缀键，方法顺序无关；@AfterAll SCAN+UNLINK 清场。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：6.2 新命令族的确定性语义（每命令一个
 *       测试），对应生产诉求：GETDEL 原子读走即删（一次性令牌
 *       消费，对照 GET+DEL 两步竞态）；GETEX PERSIST 读值转永久；
 *       COPY 服务端复制 + REPLACE 覆盖语义 + TTL 随值带走；
 *       SMISMEMBER 批量判定一次 RTT；ZADD GT/LT 条件更新（出价
 *       排行榜防旧价回放的原生护栏）；ZDIFF/ZUNION 服务端集合代数。</li>
 *   <li><b>②怎么测</b>：真实 Redis + 容器 demo + 字符串模板播种/
 *       终态直读；全部方法级守卫 ≥6.2（内嵌 5.0.14 自动 skip，
 *       云 8.2.13 真跑）；确定性精确断言（第二次 GETDEL 必 nil/
 *       TTL=-1/COPY 0与1/containsExactly 保序/GT 只涨不跌 LT 只跌
 *       不涨/新成员总是加入/差集并集成员与排序）；每测试独立
 *       子前缀键方法顺序无关，@AfterAll SCAN+UNLINK；超时预算
 *       基类继承。</li>
 *   <li><b>③为什么可以这样测</b>：这些命令的语义是确定性契约
 *       （原子性/条件更新/集合代数都是服务端单命令保证），
 *       顺序断言即可完整实证无需并发模拟；版本门槛的意义：
 *       6.2 前这些诉求要客户端多步模拟（有竞态），原生单命令
 *       原子完成——守卫 skip 不是缺陷是版本事实；方法级守卫
 *       避免类级求值早于容器 refresh 误探坐标整类误 skip。</li>
 * </ul>
 */
class Redis62DemoTest extends AbstractEmbeddedRedisTest {

    /** 本类专属清场器 */
    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    /** 被测演示：手动实例化（纯 POJO，键由调用方给定） */
    private final Redis62Demo demo;

    /** 字符串模板：播种/终态直读 */
    private final StringRedisTemplate redis;

    /** 【文章 27-9】构造器注入（测试构造器必须显式 @Autowired） */
    @Autowired
    Redis62DemoTest(StringRedisTemplate redis) {
        this.redis = redis;
        this.demo = new Redis62Demo(redis);
    }

    /**
     * 【文章 27-9】GETDEL：原子读走即删，第二次必 nil。
     * 业务：一次性令牌/验证码消费——6.2 前 GET+DEL 两步有竞态
     * （两个请求都 GET 到同一令牌），GETDEL 单命令原子保证独占。
     * 语法点：GETDEL key → 旧值 bulk；键已删，再调回 null（nil）。
     */
    @Test
    @RequiresRedisVersion("6.2")
    void getDelReadsAndDeletesAtomically() {
        String key = CLEANUP.keyPrefix() + "getdel:token";
        redis.opsForValue().set(key, "token-abc");

        assertThat(demo.getDel(key)).isEqualTo("token-abc");
        assertThat(demo.getDel(key)).isNull();
        assertThat(redis.hasKey(key)).isFalse();
    }

    /**
     * 【文章 27-9】GETEX PERSIST：读值并撤销 TTL 转永久。
     * 业务：临时缓存被确认长期有效后"读一次转永久"，
     * 对照 GET+PERSIST 两步竞态，一条命令原子完成。
     * 语法点：GETEX key PERSIST → 值不变、TTL=-1（永久）。
     */
    @Test
    @RequiresRedisVersion("6.2")
    void getExPersistReadsValueAndRemovesTtl() {
        String key = CLEANUP.keyPrefix() + "getex:cache";
        redis.opsForValue().set(key, "v1", Duration.ofSeconds(100));

        assertThat(demo.getExPersist(key)).isEqualTo("v1");
        assertThat(redis.getExpire(key)).isEqualTo(-1L);
        assertThat(redis.opsForValue().get(key)).isEqualTo("v1");
    }

    /**
     * 【文章 27-9】COPY：服务端键复制 + REPLACE 覆盖语义。
     * 业务：缓存快照/灰度键克隆，数据不出服务端。
     * 语法点：COPY src dst → 1 成功 / 0 目标已存在不覆盖；
     * 加 REPLACE 强制覆盖回 1；TTL 随值一起复制。
     */
    @Test
    @RequiresRedisVersion("6.2")
    void copyRespectsReplaceFlagAndCarriesTtl() {
        String src = CLEANUP.keyPrefix() + "copy:src";
        String dst = CLEANUP.keyPrefix() + "copy:dst";
        redis.opsForValue().set(src, "snapshot", Duration.ofSeconds(100));

        // 目标不存在：复制成功，值与 TTL 一起带走
        assertThat(demo.copy(src, dst, false)).isTrue();
        assertThat(redis.opsForValue().get(dst)).isEqualTo("snapshot");
        assertThat(redis.getExpire(dst)).isBetween(1L, 100L);

        // 目标已存在：不带 REPLACE 回 0 不覆盖（源值改了也不动目标）
        redis.opsForValue().set(src, "changed");
        assertThat(demo.copy(src, dst, false)).isFalse();
        assertThat(redis.opsForValue().get(dst)).isEqualTo("snapshot");

        // 带 REPLACE：覆盖成功
        assertThat(demo.copy(src, dst, true)).isTrue();
        assertThat(redis.opsForValue().get(dst)).isEqualTo("changed");
    }

    /**
     * 【文章 27-9】SMISMEMBER：批量成员判定一次 RTT。
     * 业务：标签批量存在性检查（对照 N 次 SISMEMBER）。
     * 语法点：SMISMEMBER key member... → 与入参等长的 1/0 数组，
     * 顺序与入参严格对应（存在 true / 不存在 false）。
     */
    @Test
    @RequiresRedisVersion("6.2")
    void smismemberReturnsPerMemberFlagsInOrder() {
        String key = CLEANUP.keyPrefix() + "smis:tags";
        redis.opsForSet().add(key, "瓷器", "书画");

        assertThat(demo.smismember(key, "瓷器", "玉器", "书画", "杂项"))
                .containsExactly(true, false, true, false);
    }

    /**
     * 【文章 27-9】ZADD GT/LT：条件更新分数（只涨不跌 / 只跌不涨）。
     * 业务：出价排行榜防旧价回放——GT 下旧分数（更低）不覆盖新高，
     * 这正是 M2 出价推进的原生等价护栏（无需客户端读-比-写）。
     * 语法点：GT 已存在成员仅新分更大才更新；LT 对称仅更小才更新；
     * 新成员无论 GT/LT 总是加入（回复新增数 1）；仅更新不新增回 0。
     */
    @Test
    @RequiresRedisVersion("6.2")
    void zaddGtOnlyRaisesAndLtOnlyLowers() {
        String key = CLEANUP.keyPrefix() + "gtlt:rank";
        demo.seedZset(key, "bidder", 100.0);

        // GT：更低分不覆盖（旧价回放被拦），更高分才更新
        assertThat(demo.zaddGt(key, "bidder", 50.0)).isZero();
        assertThat(demo.scoreOf(key, "bidder")).isEqualTo(100.0);
        assertThat(demo.zaddGt(key, "bidder", 150.0)).isZero(); // 仅更新不新增
        assertThat(demo.scoreOf(key, "bidder")).isEqualTo(150.0);

        // LT：更高分不覆盖，更低分才更新
        assertThat(demo.zaddLt(key, "bidder", 200.0)).isZero();
        assertThat(demo.scoreOf(key, "bidder")).isEqualTo(150.0);
        assertThat(demo.zaddLt(key, "bidder", 80.0)).isZero();
        assertThat(demo.scoreOf(key, "bidder")).isEqualTo(80.0);

        // 新成员：GT/LT 都总是加入（回复新增数 1）
        assertThat(demo.zaddGt(key, "newcomer", 10.0)).isEqualTo(1L);
        assertThat(demo.zaddLt(key, "another", 20.0)).isEqualTo(1L);
    }

    /**
     * 【文章 27-9】ZDIFF/ZUNION：服务端差集/并集。
     * 业务：共同关注差集（我关注的减去他关注的）、多榜合并总榜。
     * 语法点：ZDIFF/ZUNION numkeys key1 key2...（numkeys 显式声明
     * 键个数）；默认不带分数返回成员数组，按分数升序。
     */
    @Test
    @RequiresRedisVersion("6.2")
    void zdiffAndZunionComputeServerSide() {
        String a = CLEANUP.keyPrefix() + "set:a";
        String b = CLEANUP.keyPrefix() + "set:b";
        demo.seedZset(a, "x", 1.0);
        demo.seedZset(a, "y", 2.0);
        demo.seedZset(b, "y", 10.0);
        demo.seedZset(b, "z", 3.0);

        // 差集：在 a 不在 b → 只剩 x
        assertThat(demo.zdiff(a, b)).containsExactly("x");
        // 并集：全部成员（y 分数默认 SUM=12，排序 x(1) z(3) y(12)）
        assertThat(demo.zunion(a, b)).containsExactly("x", "z", "y");
    }

    /** 【文章 27-16】类级清场：SCAN MATCH 本类 runId 前缀 → UNLINK，只删自己 */
    @AfterAll
    static void cleanupKeys() {
        CLEANUP.cleanup();
    }
}