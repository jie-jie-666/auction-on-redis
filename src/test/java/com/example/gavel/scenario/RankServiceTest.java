package com.example.gavel.scenario;

import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.TestKeyCleanup;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【文章 27-6】RankService 镜像测试：ZSet 排行榜读端（降序/名次/金额/流水）。
 *
 * <p>验证什么：
 * <ol>
 *   <li>ZREVRANGE WITHSCORES 降序 TopN，金额经 BigDecimal.valueOf 精确还原；</li>
 *   <li>ZREVRANK 是 0 起名次（展示层 +1），未出价者 Optional.empty；</li>
 *   <li>ZSCORE 取当前最高价、ZCARD 取上榜人数；</li>
 *   <li>同分并列的确定性排序（score 相同按 member 字典序，降序遍历即逆字典序）；</li>
 *   <li>BID_HISTORY List 流水保序读回；空榜/非法 limit 是正常分支。</li>
 * </ol>
 *
 * <p>读写分工：BID_RANK/BID_HISTORY 的写入归 M2 出价链路，本测试用模板
 * ZADD/RPUSH 模拟 M2 已写入的数据，被测服务只读——与生产职责边界一致。
 *
 * <p>金额纪律：断言一律 isEqualByComparingTo（BigDecimal 比数值不比标度，
 * 9000.0 与 9000.00 数值相等），绝不用 double 相等判断金额。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：ZSet 排行榜读端契约——ZREVRANGE
 *       WITHSCORES 降序 TopN 金额 BigDecimal.valueOf 精确还原
 *       （无浮点尾数）；ZREVRANK 0 起名次（展示层 +1）未出价
 *       Optional.empty；ZSCORE 当前最高价/ZCARD 上榜人数；同分
 *       并列确定性顺序（score 同按 member 字典序，降序遍历即
 *       逆字典序）；BID_HISTORY List 流水保序；空榜/非法 limit
 *       正常分支。</li>
 *   <li><b>②怎么测</b>：真实 Redis+模板 ZADD/RPUSH 模拟 M2 已
 *       写入数据（读写分工与生产职责边界一致，被测服务只读）；
 *       手动 new 服务注入 CLEANUP 前缀；金额断言一律
 *       isEqualByComparingTo 比数值不比标度；同分并列
 *       containsExactly(22,21) 钉逆字典序；@AfterAll SCAN+UNLINK。</li>
 *   <li><b>③为什么可以这样测</b>：ZSet 同分按 member 字典序存储
 *       是确定性语义——并列顺序精确断言可复现（页面不抖动）；
 *       BigDecimal.valueOf(double) 走 Double.toString 最短十进制
 *       表示恰好还原人类写入的金额文本，isEqualByComparingTo
 *       避免标度差异假红；读端测试用模板模拟上游写入，只验
 *       自己职责（M2 写入正确性归出价链路测试）；「同额先出价
 *       者优先」由 DB 流水 id 决定不由榜单决定，榜单只负责
 *       稳定展示。</li>
 * </ul>
 */
class RankServiceTest extends AbstractEmbeddedRedisTest {

    /** 本类专属清场器 */
    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    /** 字符串模板：模拟 M2 写入排行与流水 */
    private final StringRedisTemplate redis;

    /** 被测服务：排行/流水键前缀都在测试命名空间 */
    private final RankService rank;

    /** 排行榜键前缀 */
    private final String rankPrefix;

    /** 出价流水键前缀 */
    private final String historyPrefix;

    /** 【文章 27-6】构造器注入（测试构造器必须显式 @Autowired） */
    @Autowired
    RankServiceTest(StringRedisTemplate redis) {
        this.redis = redis;
        this.rankPrefix = CLEANUP.keyPrefix() + "bid:rank:";
        this.historyPrefix = CLEANUP.keyPrefix() + "bid:history:";
        this.rank = new RankService(redis, rankPrefix, historyPrefix);
    }

    /**
     * 【文章 27-6】降序 TopN + 金额精确还原。
     * 业务：竞价页"当前领先"榜单，价高者在前；金额显示必须与出价一致
     * （不能出现 12500.500000000001 这类浮点尾数）。
     * 语法点：reverseRangeWithScores 回 LinkedHashSet 保降序；
     * BigDecimal.valueOf(double) 走 Double.toString 的最短十进制表示，
     * 恰好还原人类写入的金额文本。
     */
    @Test
    void topReturnsDescendingWithExactAmount() {
        long lotId = 6001L;
        redis.opsForZSet().add(rankPrefix + lotId, "11", 9000.00);
        redis.opsForZSet().add(rankPrefix + lotId, "12", 12500.50);
        redis.opsForZSet().add(rankPrefix + lotId, "13", 8000.00);

        List<RankEntry> top = rank.top(lotId, 2);

        assertThat(top).hasSize(2);
        assertThat(top.get(0).getUserId()).isEqualTo(12L);
        assertThat(top.get(0).getAmount()).isEqualByComparingTo("12500.50");
        assertThat(top.get(1).getUserId()).isEqualTo(11L);
        assertThat(top.get(1).getAmount()).isEqualByComparingTo(new BigDecimal("9000.00"));
    }

    /**
     * 【文章 27-6】名次 0 起 + 当前价 + 未出价空分支。
     * 业务：竞价页"你当前第 1 名"（服务回 0，控制器 +1）、"你的最高出价"；
     * 从未出价的用户显示"未出价"而不是报错。
     * 语法点：ZREVRANK 沿 skiplist 累计跨度即名次 O(logN)；
     * ZSCORE 走 hashtable 直查 O(1)；两者对不存在的 member 都回 nil。
     */
    @Test
    void rankIsZeroBasedAndUnknownBidderIsEmpty() {
        long lotId = 6002L;
        redis.opsForZSet().add(rankPrefix + lotId, "21", 15000.00);
        redis.opsForZSet().add(rankPrefix + lotId, "22", 14000.00);

        assertThat(rank.rankOf(lotId, 21L)).contains(0L);
        assertThat(rank.rankOf(lotId, 22L)).contains(1L);
        assertThat(rank.scoreOf(lotId, 21L)).isPresent();
        assertThat(rank.scoreOf(lotId, 21L).orElseThrow()).isEqualByComparingTo("15000.00");
        assertThat(rank.rankOf(lotId, 999L)).isEmpty();
        assertThat(rank.scoreOf(lotId, 999L)).isEmpty();
    }

    /**
     * 【文章 27-6】同分并列的确定性顺序。
     * 业务：两人出价相同，榜单顺序必须稳定可复现（否则页面每次刷新抖动，
     * 且"同额先出价者优先"的落槌规则由 DB 流水 id 决定，不由榜单决定）。
     * 语法点：ZSet 同 score 时按 member 字典序升序存储；ZREVRANGE 是
     * 逆序遍历，故同分成员呈字典序降序——"22" 排在 "21" 前。
     */
    @Test
    void equalScoresFallBackToMemberLexicographicOrder() {
        long lotId = 6003L;
        redis.opsForZSet().add(rankPrefix + lotId, "21", 10000.00);
        redis.opsForZSet().add(rankPrefix + lotId, "22", 10000.00);

        List<RankEntry> top = rank.top(lotId, 10);

        assertThat(top).extracting(RankEntry::getUserId).containsExactly(22L, 21L);
        assertThat(rank.bidderCount(lotId)).isEqualTo(2L);
    }

    /**
     * 【文章 27-6】出价流水保序 + 上榜人数 + 空榜分支。
     * 业务："出价记录"弹层按时间序展示流水；预展期无人出价时榜单为空、
     * 流水为空，页面展示空态。
     * 语法点：LRANGE 0 -1 整表保序（M2 用 RPUSH 追加时间序）；
     * ZCARD 对不存在的键回 0；limit ≤ 0 是非法分页参数，服务防御返回空。
     */
    @Test
    void historyKeepsOrderAndEmptyBoardIsNormal() {
        long lotId = 6004L;
        redis.opsForList().rightPushAll(historyPrefix + lotId,
                "{\"userId\":31,\"amount\":9000}", "{\"userId\":32,\"amount\":9500}");
        redis.opsForZSet().add(rankPrefix + lotId, "31", 9000.00);

        assertThat(rank.bidHistory(lotId)).containsExactly(
                "{\"userId\":31,\"amount\":9000}", "{\"userId\":32,\"amount\":9500}");
        assertThat(rank.bidderCount(lotId)).isEqualTo(1L);

        assertThat(rank.top(lotId, 0)).isEmpty();
        assertThat(rank.top(lotId, -3)).isEmpty();
        assertThat(rank.top(6999L, 5)).isEmpty();
        assertThat(rank.bidderCount(6999L)).isZero();
        assertThat(rank.bidHistory(6999L)).isEmpty();
    }

    /** 【文章 27-16】类级清场：只删本类 runId 前缀键 */
    @AfterAll
    static void cleanupKeys() {
        CLEANUP.cleanup();
    }
}