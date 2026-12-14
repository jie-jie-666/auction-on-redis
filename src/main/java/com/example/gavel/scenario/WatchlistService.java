package com.example.gavel.scenario;

import com.example.gavel.common.RedisKeyConstants;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.BoundHashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 【文章 27-4】关注清单服务（Hash 结构）：竞买人收藏拍品的主存储。
 *
 * <p>四问框架：
 * <ol>
 *   <li><b>解决什么问题</b>：竞买人把感兴趣的拍品加入关注清单，开拍前收到提醒、
 *       登录后一键查看"我关注了什么、什么时候关注的"。核心诉求是
 *       "按用户聚合、按拍品单点增删查"——一个用户 N 件关注，每件带关注时间。</li>
 *   <li><b>不用会怎样</b>：关注关系落 MySQL 表当然可行，但"我的关注"页每次都要
 *       走一次数据库查询；拍卖开场瞬间万人同时刷关注列表，数据库连接池被打满，
 *       而这份数据读多写少、单用户体量小（几十件），正是内存结构的主场。
 *       不用 Redis 则高频读全部压到库上，且"批量判断这几件是否已关注"
 *       需要 IN 查询拼装，远不如 HMGET 一条命令直接。</li>
 *   <li><b>替代方案（只列同等或更优）</b>：MySQL 关注表在持久性与复杂查询
 *       （按时间排序分页、跨用户统计）上更优——生产级做法是"库为事实源、
 *       Redis 为读加速"，本服务承担读加速层，关注关系的关键业务动作
 *       （开拍提醒订阅）仍以库为准。纯 Set 结构（SADD lotId）更省内存，
 *       但丢失"关注时间"维度，无法做"关注满 7 天提醒"这类运营动作；
 *       Hash 用 field=lotId、value=关注时间，一次 HGETALL 全量取回，
 *       单件 HGET/HSET/HDEL 都是 O(1)，是"带属性的集合"的最优形态。</li>
 *   <li><b>利用 Redis 什么性质 / 适用边界</b>：小 Hash 底层是 listpack
 *       （紧凑连续内存，字段少时比 hashtable 省内存且缓存友好），
 *       字段数超过 hash-max-listpack-entries（默认 128）自动转 hashtable，
 *       单字段操作仍 O(1)。boundHashOps 把键绑定进操作对象，
 *       后续 put/get 不再重复传键——底层每条命令仍是独立的 H 命令，
 *       单线程服务端保证每条命令原子，但"读-改-写"跨命令组合不原子，
 *       需要原子组合时用 Lua（本平台共享脚本见 RedisScripts）。
 *       边界：关注清单是可重建的派生数据，Redis 宕机可从库回放，
 *       故本服务不做双写；离线临时清单 7 天 TTL 自动回收。</li>
 * </ol>
 *
 * <p>双结构分工（与 TagService 协作）：Hash 是主存储（带关注时间），
 * 同时维护一个 Set 镜像键（WATCHLIST+"set:"+userId，纯 lotId 集合）——
 * Set 专供集合代数（SINTER 共同关注、SINTERCARD 交集计数），
 * Hash 专供带属性单点操作。两种结构各取所长，同一业务事实两份投影，
 * 写入在本服务内同步完成（单机 Redis 两条命令间隙极短；若要求严格一致
 * 可换 Lua 原子双写，本场景关注/取关允许毫秒级投影延迟）。
 *
 * <p>键名前缀可注入：生产构造器固定引用 RedisKeyConstants 单一来源；
 * 测试构造器注入 TEST_PREFIX 命名空间，配合 TestKeyCleanup 定向清场，
 * 共享内嵌实例上互不污染——这是"键名单一来源"与"测试隔离"两全的接缝。
 */
@Service
public class WatchlistService {

    /** 离线临时清单 TTL：7 天。游客关注后一直不登录，临时键自动回收防内存泄漏 */
    private static final Duration TEMP_TTL = Duration.ofDays(7);

    /** 字符串模板：关注时间存 ISO 文本，redis-cli 直接可读可审计 */
    private final StringRedisTemplate redis;

    /** 主存储键前缀：生产 = RedisKeyConstants.WATCHLIST（gavel:watchlist:） */
    private final String watchlistPrefix;

    /** Set 镜像键前缀：生产 = WATCHLIST + "set:"，供 TagService 做交集代数 */
    private final String watchSetPrefix;

    /**
     * 【文章 27-4】生产构造器：@Autowired 标注在多构造器场景指明装配入口，
     * 键前缀委托给冻结常量——业务代码绝不手写字符串前缀。
     */
    @Autowired
    public WatchlistService(StringRedisTemplate redis) {
        this(redis, RedisKeyConstants.WATCHLIST, RedisKeyConstants.WATCHLIST + "set:");
    }

    /**
     * 【文章 27-4】全参构造器：前缀显式注入。测试以 TestKeyCleanup.keyPrefix()
     * 派生命名空间，保证 @AfterAll SCAN+UNLINK 能扫到本类全部键。
     */
    public WatchlistService(StringRedisTemplate redis, String watchlistPrefix, String watchSetPrefix) {
        this.redis = redis;
        this.watchlistPrefix = watchlistPrefix;
        this.watchSetPrefix = watchSetPrefix;
    }

    /**
     * 【文章 27-4】关注拍品（HSET + SADD 双写）。
     * 业务：用户点"关注"，记录 lotId 与关注时刻；重复关注覆盖时间
     * （以最后一次为准，运营语义"最近一次表达兴趣"）。
     * 语法：boundHashOps(key) 返回绑定该键的 Hash 操作对象，
     * put(field, value) 即 HSET——field 是 lotId 字符串，value 是 ISO 时间文本。
     * LocalDateTime.now().toString() 输出 "2027-06-01T10:15:30" 形态，
     * 人可读、可字典序排序、跨语言可解析。
     * Set 镜像同步 SADD：SADD 对已存在成员返回 0 不报错，天然幂等。
     */
    public void watch(long userId, long lotId) {
        BoundHashOperations<String, String, String> hash =
                redis.boundHashOps(watchlistPrefix + userId);
        hash.put(String.valueOf(lotId), LocalDateTime.now().toString());
        redis.opsForSet().add(watchSetPrefix + userId, String.valueOf(lotId));
    }

    /**
     * 【文章 27-4】取消关注（HDEL + SREM 双写）。
     * HDEL 删除不存在的 field 返回 0 不报错——取关幂等，重复点击无副作用。
     * 返回是否真的删掉了（false = 本来就没关注），供前端提示差异化。
     */
    public boolean unwatch(long userId, long lotId) {
        Long removed = redis.<String, String>boundHashOps(watchlistPrefix + userId)
                .delete(String.valueOf(lotId));
        redis.opsForSet().remove(watchSetPrefix + userId, String.valueOf(lotId));
        return removed != null && removed > 0;
    }

    /**
     * 【文章 27-4】查单件关注时间（HGET）。
     * Optional 显式表达"未关注是正常分支"：null → empty，
     * 调用方 orElse 处理，杜绝 NPE 散落。时间文本解析回 LocalDateTime，
     * 解析失败（脏数据）同样返回 empty 并留待数据修复，不抛异常打断页面。
     * 语法细节：boundHashOps 是泛型方法 &lt;HK,HV&gt;，链式调用时编译器
     * 无法从外层赋值目标反推 HK/HV（会退化成 Object），故显式类型见证
     * redis.&lt;String,String&gt;boundHashOps(...)——field/value 都按字符串
     * 序列化/反序列化，取回即 String，无需强转。
     */
    public Optional<LocalDateTime> watchedAt(long userId, long lotId) {
        String value = redis.<String, String>boundHashOps(watchlistPrefix + userId)
                .get(String.valueOf(lotId));
        if (value == null) {
            return Optional.empty();
        }
        try {
            return Optional.of(LocalDateTime.parse(value));
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    /**
     * 【文章 27-4】是否关注（HEXISTS）。
     * 比 HGET 更轻：只判存在不取值，O(1)。详情页"关注按钮高亮"专用。
     */
    public boolean isWatching(long userId, long lotId) {
        Boolean exists = redis.<String, String>boundHashOps(watchlistPrefix + userId)
                .hasKey(String.valueOf(lotId));
        return Boolean.TRUE.equals(exists);
    }

    /**
     * 【文章 27-4】全部关注时间值（HVALS）。
     * 返回 List&lt;String&gt;（ISO 时间文本），与 keys() 的 field 集合配合
     * 可还原完整清单；只要"关注了哪些"时用 keys() 更省带宽。
     */
    public List<String> watchedTimestamps(long userId) {
        List<String> values = redis.<String, String>boundHashOps(watchlistPrefix + userId).values();
        return values == null ? List.of() : values;
    }

    /**
     * 【文章 27-4】批量查关注时间（HMGET）。
     * 业务：列表页一次渲染 20 件拍品，逐件 HGET 要 20 次网络往返，
     * HMGET 一条命令取回全部 field 的值——O(N) 服务端一次完成，
     * 未关注的 field 对应位置返回 null（不是缺位！），
     * 返回列表与入参 lotIds 顺序严格对齐，调用方按下标判断。
     */
    public List<String> watchedAtBatch(long userId, List<Long> lotIds) {
        List<String> fields = lotIds.stream().map(String::valueOf).toList();
        List<String> values = redis.<String, String>boundHashOps(watchlistPrefix + userId).multiGet(fields);
        return values == null ? List.of() : values;
    }

    /**
     * 【文章 27-4】全部关注的 lotId（HKEYS）。
     * 返回 Set&lt;String&gt;：field 集合即 lotId 集合。
     * 大 Hash 慎用（O(N) 全量遍历），本场景单用户关注量几十件，安全。
     */
    public Set<String> watchedLotIds(long userId) {
        Set<String> fields = redis.<String, String>boundHashOps(watchlistPrefix + userId).keys();
        return fields == null ? Set.of() : fields;
    }

    /**
     * 【文章 27-4】清单键是否存在（EXISTS）。
     * 键级判断而非字段级：用户从未关注过任何拍品时键根本不存在，
     * 页面可据此展示"空清单引导"而不是渲染空列表。
     */
    public boolean hasWatchlist(long userId) {
        return Boolean.TRUE.equals(redis.hasKey(watchlistPrefix + userId));
    }

    /**
     * 【文章 27-4】游客离线关注（临时 Hash + 7 天 TTL）。
     * 业务：未登录用户也能点关注，前端生成设备级 tempId，
     * 清单暂存 WATCHLIST+"temp:"+tempId；登录时调 mergeOnLogin 归户。
     * 语法：expire 给键设物理 TTL——Redis 惰性+定期双策略删除过期键，
     * 游客永不登录也不泄漏内存。每次离线关注刷新 TTL（活跃游客延长保留）。
     */
    public void watchOffline(String tempId, long lotId) {
        String tempKey = watchlistPrefix + "temp:" + tempId;
        redis.<String, String>boundHashOps(tempKey).put(String.valueOf(lotId), LocalDateTime.now().toString());
        redis.expire(tempKey, TEMP_TTL);
    }

    /**
     * 【文章 27-4】登录合并：临时清单 → 正式清单 → DEL 临时键。
     * 业务：游客登录后离线关注一件不丢。合并语义用 putIfAbsent（HSETNX）：
     * 正式清单已有的拍品保留原关注时间（更早的兴趣表达不被覆盖），
     * 只补入新增件。Set 镜像同步 SADD（幂等）。
     * 返回合并件数（含已存在的跳过件之外的新增数）。
     * 语法：entries() 即 HGETALL 一次取回临时清单全部 field→value；
     * 合并完成后 delete(tempKey) 即 DEL——临时键使命结束立即回收，
     * 不等 TTL（TTL 只是"永不登录"的兜底）。
     * 边界：HGETALL 与逐件 HSETNX 之间非原子，极端并发下同一 tempId
     * 双端同时登录可能重复合并——HSETNX 幂等保证结果正确，只是多跑一遍。
     */
    public int mergeOnLogin(long userId, String tempId) {
        String tempKey = watchlistPrefix + "temp:" + tempId;
        Map<String, String> tempEntries = redis.<String, String>boundHashOps(tempKey).entries();
        if (tempEntries.isEmpty()) {
            return 0;
        }
        BoundHashOperations<String, String, String> userHash =
                redis.boundHashOps(watchlistPrefix + userId);
        int merged = 0;
        for (Map.Entry<String, String> entry : tempEntries.entrySet()) {
            Boolean added = userHash.putIfAbsent(entry.getKey(), entry.getValue());
            redis.opsForSet().add(watchSetPrefix + userId, entry.getKey());
            if (Boolean.TRUE.equals(added)) {
                merged++;
            }
        }
        redis.delete(tempKey);
        return merged;
    }
}