package com.example.gavel.util;

import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.TestKeyCleanup;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【文章 27-16】【复杂】ScanCleanupUtil 集成测试：SCAN 收集 + UNLINK 批删 + 幂等 + 不越界。
 *
 * <p>验证什么：
 * <ol>
 *   <li>scanKeys 完整收集：本前缀键一个不漏（可能重复，Set 去重后恰好）；</li>
 *   <li>cleanupByPattern 删除数 = 键数，删后键全消失；</li>
 *   <li>幂等：重复执行第二次删除数为 0——清理工具必须可安全重跑；</li>
 *   <li>分批路径：550 键 &gt; SCAN_COUNT 500，跨批 UNLINK 无遗漏；</li>
 *   <li>不越界：他前缀键原样保留（共享实例上误删即事故）。</li>
 * </ol>
 *
 * <p>测试纪律：两个 TestKeyCleanup 实例（本前缀 + 对照前缀），
 * 键全带 runId；@AfterAll 各自定向清场。全程零 KEYS/FLUSH。
 * ★云延迟硬化（云 8.2.13 首跑 "Command timed out after 5s" 的根因）：
 * 550 逐个 SET×RTT≈40ms≈22s 播种窗，隧道瞬时停顿（>5s）即单命令
 * 超时（纯延迟 flaky，非生产缺陷）。timeout=30s 容忍停顿 +
 * pipeline 播种缩暴露窗——预算已收敛到基类
 * AbstractEmbeddedRedisTest 的 @TestPropertySource 统一继承
 * （任务33 全类普查，全部 Spring 测试子类同款 30s，不再逐类
 * 重复声明），内嵌共享单例坐标不变，生产 ScanCleanupUtil 逻辑不动。
 *
 * <p>【复杂】复杂点：①云延迟硬化（flaky D 根因修复，云 8.2.13 首跑
 * "Command timed out after 5s"）——550 逐个 SET×RTT≈40ms≈22s 播种窗，
 * 隧道瞬时停顿（>5s）即单命令超时（纯延迟 flaky 非生产缺陷）；修法
 * executePipelined 一次打包 550 条 SET（550 次往返→1 次，播种亚秒级）+
 * timeout=30s 已收敛基类统一继承；pipeline 只改测试播种方式，被测
 * SCAN+UNLINK 分批逻辑不变；②SCAN 弱一致性——返回 List 可能重复，
 * Set 去重后恰好 25（正确消费姿势）；③分批边界——550>SCAN_COUNT 500
 * 强制 subList 跨批（500+50），批边界算错/漏尾批则删除数<550；④不越界
 * 铁律——双 TestKeyCleanup 实例对照前缀，他前缀键原样保留（共享实例
 * 误删即事故）。读者需注意：幂等重跑归零是 UNLINK 对不存在键回 0
 * 非异常，清理工具必须可安全重跑。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：ScanCleanupUtil 清理工具全契约——scanKeys
 *       完整收集（一个不漏、可能重复）、cleanupByPattern 删除数=键数
 *       且删后键全消失、幂等（第二次删除数 0）、分批路径（550 键
 *       跨批 UNLINK 无遗漏）、不越界（他前缀键原样保留）。对应 Redis
 *       SCAN 弱一致性游标迭代 + UNLINK 异步删除 + 分批输出缓冲区保护。</li>
 *   <li><b>②怎么测</b>：真实 Redis（内嵌单例/external 云 db15）；
 *       executePipelined 一次打包 550 条 SET 播种（云延迟硬化，550 次
 *       往返→1 次）；双 TestKeyCleanup 实例（CLEANUP 本前缀 + OTHER
 *       对照前缀）键全带 runId；550>SCAN_COUNT 500 强制 subList 分批；
 *       new HashSet 去重后断言 size；重跑 cleanupByPattern 断言归零；
 *       @AfterAll 两前缀各自定向 SCAN+UNLINK。全程零 KEYS/FLUSH。
 *       超时预算继承基类 30s（任务33 全类普查统一）。</li>
 *   <li><b>③为什么可以这样测</b>：SCAN 弱一致性是协议事实（游标
 *       迭代在 rehash 期间可能返回重复元素），Set 去重是合法消费姿势
 *       非掩盖缺陷；分批是输出缓冲区保护（单命令参数过多撑大缓冲区），
 *       550>500 强制跨批钉死边界正确性；云延迟校正修测试编排（pipeline
 *       播种缩暴露窗 + 30s 预算容忍停顿）不碰生产逻辑不碰绿——纯延迟
 *       flaky（D 类）非生产缺陷；幂等是 UNLINK 对不存在键回 0 的确定性
 *       语义，让运维重跑/测试重跑安全；不越界是共享实例清场铁律
 *       （MATCH 精确锚定 runId 前缀，清理范围绝不能扩散）。</li>
 * </ul>
 */
class ScanCleanupUtilTest extends AbstractEmbeddedRedisTest {

    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    /** 对照前缀：清理绝不能碰这些键 */
    private static final TestKeyCleanup OTHER = new TestKeyCleanup();

    private final ScanCleanupUtil scanCleanupUtil;
    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 27-16】构造器注入：显式 @Autowired */
    @Autowired
    ScanCleanupUtilTest(ScanCleanupUtil scanCleanupUtil, StringRedisTemplate stringRedisTemplate) {
        this.scanCleanupUtil = scanCleanupUtil;
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 27-16】scanKeys 完整收集：25 键去重后恰好 25，全匹配前缀。
     *
     * <p>返回 List 可能含重复（SCAN 弱一致性语义），调用方按需 Set 去重——
     * 本测试演示正确消费姿势：new HashSet<>(list) 后断言 size。
     */
    @Test
    void scanKeysCollectsAllMatchingKeys() {
        for (int i = 0; i < 25; i++) {
            stringRedisTemplate.opsForValue().set(CLEANUP.keyPrefix() + "collect:" + i, "v" + i);
        }

        List<String> keys = scanCleanupUtil.scanKeys(CLEANUP.keyPrefix() + "collect:*");
        Set<String> deduped = new HashSet<>(keys);

        assertThat(deduped).hasSize(25);
        assertThat(deduped).allSatisfy(key ->
                assertThat(key).startsWith(CLEANUP.keyPrefix() + "collect:"));
    }

    /**
     * 【文章 27-16】清理 + 幂等：首删 40，重删 0，键全消失。
     *
     * <p>幂等是清理工具的硬要求：运维重跑、测试重跑都不能报错或误删。
     * UNLINK 对不存在的键返回 0 而非异常——第二次清理自然归零。
     */
    @Test
    void cleanupDeletesAllAndSecondRunIsZero() {
        for (int i = 0; i < 40; i++) {
            stringRedisTemplate.opsForValue().set(CLEANUP.keyPrefix() + "idem:" + i, "v" + i);
        }
        String pattern = CLEANUP.keyPrefix() + "idem:*";

        assertThat(scanCleanupUtil.cleanupByPattern(pattern)).isEqualTo(40L);
        assertThat(scanCleanupUtil.cleanupByPattern(pattern)).isZero();
        assertThat(stringRedisTemplate.hasKey(CLEANUP.keyPrefix() + "idem:0")).isFalse();
        assertThat(stringRedisTemplate.hasKey(CLEANUP.keyPrefix() + "idem:39")).isFalse();
    }

    /**
     * 【文章 27-16】分批路径：550 键跨两批 UNLINK（500 + 50），无遗漏。
     *
     * <p>为什么分批：单命令参数过多会撑大输出缓冲区，分批让服务端压力平滑。
     * 550 &gt; SCAN_COUNT 500 强制走 subList 分批逻辑——若批边界算错
     * （如 from + count 越界、漏尾批），删除数会少于 550。
     */
    @Test
    void cleanupHandlesMoreKeysThanOneBatch() {
        // ★云延迟校正：550 逐个 SET×RTT≈40ms≈22s 播种窗——隧道瞬时
        // 停顿（>5s）即单命令超时。executePipelined 一次打包 550 条 SET
        // （550 次往返→1 次，播种缩到亚秒级，暴露窗骤减）；配合类级
        // timeout=30s 容忍停顿。pipeline 只改测试播种方式，被测的
        // SCAN+UNLINK 分批逻辑不变（550>500 仍强制跨批）
        stringRedisTemplate.executePipelined((RedisCallback<Object>) connection -> {
            for (int i = 0; i < 550; i++) {
                connection.stringCommands().set(
                        (CLEANUP.keyPrefix() + "batch:" + i).getBytes(StandardCharsets.UTF_8),
                        ("v" + i).getBytes(StandardCharsets.UTF_8));
            }
            return null;
        });

        assertThat(scanCleanupUtil.cleanupByPattern(CLEANUP.keyPrefix() + "batch:*")).isEqualTo(550L);
        assertThat(scanCleanupUtil.scanKeys(CLEANUP.keyPrefix() + "batch:*")).isEmpty();
    }

    /**
     * 【文章 27-16】不越界：清理本前缀，他前缀键原样保留。
     *
     * <p>共享实例（内嵌单例/云端 db15）上还有其他测试/模块的键——
     * MATCH 模式必须精确锚定 runId 前缀，清理范围绝不能扩散。
     */
    @Test
    void cleanupNeverTouchesOtherPrefix() {
        stringRedisTemplate.opsForValue().set(CLEANUP.keyPrefix() + "mine:1", "v");
        stringRedisTemplate.opsForValue().set(OTHER.keyPrefix() + "theirs:1", "v");

        scanCleanupUtil.cleanupByPattern(CLEANUP.keyPrefix() + "mine:*");

        assertThat(stringRedisTemplate.hasKey(CLEANUP.keyPrefix() + "mine:1")).isFalse();
        assertThat(stringRedisTemplate.hasKey(OTHER.keyPrefix() + "theirs:1")).isTrue();
    }

    /** 【文章 27-16】类级清场：两个前缀各自定向 SCAN+UNLINK */
    @AfterAll
    static void cleanupKeys() {
        CLEANUP.cleanup();
        OTHER.cleanup();
    }
}