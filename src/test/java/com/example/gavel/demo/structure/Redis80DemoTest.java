package com.example.gavel.demo.structure;

import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.RequiresRedisVersion;
import com.example.gavel.support.TestKeyCleanup;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【文章 27-9】Redis80Demo 镜像测试：HSETEX/HGETEX/HGETDEL 守卫实证。
 *
 * <p>验证什么（全部 ≥8.0 守卫，内嵌 5.0.14 自动 skip）：
 * <ol>
 *   <li>HSETEX 一条命令原子完成"写值+设字段 TTL"——对照 7.4 的
 *       HSET+HEXPIRE 两步路线（中间有"值已写 TTL 未设"的崩溃窗口）；</li>
 *   <li>HGETEX EX 读值同时滑动续期（热点字段常驻）、PERSIST 读值
 *       同时转永久（临时缓存就地转正免二次写）；</li>
 *   <li>HGETDEL 原子读走即删——一次性字段消费（临时凭证/闪购资格），
 *       并发第二个请求必拿 null（GETDEL 的 Hash 字段版）。</li>
 * </ol>
 *
 * <p>业务价值：关注列表临时标记、出价会话凭证等"字段级寿命"场景，
 * 8.0 融合命令把值与 TTL 的读写管理收敛为单命令零中间态。
 *
 * <p>守卫标方法级；每测试独立子前缀键；@AfterAll SCAN+UNLINK。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：8.0 融合命令的确定性语义（字段级寿命
 *       管理收敛为单命令零中间态）：HSETEX 写值+设字段 TTL
 *       单命令原子（对照 7.4 HSET+HEXPIRE 两步的崩溃窗口）；
 *       HGETEX EX 滑动续期 / PERSIST 就地转正；HGETDEL 原子
 *       读走即删（一次性字段消费，GETDEL 的 Hash 字段版）。</li>
 *   <li><b>②怎么测</b>：真实 Redis + 容器 demo；方法级守卫 ≥8.0
 *       （内嵌 5.0.14 自动 skip，云 8.2.13 真跑）；确定性精确
 *       断言（写入回 1/更新仍回 1/HTTL ∈(0,100]/续期抬升到
 *       (100,200]/PERSIST 后 -1 值保留/二读 null/-2 契约）；
 *       每测试独立子前缀键，@AfterAll SCAN+UNLINK；超时预算
 *       基类继承。</li>
 *   <li><b>③为什么可以这样测</b>：融合命令的原子性是 8.0 官方
 *       语义（单线程命令执行保证零中间态），顺序断言即可
 *       完整实证——"并发第二个请求必拿 null"由命令原子性
 *       保证，无需并发模拟；版本门槛的意义：7.4 两步路线有
 *       "值已写 TTL 未设"的崩溃窗口（永久脏字段），8.0 单命令
 *       消除窗口——守卫 skip 是版本事实非缺陷。</li>
 * </ul>
 */
class Redis80DemoTest extends AbstractEmbeddedRedisTest {

    /** 本类专属清场器 */
    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    /** 被测演示：手动实例化（纯 POJO，键由调用方给定） */
    private final Redis80Demo demo;

    /** 【文章 27-9】构造器注入（测试构造器必须显式 @Autowired） */
    @Autowired
    Redis80DemoTest(StringRedisTemplate redis) {
        this.demo = new Redis80Demo(redis);
    }

    /**
     * 【文章 27-9】HSETEX：写值+设字段 TTL 单命令原子。
     * 业务：临时关注标记写入即带寿命，进程在任意时刻崩溃都不会
     * 留下"有值无 TTL"的永久脏字段（7.4 两步路线的窗口期事故）。
     * 语法点：HSETEX key EX seconds FIELDS numfields field value
     * → 整数 1=写入成功；同字段再写是更新（仍回 1）；
     * HTTL 查剩余秒 ∈(0,100]；不存在字段 HTTL=-2（正常分支）。
     */
    @Test
    @RequiresRedisVersion("8.0")
    void hsetexWritesValueAndFieldTtlInOneCommand() {
        String key = CLEANUP.keyPrefix() + "hsetex:watch";
        assertThat(demo.hsetex(key, "lot:1", "watched", 100)).isEqualTo(1L);
        assertThat(demo.hget(key, "lot:1")).isEqualTo("watched");
        assertThat(demo.httl(key, "lot:1")).isBetween(1L, 100L);

        // 同字段更新：值替换、TTL 重设，仍回 1（非 FNX 条件写）
        assertThat(demo.hsetex(key, "lot:1", "updated", 100)).isEqualTo(1L);
        assertThat(demo.hget(key, "lot:1")).isEqualTo("updated");
        // 不存在字段：HTTL=-2
        assertThat(demo.httl(key, "ghost")).isEqualTo(-2L);
    }

    /**
     * 【文章 27-9】HGETEX：读值同时管理 TTL（EX 续期 / PERSIST 转正）。
     * 业务：热点拍品详情字段每被读一次就续命（冷字段自然过期淘汰）；
     * 被确认长期需要的临时缓存就地转永久，免"读出来再写回去"二次写。
     * 语法点：HGETEX key EX seconds FIELDS numfields field... →
     * 逐字段值数组（单字段取首元素）；EX 200 把剩余寿命从 ≤100
     * 抬到 >100（滑动续期实证）；PERSIST 后 HTTL=-1 且值保留；
     * 不存在字段回 null（nil 是正常分支不抛异常）。
     */
    @Test
    @RequiresRedisVersion("8.0")
    void hgetexRenewSlidesTtlAndPersistTurnsPermanent() {
        String key = CLEANUP.keyPrefix() + "hgetex:detail";
        demo.hsetex(key, "f", "v", 100);

        // EX 200 滑动续期：读到值，剩余寿命抬升越过原 100 上限
        assertThat(demo.hgetexRenew(key, "f", 200)).isEqualTo("v");
        assertThat(demo.httl(key, "f")).isBetween(101L, 200L);

        // PERSIST 转正：值保留，TTL 撤销（-1=存在但永久）
        assertThat(demo.hgetexPersist(key, "f")).isEqualTo("v");
        assertThat(demo.httl(key, "f")).isEqualTo(-1L);
        assertThat(demo.hget(key, "f")).isEqualTo("v");

        // 不存在字段：nil → null 正常分支
        assertThat(demo.hgetexRenew(key, "ghost", 200)).isNull();
        assertThat(demo.hgetexPersist(key, "ghost")).isNull();
    }

    /**
     * 【文章 27-9】HGETDEL：原子读走即删（一次性字段消费）。
     * 业务：闪购资格/临时凭证放 Hash 字段——领取即消费，
     * 并发第二个请求必拿 null，单线程命令原子保证不超发。
     * 语法点：HGETDEL key FIELDS numfields field... → 逐字段值数组，
     * 读到的同时字段已删；二读 null；HTTL=-2（字段已不存在）；
     * 对照 GETDEL（6.2 String 版）同一设计语言的字段级形态。
     */
    @Test
    @RequiresRedisVersion("8.0")
    void hgetdelReadsOnceAndDeletesFieldAtomically() {
        String key = CLEANUP.keyPrefix() + "hgetdel:voucher";
        demo.hsetex(key, "voucher", "code-123", 100);

        assertThat(demo.hgetdel(key, "voucher")).isEqualTo("code-123");
        // 读走即删：HGET 与二次 HGETDEL 都拿不到
        assertThat(demo.hget(key, "voucher")).isNull();
        assertThat(demo.hgetdel(key, "voucher")).isNull();
        assertThat(demo.httl(key, "voucher")).isEqualTo(-2L);
    }

    /** 【文章 27-16】类级清场：SCAN MATCH 本类 runId 前缀 → UNLINK，只删自己 */
    @AfterAll
    static void cleanupKeys() {
        CLEANUP.cleanup();
    }
}