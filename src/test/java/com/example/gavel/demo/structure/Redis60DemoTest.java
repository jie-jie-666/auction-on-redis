package com.example.gavel.demo.structure;

import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.RequiresRedisVersion;
import com.example.gavel.support.TestKeyCleanup;
import io.lettuce.core.codec.ByteArrayCodec;
import io.lettuce.core.output.ArrayOutput;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.connection.DecoratedRedisConnection;
import org.springframework.data.redis.connection.lettuce.LettuceConnection;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【文章 27-9】【复杂】Redis60Demo 镜像测试：SET KEEPTTL / SCAN TYPE 守卫实证。
 *
 * <p>验证什么：
 * <ol>
 *   <li>SET KEEPTTL 更新值但保留剩余 TTL，对照普通 SET 清空 TTL
 *       ——"续值不续命"一条命令原子完成（6.0 前三步还有竞态）；</li>
 *   <li>SCAN TYPE 服务端按类型过滤：渐进扫完全部批次，
 *       结果只含目标类型键且覆盖本测试播种的键。</li>
 * </ol>
 *
 * <p>★守卫纪律：两命令都是 6.0+，内嵌 5.0.14 不认识 →
 * @RequiresRedisVersion("6.0") 方法级守卫自动 skip（ExecutionCondition
 * 求值早于容器 refresh，类级守卫会误探坐标整类误 skip）；
 * 云端 8.2 真跑断言。守卫必须标在每个测试方法上。
 *
 * <p>SCAN TYPE 断言口径：内嵌/云端键空间可能有其他测试遗留键，
 * 不断言"恰好等于播种集"，断言"结果全为目标类型 + 包含播种键"。
 * ★单游标自洽纪律（任务30，云复跑漏播种键的根因）：旧写法用
 * scanByType(带 TYPE) 取键 + nextCursor(不带 TYPE) 另起一次 SCAN 取游标，
 * 两条独立游标序列间隔≈2×RTT≈220ms——SCAN 的"全程存在的键至少
 * 返回一次"保证只在单一自洽游标序列续传下成立（游标是桶索引，
 * reverse binary iteration），两次独立 SCAN 之间共享键空间的 churn
 * （他测试键过期/latch 增删）会触发 rehash，桶序列前提被破坏→续传
 * 漂移漏桶，全程存在的播种键也可能漏扫。改为单次原生 SCAN with TYPE
 * 同一回复取 [新游标, 键数组] 自洽续传：hashA/hashB 全程存在（本测试
 * 播种、@AfterAll 才清），单游标保证必返回（rehash-safe）。
 * ★弱一致补充（云 8.2.13 首跑 hash→none 的根因）：SCAN 只保证
 * "全程存在的键必被返回"，迭代期间消失的键可能仍被返回——
 * 云 db15 共享键空间里他测试的 hash 键可能中途过期/被清，
 * 逐个 type 回查允许 "none"（键已消失），但绝不允许其他类型
 * （那才是 TYPE 过滤失效）。
 *
 * <p>【复杂】复杂点（既有★根因段保留，本段只做复杂度索引）：
 * ①单游标自洽纪律（任务30 修复类）——旧写法 scanByType 取键 +
 * nextCursor 另起 SCAN 取游标，两条独立游标序列间隔≈2×RTT，
 * 共享键空间 churn 触发 rehash 后续传漂移漏桶；改为单次原生
 * SCAN with TYPE 同一回复取 [新游标, 键数组] 自洽续传
 * （rehash-safe，全程存在的播种键必返回）；②弱一致补充——
 * 迭代期间消失的键可能仍被返回，type 回查允许 none（键已
 * 消失）但绝不允许其他类型（那才是过滤失效）；③TypeHints
 * 陷阱——三参 execute + 显式 ArrayOutput 绕过 TypeHints（两参
 * execute 落默认 ByteArrayOutput 会丢嵌套数组结构），
 * getDelegate 剥装饰器取原生 LettuceConnection；④方法级守卫
 * ≥6.0（类级守卫求值早于容器 refresh 会误探坐标整类误 skip）。
 * 读者需注意：修复是测试姿势修复非放宽断言——单游标下
 * "全程存在的键必返回"是 SCAN 的官方保证，断言反而更强；
 * none 是合法弱一致、其他类型是缺陷——断言边界区分环境事实
 * 与真实缺陷。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：SET KEEPTTL 续值不续命（对照普通 SET
 *       清空 TTL）+ SCAN TYPE 服务端类型过滤，对应缓存值刷新
 *       不延长寿命与按类型清理/审计的生产诉求。</li>
 *   <li><b>②怎么测</b>：真实 Redis + 原生 Lettuce 通道（三参
 *       execute + ArrayOutput）；KEEPTTL vs 普通 SET 并排对照
 *       （TTL ∈[1,100] vs -1）；播种 2 hash + 1 string，单游标
 *       全程遍历断言包含播种键/不含 string/type 回查 hash|none；
 *       方法级守卫 ≥6.0；标准 runId 清场；超时预算基类继承。</li>
 *   <li><b>③为什么可以这样测</b>：SCAN 的"全程存在的键至少返回
 *       一次"保证只在单一自洽游标序列续传下成立（游标是桶索引，
 *       reverse binary iteration）——单游标修复让断言回到官方
 *       保证的合法前提；弱一致允许 none 是如实反映语义非掩盖
 *       （其他类型绝不允许才是过滤正确性的不变量）；KEEPTTL
 *       原子性是 6.0 官方语义（前三步有竞态），并排对照钉死差异。</li>
 * </ul>
 */
class Redis60DemoTest extends AbstractEmbeddedRedisTest {

    /** 本类专属清场器 */
    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    /** 被测演示：手动实例化（纯 POJO 无 Spring 注解，键由调用方给定） */
    private final Redis60Demo demo;

    /** 字符串模板：播种/终态直读 */
    private final StringRedisTemplate redis;

    /** 【文章 27-9】构造器注入（测试构造器必须显式 @Autowired） */
    @Autowired
    Redis60DemoTest(StringRedisTemplate redis) {
        this.redis = redis;
        this.demo = new Redis60Demo(redis);
    }

    /**
     * 【文章 27-9】SET KEEPTTL 保留 TTL，对照普通 SET 清空 TTL。
     * 业务：缓存值刷新但过期节奏不变（拍品详情更新不延长缓存寿命）。
     * 语法点：SET key value KEEPTTL → +OK；键原有 TTL 原样保留；
     * 普通 SET 同键更新后 TTL=-1（永久）——两者并排即 6.0 语义实证。
     * 对照路线 plainSet 是任何版本基线，但同方法内一起守卫
     * （KEEPTTL 是主角，5.0 上整方法 skip 不产生半截断言）。
     */
    @Test
    @RequiresRedisVersion("6.0")
    void setKeepTtlPreservesRemainingTtlWhilePlainSetClearsIt() {
        String keepKey = CLEANUP.keyPrefix() + "keepttl:keep";
        String plainKey = CLEANUP.keyPrefix() + "keepttl:plain";
        redis.opsForValue().set(keepKey, "v1", Duration.ofSeconds(100));
        redis.opsForValue().set(plainKey, "v1", Duration.ofSeconds(100));

        assertThat(demo.setKeepTtl(keepKey, "v2")).isTrue();
        demo.plainSet(plainKey, "v2");

        // 值都更新了
        assertThat(redis.opsForValue().get(keepKey)).isEqualTo("v2");
        assertThat(redis.opsForValue().get(plainKey)).isEqualTo("v2");
        // KEEPTTL 保留剩余寿命（0<ttl≤100）；普通 SET 清成永久（-1）
        assertThat(demo.ttlSeconds(keepKey)).isBetween(1L, 100L);
        assertThat(demo.ttlSeconds(plainKey)).isEqualTo(-1L);
    }

    /**
     * 【文章 27-9】SCAN TYPE 服务端类型过滤 + 单游标自洽渐进遍历。
     * 业务：清理/审计只找某类键（全部 hash），不拉全量回客户端判别。
     * 语法点：SCAN cursor TYPE type COUNT n → [新游标, 键数组]；
     * 游标回 "0" 即扫完；COUNT 是每批工作量提示非精确条数。
     * 手法：播种 2 个 hash + 1 个 string，单次 SCAN with TYPE 同一回复
     * 取游标与键批自洽续传（双独立游标在 churn 下漂移漏桶的根因见类头），
     * 断言包含两个播种 hash、不含 string 键、逐个 type 回查只允许 hash/none。
     * 另对 demo.scanByType 单批做性质断言（返回键全 hash/none）——
     * 演示类单批口径的 TYPE 过滤正确性同样钉死。
     */
    @Test
    @RequiresRedisVersion("6.0")
    void scanByTypeFiltersServerSideAcrossFullCursorLoop() {
        String hashA = CLEANUP.keyPrefix() + "scan:hashA";
        String hashB = CLEANUP.keyPrefix() + "scan:hashB";
        String strKey = CLEANUP.keyPrefix() + "scan:str";
        redis.opsForHash().put(hashA, "f", "v");
        redis.opsForHash().put(hashB, "f", "v");
        redis.opsForValue().set(strKey, "v");

        // demo 单批性质断言：TYPE 过滤服务端生效，返回键只能是 hash 或
        // 已消失（弱一致）；单批不保证覆盖全键空间，不断言包含播种键
        for (String key : demo.scanByType("0", "hash", 100)) {
            assertThat(redis.type(key).code()).isIn("hash", "none");
        }

        // 单游标自洽遍历：游标与键批出自同一次 SCAN with TYPE 回复，
        // 续传序列自洽——全程存在的 hashA/hashB 必被返回（rehash-safe）
        List<String> found = new ArrayList<>();
        String cursor = "0";
        do {
            List<?> reply = scanBatchWithType(cursor, "hash", 100);
            cursor = text(reply.get(0));
            for (Object key : (List<?>) reply.get(1)) {
                found.add(text(key));
            }
        } while (!"0".equals(cursor));

        assertThat(found).contains(hashA, hashB);
        assertThat(found).doesNotContain(strKey);
        for (String key : found) {
            // DataType 枚举的文本码方法是 code()（不是 getCode()）。
            // SCAN 弱一致：迭代期间消失的键可能仍被返回（云共享
            // 键空间他测试的 hash 中途过期/被清），type 回查允许
            // "none"；但绝不允许 string/zset 等其他类型——那才是
            // TYPE 过滤失效（本地单测键空间只有本类键，恒为 hash）
            assertThat(redis.type(key).code()).isIn("hash", "none");
        }
    }

    /**
     * 【任务30】单游标自洽遍历的取批 helper：单次原生 SCAN with TYPE，
     * 同一回复取 [新游标, 键数组]——游标续传与键批出自同一次扫描，
     * 桶序列自洽（双独立游标漂移根因见类头）。原生通道与 demo 同款：
     * 三参 execute + 显式 ArrayOutput 绕过 TypeHints（两参 execute 落
     * 默认 ByteArrayOutput 会丢嵌套数组结构，见 Redis60Demo 类头陷阱），
     * getDelegate 剥掉 StringRedisTemplate 的装饰器取原生 LettuceConnection。
     */
    private List<?> scanBatchWithType(String cursor, String type, int count) {
        Object reply = redis.execute((RedisCallback<Object>) connection ->
                ((LettuceConnection) ((DecoratedRedisConnection) connection).getDelegate())
                        .execute("SCAN", new ArrayOutput<>(ByteArrayCodec.INSTANCE),
                                cursor.getBytes(StandardCharsets.UTF_8),
                                "TYPE".getBytes(StandardCharsets.UTF_8),
                                type.getBytes(StandardCharsets.UTF_8),
                                "COUNT".getBytes(StandardCharsets.UTF_8),
                                String.valueOf(count).getBytes(StandardCharsets.UTF_8)));
        assertThat(reply).isInstanceOf(List.class);
        List<?> parts = (List<?>) reply;
        assertThat(parts).hasSize(2);
        return parts;
    }

    /** 【任务30】回复防御转换：bulk→byte[] 转 UTF-8 文本，绝不裸 cast */
    private static String text(Object reply) {
        return reply instanceof byte[] raw
                ? new String(raw, StandardCharsets.UTF_8) : String.valueOf(reply);
    }

    /** 【文章 27-16】类级清场：SCAN MATCH 本类 runId 前缀 → UNLINK，只删自己 */
    @AfterAll
    static void cleanupKeys() {
        CLEANUP.cleanup();
    }
}