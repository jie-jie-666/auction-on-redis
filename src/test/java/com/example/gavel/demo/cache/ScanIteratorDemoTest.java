package com.example.gavel.demo.cache;

import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.TestKeyCleanup;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【文章 27-10】ScanIteratorDemo 集成测试：SCAN 游标完整遍历 + 去重 + 不越界。
 *
 * <p>验证什么：
 * <ol>
 *   <li>完整收集：本前缀下 30 个键一个不漏（SCAN 保证"全程存在的键
 *       至少返回一次"），他前缀键一个不混（MATCH 模式过滤在服务端执行）；</li>
 *   <li>去重收集：返回 Set 无重复——rehash 期间同一键可能出现在多个批次，
 *       LinkedHashSet 去重后键数统计才不虚高；</li>
 *   <li>计数与空模式：countByPattern 等于实际键数；无匹配模式返回 0
 *       （空遍历是正常分支，不是错误）。</li>
 * </ol>
 *
 * <p>测试纪律：两个 TestKeyCleanup 实例（本前缀 + 对照前缀），
 * 键全带 runId；@AfterAll 各自定向 SCAN+UNLINK 清场，绝不越界。
 * 全程零 KEYS——正例测试自己必须守正例的纪律。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：SCAN 游标完整遍历 + 去重 + 不越界，对应 KEYS 禁手
 *       下的正确遍历姿势：30 键一个不漏（SCAN 保证"全程存在的键至少返回
 *       一次"，本测试键收集期间不增不删故恰好全收）；他前缀 5 键一个不混
 *       （MATCH 服务端过滤连网络传输都不发生，对照键确实存在证明是过滤
 *       生效非没写进去）；LinkedHashSet 去重（rehash 期间同键可能多批次
 *       出现，两次收集结果一致）；countByPattern=实际键数、空模式 0 正常分支。</li>
 *   <li><b>②怎么测</b>：真实 Redis + 双 TestKeyCleanup（本前缀 + 对照前缀，
 *       键全带 runId）；两次收集集合相等断言 + 前缀 startsWith/noneMatch
 *       断言不越界 + 对照键 hasKey 证存在；@AfterAll 各自定向 SCAN+UNLINK
 *       清场绝不越界，全程零 KEYS。</li>
 *   <li><b>③为什么可以这样测</b>：弱一致性是 SCAN 协议事实（键全程存在时
 *       至少返回一次、可能重复），去重是合法消费姿势；键收集期间不增不删
 *       把"至少一次"收紧为"恰好全收"，确定性断言成立；不用 DBSIZE（全库
 *       无法按模式过滤，共享实例有他键）不用 KEYS（生产禁手）；正例测试
 *       自己必须守正例纪律（零 KEYS + 定向清场）。</li>
 * </ul>
 */
class ScanIteratorDemoTest extends AbstractEmbeddedRedisTest {

    /** 本测试主前缀：收集目标键全部落这里 */
    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    /** 对照前缀：验证 MATCH 不越界——这些键必须存在但绝不出现在收集结果里 */
    private static final TestKeyCleanup OTHER = new TestKeyCleanup();

    private final ScanIteratorDemo scanIteratorDemo;
    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 27-16】构造器注入：显式 @Autowired */
    @Autowired
    ScanIteratorDemoTest(ScanIteratorDemo scanIteratorDemo, StringRedisTemplate stringRedisTemplate) {
        this.scanIteratorDemo = scanIteratorDemo;
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 27-10】完整收集 + 不越界：30 个本前缀键全收，5 个他前缀键全拒。
     *
     * <p>SCAN 的弱一致性保证只承诺"全程存在的键至少返回一次"——
     * 本测试键在收集期间不增不删，故 30 个必须恰好全收；
     * MATCH 模式过滤在服务端执行，他前缀键连网络传输都不会发生。
     */
    @Test
    void collectByPatternGetsAllOwnKeysAndNoOthers() {
        for (int i = 0; i < 30; i++) {
            stringRedisTemplate.opsForValue().set(CLEANUP.keyPrefix() + "scan:item:" + i, "v" + i);
        }
        for (int i = 0; i < 5; i++) {
            stringRedisTemplate.opsForValue().set(OTHER.keyPrefix() + "scan:item:" + i, "v" + i);
        }

        Set<String> collected = scanIteratorDemo.collectByPattern(CLEANUP.keyPrefix() + "scan:*");

        assertThat(collected).hasSize(30);
        assertThat(collected).allSatisfy(key ->
                assertThat(key).startsWith(CLEANUP.keyPrefix() + "scan:"));
        assertThat(collected).noneMatch(key -> key.startsWith(OTHER.keyPrefix()));
        // 对照键确实存在（证明"没收集到"是过滤生效，而非键根本没写进去）
        assertThat(stringRedisTemplate.hasKey(OTHER.keyPrefix() + "scan:item:0")).isTrue();
    }

    /**
     * 【文章 27-10】去重实证：两次完整收集结果一致且无重复。
     *
     * <p>键全程存在时 SCAN 保证至少返回一次，可能重复——
     * collectByPattern 用 LinkedHashSet 去重，故两次收集得到完全相同的
     * 30 键集合。若不去重，rehash 期间的重复键会让两次 size 漂移。
     */
    @Test
    void repeatedCollectionIsStableAndDeduplicated() {
        for (int i = 0; i < 20; i++) {
            stringRedisTemplate.opsForValue().set(CLEANUP.keyPrefix() + "stable:" + i, "v" + i);
        }
        String pattern = CLEANUP.keyPrefix() + "stable:*";

        Set<String> first = scanIteratorDemo.collectByPattern(pattern);
        Set<String> second = scanIteratorDemo.collectByPattern(pattern);

        assertThat(first).hasSize(20);
        assertThat(second).isEqualTo(first);
    }

    /**
     * 【文章 27-10】计数与空模式：countByPattern 等于键数；无匹配返回 0。
     *
     * <p>为什么不用 DBSIZE：全库键数无法按模式过滤（共享实例上还有
     * 其他测试/模块的键）；为什么不用 KEYS 数长度：生产禁手。
     * 空模式返回 0 是正常分支——清理工具据此判断"无需清理"。
     */
    @Test
    void countMatchesActualAndEmptyPatternReturnsZero() {
        for (int i = 0; i < 12; i++) {
            stringRedisTemplate.opsForValue().set(CLEANUP.keyPrefix() + "count:" + i, "v" + i);
        }

        assertThat(scanIteratorDemo.countByPattern(CLEANUP.keyPrefix() + "count:*")).isEqualTo(12L);
        assertThat(scanIteratorDemo.countByPattern(CLEANUP.keyPrefix() + "nomatch:*")).isZero();
    }

    /** 【文章 27-10】类级清场：两个前缀各自定向 SCAN+UNLINK */
    @AfterAll
    static void cleanupKeys() {
        CLEANUP.cleanup();
        OTHER.cleanup();
    }
}