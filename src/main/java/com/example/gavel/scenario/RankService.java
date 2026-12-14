package com.example.gavel.scenario;

import com.example.gavel.common.RedisKeyConstants;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * 【文章 27-6】出价排行榜读端（ZSet 结构）：BID_RANK / BID_HISTORY 的消费侧。
 *
 * <p>四问框架：
 * <ol>
 *   <li><b>解决什么问题</b>：竞价页实时展示"当前领先者 TopN、我的排名、
 *       我的出价"。写入端（M2 出价模块）每次有效出价 ZADD 推进成员分数，
 *       本服务只做读：TopN 带分数、反查排名、反查分数、历史流水。</li>
 *   <li><b>不用会怎样</b>：排行榜用 MySQL 做要 ORDER BY amount DESC
 *       全量排序（filesort）或维护物化排名表（每次出价触发重排），
 *       高频出价下数据库排序成本线性放大；"我的排名"更是要 COUNT
 *       比我高的行数。ZSet 把排序做进数据结构本身，读端零计算。</li>
 *   <li><b>替代方案（只列同等或更优）</b>：Elasticsearch 在"搜索 +
 *       多维聚合排行"场景更优（按分类/年代/价格区间组合过滤后排序），
 *       但纯"单拍品出价 TopN"用不上倒排索引，ZSet 更轻更快。
 *       选型论证：本场景排序键唯一（金额）、成员唯一（userId）、
 *       读形态固定（TopN/排名/分数），正是 ZSet 的靶心。</li>
 *   <li><b>利用 Redis 什么性质 / 适用边界</b>：ZSet 底层 skiplist +
 *       hashtable 双结构——skiplist 按 score 有序支撑范围/排名查询
 *       O(logN)，hashtable 支撑 member→score 单点查 O(1)。
 *       ZREVRANGE 按分数降序切片（同分按 member 字典序，确定性排序）；
 *       ZREVRANK 返回降序名次（0 起）；ZSCORE 单点取分。
 *       小 ZSet（≤128 成员且成员短）用 listpack 编码省内存，
 *       超阈值转 skiplist。边界：score 是 double，金额比较在写入端
 *       用 BigDecimal.compareTo 把关（M2 职责），读端只做展示转换；
 *       同额出价的先后判定以 bid_record 流水 id 为准（拍卖惯例
 *       先出价者优先），ZSet 同分字典序不承载业务先后语义。</li>
 * </ol>
 *
 * <p>读写分工契约：BID_RANK/BID_HISTORY 的写入归 M2（出价模块），
 * 本服务绝不 ZADD/LPUSH 这两个键——防止两个模块各自推进分数造成
 * 排行榜与流水不一致。读端只消费，派生数据的重建由 M2 负责。
 */
@Service
public class RankService {

    /** 字符串模板：member 是 userId 文本，score 由模板按 double 传输 */
    private final StringRedisTemplate redis;

    /** 排行榜键前缀：生产 = RedisKeyConstants.BID_RANK */
    private final String rankPrefix;

    /** 出价历史键前缀：生产 = RedisKeyConstants.BID_HISTORY（List 流水） */
    private final String historyPrefix;

    /** 【文章 27-6】生产构造器：键前缀委托冻结常量 */
    @Autowired
    public RankService(StringRedisTemplate redis) {
        this(redis, RedisKeyConstants.BID_RANK, RedisKeyConstants.BID_HISTORY);
    }

    /** 【文章 27-6】全参构造器：测试注入 TEST_PREFIX 命名空间 */
    public RankService(StringRedisTemplate redis, String rankPrefix, String historyPrefix) {
        this.redis = redis;
        this.rankPrefix = rankPrefix;
        this.historyPrefix = historyPrefix;
    }

    /**
     * 【文章 27-6】领先者 TopN（ZREVRANGE key 0 N-1 WITHSCORES）。
     * 语法：reverseRangeWithScores 返回 Set&lt;TypedTuple&lt;String&gt;&gt;，
     * LinkedHashSet 保持降序；TypedTuple.getValue()=member（userId 文本）、
     * getScore()=金额 double。limit ≤ 0 返回空列表（防御非法分页参数）。
     * 业务：竞价页"当前领先"榜单，limit 通常 3~10。
     * 转换：member 解析 Long、score 经 BigDecimal.valueOf 转精确十进制
     * （最短十进制表示，不暴露二进制浮点尾数）。
     */
    public List<RankEntry> top(long lotId, int limit) {
        if (limit <= 0) {
            return List.of();
        }
        Set<ZSetOperations.TypedTuple<String>> tuples =
                redis.opsForZSet().reverseRangeWithScores(rankPrefix + lotId, 0, limit - 1L);
        List<RankEntry> entries = new ArrayList<>();
        if (tuples == null) {
            return entries;
        }
        for (ZSetOperations.TypedTuple<String> tuple : tuples) {
            if (tuple.getValue() == null || tuple.getScore() == null) {
                continue;
            }
            entries.add(new RankEntry(Long.parseLong(tuple.getValue()),
                    BigDecimal.valueOf(tuple.getScore())));
        }
        return entries;
    }

    /**
     * 【文章 27-6】我的降序名次（ZREVRANK）。
     * 返回 0 起名次（第一名 = 0），展示层 +1 转人类习惯。
     * Optional 空分支：从未出价的竞买人不在榜上——ZREVRANK 回 nil，
     * 页面显示"未出价"而非报错。O(logN) skiplist 沿路累计跨度即名次。
     */
    public Optional<Long> rankOf(long lotId, long userId) {
        Long rank = redis.opsForZSet().reverseRank(rankPrefix + lotId, String.valueOf(userId));
        return Optional.ofNullable(rank);
    }

    /**
     * 【文章 27-6】我的当前最高出价（ZSCORE）。
     * O(1) hashtable 直查 member→score。未出价返回 empty；
     * 金额比较（是否高于当前价）在 M2 写入端做，读端只展示。
     */
    public Optional<BigDecimal> scoreOf(long lotId, long userId) {
        Double score = redis.opsForZSet().score(rankPrefix + lotId, String.valueOf(userId));
        return score == null ? Optional.empty() : Optional.of(BigDecimal.valueOf(score));
    }

    /**
     * 【文章 27-6】上榜人数（ZCARD）。O(1)：ZSet 头结构维护基数计数。
     * 页面"已有 N 人出价"徽标；无人出价返回 0（键不存在 ZCARD 回 0）。
     */
    public long bidderCount(long lotId) {
        Long size = redis.opsForZSet().zCard(rankPrefix + lotId);
        return size == null ? 0 : size;
    }

    /**
     * 【文章 27-6】出价历史流水（BID_HISTORY List，LRANGE 0 -1）。
     * M2 每次有效出价 LPUSH/RPUSH 一条 JSON 流水（时间序），
     * 本读端整表取回供"出价记录"弹层展示。成员是 JSON 文本，
     * 解析归展示层（服务层不掺业务反序列化，保持读端纯粹）。
     * 键不存在返回空 List——预展期无出价是正常分支。
     */
    public List<String> bidHistory(long lotId) {
        List<String> history = redis.opsForList().range(historyPrefix + lotId, 0, -1);
        return history == null ? List.of() : history;
    }
}