package com.example.gavel.messaging;

import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.TestKeyCleanup;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【文章 27-8】【复杂】PipelineBatchService 镜像测试：批量打包与逐条对照。
 *
 * <p>验证什么：
 * <ol>
 *   <li>pipelinedBatch：100 条 SET + 50 条 ZADD 一次往返——
 *       回复列表恰好 150 条（顺序与发送一致），终态逐键可查；</li>
 *   <li>★并排对照：sequentialBatch 写入完全相同的数据到另一组键，
 *       两条路线终态逐键逐分值一致——Pipeline 只是传输层优化，
 *       不改变任何写入语义（这是"敢用 Pipeline 替换逐条"的前提）；</li>
 *   <li>回复形态：SET → Boolean true（OK 状态转换）、
 *       ZADD 新成员 → Boolean true（Long 1 经模板转换）；</li>
 *   <li>空批是正常分支：0 条命令回复空列表，不报错。</li>
 * </ol>
 *
 * <p>为什么不断言"Pipeline 更快"：内嵌 Redis 在本机，RTT 微秒级，
 * 耗时差异淹没在噪声里——计时断言必然偶发红。RTT 摊薄的收益
 * 在跨机房场景（RTT 毫秒级 × 命令数）才数量级显现，注释里讲清
 * 机理，测试钉死的是语义正确性（回复条数 + 终态一致）。
 *
 * <p>★非原子提醒（源码注释同款）：Pipeline 服务端仍逐条执行，
 * 命令间可插入其他客户端命令、某条失败不回滚其余——本测试
 * 单客户端无并发插队，验证的是"每条独立成功"的批处理语义。
 *
 * <p>隔离纪律：每测试独立子前缀键（CLEANUP 前缀下）；
 * LinkedHashMap 保序——回复顺序断言依赖发送顺序确定。
 *
 * <p>【复杂】复杂点：①测量学决策：不断言「Pipeline 更快」——
 * 内嵌 Redis 本机 RTT 微秒级，耗时差异淹没在噪声里，计时
 * 断言必然偶发红；RTT 摊薄收益在跨机房场景（毫秒级 RTT×
 * 命令数）才数量级显现，测试钉死语义正确性（回复条数+终态
 * 一致），机理由注释讲清；②并排对照证语义等价——同一份
 * kv/scores 分别经 Pipeline 与逐条写两组独立前缀键，逐键 GET
 * 对比+ZSet rangeWithScores 成员与分值一起比（只比成员会漏
 * 分值写错缺陷）——这是「敢用 Pipeline 替换逐条」的前提，
 * 优化不得引入静默数据损坏；③非原子提醒——Pipeline 服务端
 * 仍逐条执行，命令间可插入其他客户端命令、某条失败不回滚
 * 其余；本测试单客户端无并发插队，验证「每条独立成功」批
 * 处理语义；④executePipelined 回调 return null 陷阱——回调内
 * 读单条回复拿到 null/错位，模板统一 flush 收齐回复。读者需
 * 注意：回复形态 SET→Boolean true（OK 状态转换）、ZADD 新
 * 成员→Boolean true（Long 1 模板转换）；LinkedHashMap 保序是
 * 回复顺序断言的前提。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：Pipeline 批处理语义——100 SET+50 ZADD
 *       一次往返回复恰 150 条顺序与发送一致；并排对照两路线
 *       终态逐键逐分值一致（传输层优化不改写入语义）；回复
 *       形态 Boolean 转换；空批空列表正常分支。</li>
 *   <li><b>②怎么测</b>：真实 Redis+容器真实服务 Bean；
 *       LinkedHashMap 保序造可预测载荷；回复 hasSize(150)+
 *       allMatch(TRUE)；终态双重验证（首/中/尾键 GET+ZSet 全量
 *       成员/分值）；并排对照 30 键逐键 GET+rangeWithScores
 *       containsExactlyElementsOf；每测试独立子前缀；@AfterAll
 *       SCAN+UNLINK。</li>
 *   <li><b>③为什么可以这样测</b>：回复条数/顺序/终态是 Pipeline
 *       确定性契约精确断言；不做计时断言是测量学合法性——
 *       本机 RTT 噪声淹没差异，计时断言是假红源，性能收益由
 *       机理说明（跨机房 RTT×命令数）而非本机实测；并排对照
 *       是语义等价的最强证明（同输入两路线同终态）；单客户端
 *       无插队让「每条独立成功」断言不受非原子性干扰。</li>
 * </ul>
 */
class PipelineBatchServiceTest extends AbstractEmbeddedRedisTest {

    /** 本类专属清场器 */
    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    /** 字符串模板：终态回查（GET/ZRANGE 直读验证） */
    private final StringRedisTemplate redis;

    /** 被测服务：容器真实 Bean（单依赖，键由调用方给定可安全共享） */
    private final PipelineBatchService service;

    /** 【文章 27-8】构造器注入（测试构造器必须显式 @Autowired） */
    @Autowired
    PipelineBatchServiceTest(StringRedisTemplate redis, PipelineBatchService service) {
        this.redis = redis;
        this.service = service;
    }

    /** 造 n 条 SET 载荷：键挂指定前缀，值可预测（终态逐键断言用） */
    private static Map<String, String> kvPairs(String prefix, int n) {
        Map<String, String> kv = new LinkedHashMap<>();
        for (int i = 0; i < n; i++) {
            kv.put(prefix + "k" + i, "v" + i);
        }
        return kv;
    }

    /** 造 m 条 ZADD 分值：member=m{i}，score=i（LinkedHashMap 保序） */
    private static Map<String, Double> scores(int m) {
        Map<String, Double> scores = new LinkedHashMap<>();
        for (int i = 0; i < m; i++) {
            scores.put("m" + i, (double) i);
        }
        return scores;
    }

    /**
     * 【文章 27-8】Pipeline 正路径：150 条命令一次往返，回复齐全。
     * 业务：开场前预热拍品详情（SET）+ 排行榜投影（ZADD）。
     * 语法点：executePipelined 回调 return null（回调内读单条回复
     * 会拿到 null/错位——经典坑），模板统一 flush 收齐回复；
     * 回复 List 顺序与发送一致：前 100 条 SET、后 50 条 ZADD。
     * 终态双重验证：抽查首尾键 GET + ZSet 全量成员/分值。
     */
    @Test
    void pipelinedBatchReturnsAllRepliesAndWritesFinalState() {
        String prefix = CLEANUP.keyPrefix() + "pipe:";
        String zsetKey = prefix + "rank";
        Map<String, String> kv = kvPairs(prefix, 100);
        Map<String, Double> scores = scores(50);

        List<Object> replies = service.pipelinedBatch(kv, zsetKey, scores);

        // 回复条数 = 命令条数，顺序一致：SET→true，ZADD 新成员→true
        assertThat(replies).hasSize(150);
        assertThat(replies).allMatch(Boolean.TRUE::equals);

        // 终态抽查：首/尾/中间键值逐一对应
        assertThat(redis.opsForValue().get(prefix + "k0")).isEqualTo("v0");
        assertThat(redis.opsForValue().get(prefix + "k49")).isEqualTo("v49");
        assertThat(redis.opsForValue().get(prefix + "k99")).isEqualTo("v99");

        // ZSet 全量：50 成员按分值升序，scoreOf 抽查
        Set<String> members = redis.opsForZSet().range(zsetKey, 0, -1);
        assertThat(members).hasSize(50);
        assertThat(members).containsExactlyElementsOf(
                IntStream.range(0, 50).mapToObj(i -> "m" + i).toList());
        assertThat(redis.opsForZSet().score(zsetKey, "m49")).isEqualTo(49.0);
    }

    /**
     * 【文章 27-8】★并排对照：Pipeline 与逐条终态完全一致。
     * 业务：把预热任务从逐条改 Pipeline 是纯性能优化——
     * 数据语义必须一字不差，否则"优化"引入静默数据损坏。
     * 手法：同一份 kv/scores 分别写两组独立前缀键（pipe- side /
     * seq- side），逐键 GET 对比 + ZSet 带分值全量对比。
     * 语法点：withScores 的 rangeWithScores 返回 TypedTuple 集合，
     * 成员与分值一起比——只比成员会漏掉分值写错的缺陷。
     */
    @Test
    void pipelinedAndSequentialProduceIdenticalFinalState() {
        String pipePrefix = CLEANUP.keyPrefix() + "cmp-pipe:";
        String seqPrefix = CLEANUP.keyPrefix() + "cmp-seq:";
        Map<String, String> pipeKv = kvPairs(pipePrefix, 30);
        Map<String, String> seqKv = kvPairs(seqPrefix, 30);
        Map<String, Double> scores = scores(20);

        service.pipelinedBatch(pipeKv, pipePrefix + "rank", scores);
        service.sequentialBatch(seqKv, seqPrefix + "rank", scores);

        // 逐键对比：30 条 String 值完全一致
        for (int i = 0; i < 30; i++) {
            assertThat(redis.opsForValue().get(pipePrefix + "k" + i))
                    .isEqualTo(redis.opsForValue().get(seqPrefix + "k" + i));
        }
        // ZSet 成员+分值一起对比（顺序即分值升序，两边同序）
        assertThat(redis.opsForZSet().rangeWithScores(pipePrefix + "rank", 0, -1))
                .containsExactlyElementsOf(
                        redis.opsForZSet().rangeWithScores(seqPrefix + "rank", 0, -1));
    }

    /**
     * 【文章 27-8】空批正常分支：0 条命令 → 空回复列表。
     * 业务：预热清单为空（场次无拍品）——批处理入口不该报错，
     * Optional/空集合是正常分支的契约同样适用于批处理。
     * 语法点：executePipelined 回调一条命令都没发，flush 后
     * 回复列表为空（不是 null）——调用方按 List 语义安全遍历。
     */
    @Test
    void emptyBatchIsNormalBranch() {
        String prefix = CLEANUP.keyPrefix() + "empty:";
        List<Object> replies = service.pipelinedBatch(
                Map.of(), prefix + "rank", Map.of());
        assertThat(replies).isEmpty();
        assertThat(redis.hasKey(prefix + "rank")).isFalse();
    }

    /** 【文章 27-16】类级清场：SCAN MATCH 本类 runId 前缀 → UNLINK，只删自己 */
    @AfterAll
    static void cleanupKeys() {
        CLEANUP.cleanup();
    }
}