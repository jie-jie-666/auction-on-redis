package com.example.gavel.demo.structure;

import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.RequiresRedisVersion;
import com.example.gavel.support.RedisCoordinates;
import com.example.gavel.support.RespClient;
import com.example.gavel.support.TestKeyCleanup;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Autowired;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【文章 27-9】【复杂】RMapCacheDemo 镜像测试：带过期 Map/Set 三路线对照实证。
 *
 * <p>验证什么：
 * <ol>
 *   <li>基线（5.0 可跑）：RMapCache 客户端字段 TTL——put 回旧值
 *       （Map.put 语义）、remainTimeToLive 三态（正数剩余毫秒 /
 *       -1 存在但无 TTL / -2 不存在）；</li>
 *   <li>基线过期语义：短 TTL 字段到点后读路径惰性判过期（-2）；
 *       RSetCache 重复 add 返回 false（Set 去重语义）但刷新 TTL，
 *       到期成员 contains 惰性过滤 false——客户端驱逐是周期性的，
 *       size() 可能短暂计入已到期成员（精度差异注释留痕）；</li>
 *   <li>≥7.4 守卫：RMapCacheNative 服务端字段 TTL——put/剩余查询/
 *       clearExpire（HPERSIST）撤销转永久且值保留，再撤销 false。</li>
 * </ol>
 *
 * <p>业务对照：拍品详情缓存各字段新鲜度不同（字段级 TTL），
 * 临时黑名单成员各自解禁（RSetCache）；7.4+ 优先 Native 路线
 * （过期由服务端保证，客户端全下线也不滞留——RMapCache 固有边界）。
 *
 * <p>★清场特殊性：RMapCache/RSetCache 的辅助 ZSet 键名是
 * redisson__timeout__set:{名} / redisson__idle__set:{名}——
 * 前缀是 Redisson 自己的，不以测试前缀开头，标准 SCAN 扫不到！
 * 但键名内嵌本类 runId，故补一轮 SCAN MATCH *runId* 定向兜底
 * （照 RedissonDelayQueueServiceTest 同款纪律，仍只删自己的键，
 * 严禁 FLUSHDB/KEYS）。守卫标方法级；每测试独立子前缀键。
 *
 * <p>【复杂】复杂点：①清场特殊性——RMapCache/RSetCache 的辅助
 * ZSet 键名 redisson__timeout__set:{名}/redisson__idle__set:{名}
 * 前缀是 Redisson 自己的，不以测试前缀开头，标准 SCAN 扫不到；
 * 但键名内嵌本类 runId，故补一轮 SCAN MATCH *runId* 定向兜底
 * （RespClient 原生通道，仍只删自己的键）；②跨版本三路线对照——
 * 客户端字段 TTL（5.0 基线）vs 服务端 Native（≥7.4 守卫），
 * 过期保证方不同（客户端驱逐任务 vs 服务端惰性+周期删除）；
 * ③客户端驱逐精度差异——size() 可能短暂计入已到期成员
 * （SCARD 读本体，驱逐任务周期性），不拿到期后的 size() 做
 * 断言，用 contains 惰性过滤才是正确断言点；④TTL 三态语义
 * （正数剩余/-1 永久/-2 不存在）与原生 TTL 命令约定对齐。
 * 读者需注意：7.4+ 优先 Native 路线——过期由服务端保证，
 * 客户端全下线也不滞留（RMapCache 固有边界）；精度差异是
 * 客户端路线的固有语义非 bug，注释留痕不掩盖。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：带过期 Map/Set 三路线对照，对应字段级
 *       新鲜度缓存与临时黑名单：客户端 TTL put 回旧值/剩余三态；
 *       短 TTL 惰性判过期 + RSetCache 去重刷 TTL；≥7.4 Native
 *       HSETEX/HTTL/HPERSIST 全生命周期（撤销转永久且值保留）。</li>
 *   <li><b>②怎么测</b>：真实 Redis + Redisson 客户端；put 回旧值/
 *       remainTimeToLive ∈(0,100000] 与 -1/-2 精确断言；短 TTL
 *       sleep 700ms 后惰性 -2/contains 过滤；Native 方法级守卫
 *       ≥7.4（内嵌 5.0.14 自动 skip，云 8.2.13 真跑）；标准前缀
 *       SCAN + *runId* 兜底两轮清场；超时预算基类继承。</li>
 *   <li><b>③为什么可以这样测</b>：客户端驱逐周期性 + 读路径惰性
 *       兜底是 RMapCache 路线的固有边界，contains 惰性过滤是
 *       确定性语义可精确断言，size() 短暂计入到期成员是精度
 *       差异非缺陷（不拿它做断言是诚实口径）；Native 过期由
 *       服务端保证不依赖客户端——版本门槛的意义；辅助键逃逸
 *       清场只删自己 runId，严禁 KEYS/FLUSHDB 是共享实例纪律。</li>
 * </ul>
 */
class RMapCacheDemoTest extends AbstractEmbeddedRedisTest {

    /** 本类专属清场器 */
    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    /** 被测演示：手动实例化（纯 POJO，键由调用方给定） */
    private final RMapCacheDemo demo;

    /** Redisson 客户端：永久字段对照与终态直读用 */
    private final RedissonClient redisson;

    /** 【文章 27-9】构造器注入（测试构造器必须显式 @Autowired） */
    @Autowired
    RMapCacheDemoTest(RedissonClient redisson) {
        this.redisson = redisson;
        this.demo = new RMapCacheDemo(redisson);
    }

    /**
     * 【文章 27-9】路线一基线：put 回旧值 + 剩余 TTL 三态语义。
     * 业务：缓存字段刷新（put 新值）同时拿到旧值做审计/对比。
     * 语法点：put(field, value, ttl, unit) 背后 Lua 原子完成
     * HSET + timeout ZSet 登记（score=now+ttl）；首次 put 旧值
     * null，再 put 回旧值。remainTimeToLive：正数=剩余毫秒
     * （∈(0,100000]）；永久字段（不带 TTL 的 put）=-1；
     * 不存在字段=-2——三态与原生 TTL 命令的 -1/-2 约定对齐。
     */
    @Test
    void clientTtlPutReturnsOldValueAndRemainingHasThreeStates() {
        String key = CLEANUP.keyPrefix() + "mapcache:client";
        // 首次 put：旧值 null；再 put：回旧值（Map.put 语义）
        assertThat(demo.putClientTtl(key, "f1", "v1", Duration.ofSeconds(100))).isNull();
        assertThat(demo.putClientTtl(key, "f1", "v2", Duration.ofSeconds(100))).isEqualTo("v1");
        assertThat(demo.clientTtlRemaining(key, "f1")).isBetween(1L, 100_000L);

        // 永久字段对照：不带 TTL 的 put（原生 Map 语义）→ -1
        redisson.getMapCache(key).put("perm", "permanent");
        assertThat(demo.clientTtlRemaining(key, "perm")).isEqualTo(-1L);

        // 不存在字段：-2（正常分支不报错）
        assertThat(demo.clientTtlRemaining(key, "ghost")).isEqualTo(-2L);
    }

    /**
     * 【文章 27-9】基线过期语义：惰性判过期 + RSetCache 去重刷 TTL。
     * 业务：临时标记 300ms 后失效（读路径先删再回 null）；
     * 限时标签重复打标不产生新成员但续命（Set 语义 + TTL 刷新）。
     * 语法点：①RMapCache 短 TTL 字段 sleep 到点后 remainTimeToLive
     * 回 -2——读路径惰性判断（驱逐任务周期性，读时兜底）；
     * ②RSetCache.add 重复成员 false（SADD 语义）但刷新 timeout 登记；
     * ③到期成员 contains 惰性过滤 false。★不拿到期后的 size()
     * 做断言：SCARD 读本体，已到期未被驱逐任务清理的成员可能
     * 短暂计入——客户端路线与服务端原生过期的精度差异（注释留痕）。
     */
    @Test
    void clientTtlExpiresLazilyAndSetCacheDeduplicatesWithTtlRefresh() throws InterruptedException {
        String mapKey = CLEANUP.keyPrefix() + "mapcache:expire";
        demo.putClientTtl(mapKey, "temp", "v", Duration.ofMillis(300));
        assertThat(demo.clientTtlRemaining(mapKey, "temp")).isPositive();
        Thread.sleep(700);
        // 到点后读路径惰性判过期：-2（字段视同不存在）
        assertThat(demo.clientTtlRemaining(mapKey, "temp")).isEqualTo(-2L);

        String setKey = CLEANUP.keyPrefix() + "setcache:tags";
        assertThat(demo.setCacheAdd(setKey, "tag-a", Duration.ofSeconds(100))).isTrue();
        // 重复 add：false（去重）但刷新 TTL——限时标签续命语义
        assertThat(demo.setCacheAdd(setKey, "tag-a", Duration.ofSeconds(100))).isFalse();
        assertThat(demo.setCacheAdd(setKey, "tag-b", Duration.ofSeconds(100))).isTrue();
        assertThat(demo.setCacheSize(setKey)).isEqualTo(2);

        // 短 TTL 成员到点：contains 惰性过滤 false（读路径兜底驱逐）
        assertThat(demo.setCacheAdd(setKey, "flash", Duration.ofMillis(300))).isTrue();
        Thread.sleep(700);
        assertThat(redisson.getSetCache(setKey).contains("flash")).isFalse();
        assertThat(redisson.getSetCache(setKey).contains("tag-a")).isTrue();
    }

    /**
     * 【文章 27-9】路线二（≥7.4 守卫）：服务端字段 TTL 全生命周期。
     * 业务：7.4+ 环境字段过期由服务端惰性+周期删除保证，
     * 客户端全下线也不滞留（对照路线一的固有边界）。
     * 语法点：putNativeTtl 底层 HSETEX（写值+设 TTL 一条命令）；
     * nativeTtlRemaining 底层 HTTL（毫秒级）；nativeClearExpire
     * 底层 HPERSIST——撤销成功 true、剩余转 -1、★值保留；
     * 本无 TTL 再撤销 false（正常分支）；不存在字段 -2。
     * 内嵌 5.0.14 自动 skip，T3 云端 8.2.13 补测。
     */
    @Test
    @RequiresRedisVersion("7.4")
    void nativeTtlLifecyclePutQueryAndClearExpire() {
        String key = CLEANUP.keyPrefix() + "mapcache:native";
        assertThat(demo.putNativeTtl(key, "f1", "v1", Duration.ofSeconds(100))).isNull();
        assertThat(demo.nativeTtlRemaining(key, "f1")).isBetween(1L, 100_000L);

        // 撤销 TTL：true → 剩余 -1（永久）→ 值保留
        assertThat(demo.nativeClearExpire(key, "f1")).isTrue();
        assertThat(demo.nativeTtlRemaining(key, "f1")).isEqualTo(-1L);
        assertThat(redisson.<String, String>getMapCacheNative(key).get("f1")).isEqualTo("v1");
        // 本无 TTL 再撤销：false（正常分支）
        assertThat(demo.nativeClearExpire(key, "f1")).isFalse();

        // 不存在字段：-2
        assertThat(demo.nativeTtlRemaining(key, "ghost")).isEqualTo(-2L);
    }

    /**
     * 【文章 27-16】类级清场：标准前缀 SCAN + Redisson 辅助键兜底。
     * 辅助 ZSet redisson__timeout__set:{名}/redisson__idle__set:{名}
     * 不以测试前缀开头，但内嵌本类 runId——SCAN MATCH *runId*
     * 定向扫出后 UNLINK。两轮都是渐进 SCAN（COUNT 500），绝不 KEYS/FLUSH。
     */
    @AfterAll
    static void cleanupKeys() {
        CLEANUP.cleanup();
        // 坐标经 RedisCoordinates 解析：默认内嵌，external 自动跟随云密码 + db15
        try (RespClient client = new RespClient(RedisCoordinates.host(), RedisCoordinates.port(),
                RedisCoordinates.password(), RedisCoordinates.database())) {
            String cursor = "0";
            do {
                List<?> reply = (List<?>) client.command("SCAN", cursor,
                        "MATCH", "*" + CLEANUP.getRunId() + "*", "COUNT", "500");
                cursor = (String) reply.get(0);
                List<?> keys = (List<?>) reply.get(1);
                if (!keys.isEmpty()) {
                    List<String> args = new ArrayList<>();
                    args.add("UNLINK");
                    for (Object key : keys) {
                        args.add((String) key);
                    }
                    client.command(args.toArray(new String[0]));
                }
            } while (!"0".equals(cursor));
        } catch (IOException e) {
            throw new UncheckedIOException("Redisson 辅助键清理失败", e);
        }
    }
}