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
 * 【文章 27-9】Redis74Demo 镜像测试：Hash 字段级 TTL 守卫实证。
 *
 * <p>验证什么（全部 ≥7.4 守卫，内嵌 5.0.14 自动 skip）：
 * <ol>
 *   <li>HEXPIRE 设字段 TTL → HTTL 查剩余秒 → HPERSIST 撤销转永久
 *       全生命周期；逐字段状态码语义（1 成功 / -1 无 TTL / -2 不存在）；</li>
 *   <li>★listpackex 编码实证：小 Hash 无字段 TTL 时 listpack，
 *       HEXPIRE 后变 listpackex（云侧 8.2.13 实测事实）——
 *       listpack 条目尾部追加过期时间戳，仍是连续紧凑内存，
 *       对照"每字段一个键"的松散形态内存优势保留。</li>
 * </ol>
 *
 * <p>业务价值：7.4 之前字段级过期要拆 N 个 String 键（键数爆炸）
 * 或客户端模拟（RMapCache 辅助 ZSet+驱逐任务，客户端全下线时
 * 过期字段滞留）；HEXPIRE 让服务端原生管理每字段寿命，
 * 惰性+周期主动过期不依赖任何客户端。
 *
 * <p>守卫标方法级；每测试独立子前缀键；@AfterAll SCAN+UNLINK。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：Hash 字段级 TTL 全生命周期（HEXPIRE 设/
 *       HTTL 查/HPERSIST 撤销，逐字段状态码 1/-1/-2）+ listpackex
 *       编码切换实证，对应关注列表单个拍品临时标记（整键不
 *       过期、其他字段不受影响）与紧凑内存兼得字段寿命。</li>
 *   <li><b>②怎么测</b>：真实 Redis + 容器 demo；方法级守卫 ≥7.4
 *       （内嵌 5.0.14 自动 skip，云 8.2.13 真跑）；确定性精确
 *       断言（状态码 1/-1/-2、剩余秒 ∈(0,100]、撤销后值保留、
 *       编码 listpack→listpackex）；每测试独立子前缀键，
 *       @AfterAll SCAN+UNLINK；超时预算基类继承。</li>
 *   <li><b>③为什么可以这样测</b>：7.4 之前字段级过期要拆 N 个
 *       String 键（键数爆炸）或客户端模拟（RMapCache 辅助
 *       ZSet+驱逐任务，客户端全下线时过期字段滞留），HEXPIRE
 *       让服务端原生管理每字段寿命不依赖任何客户端——版本
 *       门槛的意义；listpackex 是云侧 8.2.13 实测事实（条目尾部
 *       追加过期时间戳仍是连续紧凑内存），编码断言钉的是
 *       实测事实非推测；状态码与撤销语义是确定性契约。</li>
 * </ul>
 */
class Redis74DemoTest extends AbstractEmbeddedRedisTest {

    /** 本类专属清场器 */
    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    /** 被测演示：手动实例化（纯 POJO，键由调用方给定） */
    private final Redis74Demo demo;

    /** 字符串模板：终态直读 */
    private final StringRedisTemplate redis;

    /** 【文章 27-9】构造器注入（测试构造器必须显式 @Autowired） */
    @Autowired
    Redis74DemoTest(StringRedisTemplate redis) {
        this.redis = redis;
        this.demo = new Redis74Demo(redis);
    }

    /**
     * 【文章 27-9】字段 TTL 全生命周期：HEXPIRE → HTTL → HPERSIST。
     * 业务：关注列表里单个拍品的临时标记（字段级寿命），
     * 整键不过期、其他字段不受影响。
     * 语法点：HEXPIRE key seconds FIELDS numfields field...
     * → 逐字段状态码数组（1=设置成功）；HTTL 同语法查剩余秒；
     * HPERSIST 撤销（1=成功，值保留）；撤销后 HTTL=-1（无 TTL）。
     * 不存在字段：三命令都回 -2（正常分支不报错）。
     */
    @Test
    @RequiresRedisVersion("7.4")
    void fieldTtlLifecycleSetQueryPersist() {
        String key = CLEANUP.keyPrefix() + "httl:watch";
        demo.hset(key, "lot:1", "watched");
        demo.hset(key, "lot:2", "permanent");

        // 设 TTL：逐字段码 1；剩余秒在 (0,100]
        assertThat(demo.hexpire(key, "lot:1", 100)).isEqualTo(1L);
        assertThat(demo.httl(key, "lot:1")).isBetween(1L, 100L);
        // 未设 TTL 的字段：HTTL=-1（存在但永久）
        assertThat(demo.httl(key, "lot:2")).isEqualTo(-1L);

        // 撤销：1=成功，值保留，HTTL 转 -1
        assertThat(demo.hpersist(key, "lot:1")).isEqualTo(1L);
        assertThat(demo.httl(key, "lot:1")).isEqualTo(-1L);
        assertThat(demo.hget(key, "lot:1")).isEqualTo("watched");
        // 本无 TTL 再撤销：-1（正常分支）
        assertThat(demo.hpersist(key, "lot:2")).isEqualTo(-1L);

        // 不存在字段：三命令都 -2
        assertThat(demo.hexpire(key, "ghost", 100)).isEqualTo(-2L);
        assertThat(demo.httl(key, "ghost")).isEqualTo(-2L);
        assertThat(demo.hpersist(key, "ghost")).isEqualTo(-2L);
    }

    /**
     * 【文章 27-9】★listpackex 编码实证（云侧 8.2.13 实测事实）。
     * 业务：字段级 TTL 不牺牲 Hash 紧凑内存——小 Hash 设字段 TTL
     * 后编码从 listpack 变 listpackex（条目尾部追加过期时间戳），
     * 仍是连续内存顺序扫描形态。
     * 语法点：OBJECT ENCODING key → 编码名 bulk；小 Hash 阈值内
     * （hash-max-listpack-entries/value）无 TTL 是 listpack。
     * 演示价值：编码决定内存形态与操作复杂度，Redis 按规模/特性
     * 自动切换——listpackex 是"紧凑内存 + 字段寿命"的兼得形态。
     */
    @Test
    @RequiresRedisVersion("7.4")
    void smallHashEncodingSwitchesToListpackexWithFieldTtl() {
        String key = CLEANUP.keyPrefix() + "encoding:small";
        demo.hset(key, "f1", "v1");
        demo.hset(key, "f2", "v2");

        // 无字段 TTL：小 Hash 是 listpack
        assertThat(demo.encodingOf(key)).isEqualTo("listpack");
        // 设字段 TTL 后：listpackex（7.4+ 实测）
        assertThat(demo.hexpire(key, "f1", 100)).isEqualTo(1L);
        assertThat(demo.encodingOf(key)).isEqualTo("listpackex");
    }

    /** 【文章 27-16】类级清场：SCAN MATCH 本类 runId 前缀 → UNLINK，只删自己 */
    @AfterAll
    static void cleanupKeys() {
        CLEANUP.cleanup();
    }
}