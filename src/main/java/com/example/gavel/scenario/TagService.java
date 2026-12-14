package com.example.gavel.scenario;

import com.example.gavel.common.RedisKeyConstants;
import io.lettuce.core.codec.ByteArrayCodec;
import io.lettuce.core.output.CommandOutput;
import io.lettuce.core.output.IntegerOutput;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.connection.DecoratedRedisConnection;
import org.springframework.data.redis.connection.lettuce.LettuceConnection;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 【文章 27-5】标签与共同关注服务（Set 结构）：拍品标签管理 + 用户间集合代数。
 *
 * <p>四问框架：
 * <ol>
 *   <li><b>解决什么问题</b>：两类诉求——① 拍品打标签（"青釉""宋式""刻花"），
 *       按标签浏览与相似推荐；② 两个竞买人的"共同关注"（社交化竞拍：
 *       好友都盯着的拍品更值得出手）。共同关注本质是集合交集运算。</li>
 *   <li><b>不用会怎样</b>：交集在应用层做要把两个用户的全部关注拉回 JVM
 *       再 retainAll——万人关注列表就是两次大网络传输 + 客户端 CPU；
 *       而 SINTER 在服务端内存里直接完成，只回传交集结果（通常几件），
 *       带宽与延迟差一个数量级。SINTERCARD 更只回一个数字，连结果集都省了。</li>
 *   <li><b>替代方案（只列同等或更优）</b>：MySQL 多对多标签表在复杂查询
 *       （标签组合过滤 + 分页 + 统计报表）上更优，是标签的事实源；
 *       Redis Set 承担在线交集/存在性判断的快路径。ES 在"标签全文检索 +
 *       聚合"场景更优，但纯集合运算用不上倒排索引的重武器。
 *       选型论证：本场景运算形态固定（交/并/存在/随机），Set 的
 *       intset/hashtable 编码 + 单线程原子命令是最短路径。</li>
 *   <li><b>利用 Redis 什么性质 / 适用边界</b>：Set 是无序不重复集合，
 *       全整数成员且体量小时用 intset（有序数组二分查找，极省内存），
 *       否则 hashtable（O(1) 判存）。SADD/SISMEMBER/SREM 均 O(1)；
 *       SINTER 复杂度 O(N*M)（N 最小集合基数、M 集合数）——
 *       服务端单线程执行，超大集合交集会阻塞其他命令，
 *       故 SINTERCARD（≥7.0）提供 LIMIT 截断、本服务对集合体量做约束
 *       （单用户关注量几十件，安全）。SMISMEMBER（≥6.2）批量判存
 *       一次 RTT 替代 N 次 SISMEMBER。SPOP/SRANDMEMBER 提供
 *       "随机抽一件关注拍品做推荐"的均匀抽样能力。</li>
 * </ol>
 *
 * <p>键命名：标签集 = WATCHLIST+"tag:"+lotId；共同关注读的是
 * WatchlistService 维护的 Set 镜像键 WATCHLIST+"set:"+userId。
 * 都派生自冻结常量 WATCHLIST 的命名空间（关注域），不新增散落前缀。
 * 版本守卫：SMISMEMBER 需 ≥6.2、SINTERCARD 需 ≥7.0，
 * 对应测试用 @RequiresRedisVersion 声明，低版本自动 skip。
 * 原生通道一律三参 execute 显式 CommandOutput（陷阱与手法见
 * Redis60Demo 类头第四问 / nativeExecute）。
 */
@Service
public class TagService {

    /** 字符串模板：标签与 lotId 都是纯文本，StringRedisTemplate 最合适 */
    private final StringRedisTemplate redis;

    /** 拍品标签键前缀：生产 = WATCHLIST + "tag:" */
    private final String tagPrefix;

    /** 用户关注 Set 镜像键前缀：生产 = WATCHLIST + "set:"（与 WatchlistService 一致） */
    private final String watchSetPrefix;

    /** 【文章 27-5】生产构造器：前缀委托冻结常量派生，单一来源 */
    @Autowired
    public TagService(StringRedisTemplate redis) {
        this(redis, RedisKeyConstants.WATCHLIST + "tag:", RedisKeyConstants.WATCHLIST + "set:");
    }

    /** 【文章 27-5】全参构造器：测试注入 TEST_PREFIX 命名空间做定向隔离 */
    public TagService(StringRedisTemplate redis, String tagPrefix, String watchSetPrefix) {
        this.redis = redis;
        this.tagPrefix = tagPrefix;
        this.watchSetPrefix = watchSetPrefix;
    }

    /**
     * 【文章 27-5】给拍品打标签（SADD）。
     * 语法：add(key, values...) 可变参数一次加多个成员，返回新增个数
     * （已存在的成员不计入、不报错）——重复打标幂等。
     * 业务：运营给"青釉缠枝莲纹瓶"打 ["青釉","缠枝莲","刻花"] 三个标签。
     */
    public long addTags(long lotId, String... tags) {
        Long added = redis.opsForSet().add(tagPrefix + lotId, tags);
        return added == null ? 0 : added;
    }

    /**
     * 【文章 27-5】移除标签（SREM）。返回实际删除数，删不存在成员返回 0。
     * 业务：运营纠错（打错的标签撤掉），幂等可重试。
     */
    public long removeTags(long lotId, String... tags) {
        Long removed = redis.opsForSet().remove(tagPrefix + lotId, (Object[]) tags);
        return removed == null ? 0 : removed;
    }

    /**
     * 【文章 27-5】拍品全部标签（SMEMBERS）。
     * O(N) 全量取回，标签量个位数安全；返回 Set 无序——
     * 展示层要稳定顺序须自行排序（无 ORDER BY 的集合顺序随编码漂移）。
     */
    public Set<String> tagsOf(long lotId) {
        return redis.opsForSet().members(tagPrefix + lotId);
    }

    /**
     * 【文章 27-5】是否含某标签（SISMEMBER）。O(1) 判存，
     * 列表页"该拍品是否青釉"角标专用，比 SMEMBERS 全量拉回再 contains 轻得多。
     */
    public boolean hasTag(long lotId, String tag) {
        return Boolean.TRUE.equals(redis.opsForSet().isMember(tagPrefix + lotId, tag));
    }

    /**
     * 【文章 27-5】批量判存（SMISMEMBER，≥6.2）。
     * 语法：isMember(key, Collection) 底层发 SMISMEMBER key m1 m2 ...，
     * 返回 Map&lt;成员, 是否存在&gt;——一次 RTT 替代 N 次 SISMEMBER。
     * 版本边界：5.0 服务端不认识 SMISMEMBER 会回 unknown command，
     * 调用方（测试）以 @RequiresRedisVersion("6.2") 守卫。
     * 语法细节：Spring 的批量重载是 isMember(K, Object...)（可变参），
     * 传 List 会匹配到单成员重载 isMember(K, Object) 而只返回 Boolean，
     * 故必须 tags.toArray() 展开；返回 Map&lt;Object,Boolean&gt; 的键是
     * 反序列化后的成员对象，这里按入参顺序重建 LinkedHashMap——
     * 保证返回 Map 的迭代顺序与请求标签顺序一致（前端按下标渲染角标），
     * 且值类型收敛为 String 键，缺失成员按 false 兜底。
     */
    public Map<String, Boolean> hasTagsBatch(long lotId, List<String> tags) {
        Map<Object, Boolean> raw = redis.opsForSet().isMember(tagPrefix + lotId, tags.toArray());
        Map<String, Boolean> result = new LinkedHashMap<>();
        for (String tag : tags) {
            result.put(tag, raw != null && Boolean.TRUE.equals(raw.get(tag)));
        }
        return result;
    }

    /**
     * 【文章 27-5】两件拍品的共同标签（SINTER）。
     * 业务：相似推荐的朴素形态——标签交集越多越相似。
     * 语法：intersect(key, otherKey) 服务端求交只回传结果，
     * 两个集合都不被修改（区别于 SINTERSTORE 写目标键）。
     */
    public Set<String> commonTags(long lotIdA, long lotIdB) {
        return redis.opsForSet().intersect(tagPrefix + lotIdA, tagPrefix + lotIdB);
    }

    /**
     * 【文章 27-5】共同标签数量（SINTERCARD，≥7.0）。
     * 只要"交集有多大"不要"交集是什么"时，SINTERCARD 只回整数，
     * 大集合场景省掉结果集传输。原生 execute 直发命令：
     * SINTERCARD numkeys key [key...] [LIMIT limit]——numkeys 必须显式给，
     * 这是 Redis 多键命令的通用语法（服务端据此区分键与选项）。
     * 返回 Long（交集基数）；LIMIT 0 表示不截断（精确计数）。
     */
    public long commonTagCount(long lotIdA, long lotIdB) {
        // SINTERCARD 回复整数 → IntegerOutput（get() 即 Long）；两参 execute
        // 落默认 ByteArrayOutput，整数回复抛 UnsupportedOperationException
        // （陷阱与手法见 Redis60Demo 类头第四问 / nativeExecute）
        Object count = nativeExecute("SINTERCARD", new IntegerOutput<>(ByteArrayCodec.INSTANCE),
                bytes("2"), bytes(tagPrefix + lotIdA), bytes(tagPrefix + lotIdB),
                bytes("LIMIT"), bytes("0"));
        return count instanceof Long n ? n : 0;
    }

    /**
     * 【文章 27-5】两个用户的共同关注（SINTER 读 Set 镜像键）。
     * 业务：社交化竞拍——"你和好友都关注了这 3 件"，
     * 交集结果直接渲染推荐位。镜像键由 WatchlistService 双写维护。
     */
    public Set<String> commonWatched(long userIdA, long userIdB) {
        return redis.opsForSet().intersect(watchSetPrefix + userIdA, watchSetPrefix + userIdB);
    }

    /**
     * 【文章 27-5】共同关注数量（SINTERCARD，≥7.0）。
     * 推荐位只展示"共同关注 N 件"徽标时用本方法，一条命令一个整数。
     */
    public long commonWatchCount(long userIdA, long userIdB) {
        // 同 commonTagCount：整数回复必须显式 IntegerOutput（见类头引用）
        Object count = nativeExecute("SINTERCARD", new IntegerOutput<>(ByteArrayCodec.INSTANCE),
                bytes("2"), bytes(watchSetPrefix + userIdA), bytes(watchSetPrefix + userIdB),
                bytes("LIMIT"), bytes("0"));
        return count instanceof Long n ? n : 0;
    }

    /**
     * 【文章 27-5】随机抽一个标签（SRANDMEMBER）。
     * 业务：详情页"猜你想搜"随机标签位。不带 count 的 SRANDMEMBER
     * 返回单个成员（可能重复抽到同一个）；空集合返回 null——
     * 调用方判 null 走"无标签"分支。
     */
    public String randomTag(long lotId) {
        return redis.opsForSet().randomMember(tagPrefix + lotId);
    }

    /**
     * 【文章 27-5】随机抽 count 个不重复标签（SRANDMEMBER key count）。
     * 正数 count：不放回抽样，至多返回集合基数个；
     * 负数 count：放回抽样，可能重复（本方法只用正数语义）。
     * ★Spring API 陷阱（镜像测试实测抓出）：randomMembers(key, count)
     * 底层发的是 SRANDMEMBER key -count（负数→放回抽样可重复），
     * 与直觉相反；不重复抽样必须用 distinctRandomMembers(key, count)
     * （正数→不放回）。"猜你想搜"两个标签位抽到同一个是体验缺陷。
     * distinctRandomMembers 返回 Set（去重语义的天然形态），包一层
     * ArrayList 保持本服务 List 出参契约（随机序，调用方不依赖顺序）。
     */
    public List<String> randomTags(long lotId, int count) {
        return new ArrayList<>(redis.opsForSet().distinctRandomMembers(tagPrefix + lotId, count));
    }

    /**
     * 【文章 27-5】随机弹出一个标签（SPOP）。
     * 与 SRANDMEMBER 的本质区别：SPOP 是"抽样并删除"（破坏性），
     * 用于"标签抽奖池抽走即少一个"的场景；空集合返回 null。
     * 单线程原子保证并发 SPOP 不会两人抽到同一成员。
     */
    public String popTag(long lotId) {
        return redis.opsForSet().pop(tagPrefix + lotId);
    }

    /**
     * 【文章 27-5】原生通道统一入口：取原生 LettuceConnection 三参 execute。
     * 显式 CommandOutput 绕过 TypeHints（陷阱详见 Redis60Demo 类头第四问）；
     * getDelegate() 剥掉 StringRedisTemplate 的装饰器/代理壳。
     */
    private Object nativeExecute(String command, CommandOutput<byte[], byte[], ?> output, byte[]... args) {
        return redis.execute((RedisCallback<Object>) connection ->
                ((LettuceConnection) ((DecoratedRedisConnection) connection).getDelegate())
                        .execute(command, output, args));
    }

    /** 【文章 27-5】UTF-8 字节化：原生通道参数统一编码 */
    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }
}