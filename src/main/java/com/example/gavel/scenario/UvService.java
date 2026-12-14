package com.example.gavel.scenario;

import com.example.gavel.common.RedisKeyConstants;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * 【文章 27-2】独立访客统计服务（HyperLogLog 结构）：拍卖页日 UV 基数估算。
 *
 * <p>四问框架：
 * <ol>
 *   <li><b>解决什么问题</b>：运营看板要"今天多少人看过拍卖页"（UV，
 *       同一人刷 100 次只算 1），以及"春拍周累计 UV"（多日去重合并）。
 *       核心诉求是<b>去重基数统计</b>，不是精确名单。</li>
 *   <li><b>不用会怎样</b>：精确去重要把每个 userId 存进 Set——百万日活
 *       的 Set 占几十 MB，跨天合并（SUNIONSTORE）更是大键操作阻塞服务端；
 *       落 MySQL COUNT(DISTINCT) 则每次看板刷新全表扫描。
 *       HLL 用固定 12KB 内存估算上亿基数，误差 0.81%，
 *       对"UV 趋势看板"这种看量级不看个位的场景完全够用。</li>
 *   <li><b>替代方案（只列同等或更优）</b>：ClickHouse 在分析规模上更优——
 *       UV 只是其多维分析（渠道/地域/时段切片）的一列，uniqExact/uniqHLL12
 *       原生支持且可与其他指标联查；生产级做法是访问日志进 ClickHouse，
 *       Redis HLL 承担"实时当日 UV 徽标"的秒级快路径。
 *       Set 在需要精确名单（"哪些用户来过"）时更优，但纯计数场景
 *       内存成本差三个数量级，HLL 是概率换空间的教科书案例。</li>
 *   <li><b>利用 Redis 什么性质 / 适用边界</b>：HLL 是概率基数算法——
 *       对每个元素哈希，观察哈希值前导零的最大长度，用"抛硬币连续
 *       正面次数"反推抛了多少次；16384 个桶（2^14）取调和平均压方差，
 *       标准误差 1.04/√16384 ≈ 0.81%。每键固定 12KB（稠密编码），
 *       稀疏编码（小基数）更省。PFADD/PFCOUNT O(1)，PFMERGE O(N)
 *       （N=源键数，每键 12KB 逐桶取最大值合并）——合并后仍是估算，
 *       误差不会随合并天数线性放大（桶取 max 的数学性质）。
 *       边界：不能查"某用户是否来过"（无 SISMEMBER 语义）、不能删元素、
 *       结果是估算值——对账/计费等精确场景禁用。</li>
 * </ol>
 *
 * <p>键设计：UV + yyyyMMdd → 当日 HLL；多日累计 = PFMERGE 到目标键
 * 再 PFCOUNT，源键不动（可反复合并不同窗口）。
 *
 * <p>键名前缀可注入：生产构造器固定引用冻结常量；测试构造器注入
 * TEST_PREFIX 命名空间，配合 TestKeyCleanup 定向清场。
 */
@Service
public class UvService {

    /** 日键后缀格式：yyyyMMdd（如 20270601），与冻结常量注释键形一致 */
    private static final DateTimeFormatter DAY_FMT = DateTimeFormatter.ofPattern("yyyyMMdd");

    /** 字符串模板：HLL 命令（PFADD/PFCOUNT/PFMERGE）挂在模板 opsForHyperLogLog */
    private final StringRedisTemplate redis;

    /** UV 键前缀：生产 = RedisKeyConstants.UV（gavel:uv:） */
    private final String uvPrefix;

    /** 【文章 27-2】生产构造器：键前缀委托冻结常量，单一来源 */
    @Autowired
    public UvService(StringRedisTemplate redis) {
        this(redis, RedisKeyConstants.UV);
    }

    /** 【文章 27-2】全参构造器：测试注入 TEST_PREFIX 命名空间 */
    public UvService(StringRedisTemplate redis, String uvPrefix) {
        this.redis = redis;
        this.uvPrefix = uvPrefix;
    }

    /**
     * 【文章 27-2】记录一次访问（PFADD key userId）。
     * 语法：opsForHyperLogLog().add(key, values...) 返回 Long——
     * 1=至少一个桶的寄存器被更新（基数估算值可能变了），0=全部桶不变
     * （同一 userId 重复访问大概率回 0，但注意：回 0 不严格等价"已见过"，
     * 哈希碰撞下新元素也可能不更新任何桶，这正是概率结构的语义）。
     * 业务：页面访问埋点调用，userId 未登录时前端传设备指纹，口径统一。
     */
    public boolean recordVisit(LocalDate day, String visitorId) {
        Long changed = redis.opsForHyperLogLog().add(dayKey(day), visitorId);
        return changed != null && changed > 0;
    }

    /**
     * 【文章 27-2】当日 UV 估算（PFCOUNT key）。
     * O(1)：读 16384 个桶算调和平均 + 偏差修正，服务端一次完成。
     * 键不存在返回 0（还没人访问是正常分支）。
     * 注释纪律：返回值是 ±0.81% 标准误差的估算，展示层应标注"约"。
     */
    public long dailyUv(LocalDate day) {
        Long count = redis.opsForHyperLogLog().size(dayKey(day));
        return count == null ? 0 : count;
    }

    /**
     * 【文章 27-2】多日合并去重 UV（PFMERGE dest src... + PFCOUNT dest）。
     * 业务："春拍周累计独立访客"——把 7 天的日键合并成一个窗口键再计数，
     * 跨天重复访问自动去重（同一 userId 在多天出现，合并后只算 1）。
     * 语法：opsForHyperLogLog().union(destKey, sourceKeys...) 即 PFMERGE，
     * 逐桶取最大值写目标键，源键只读不动；随后 size(destKey) 即 PFCOUNT。
     * 目标键也落在本前缀下（window: 子命名空间），测试清理一并扫到。
     * 返回合并后的估算基数。
     * 边界：空日期列表直接回 0——Lettuce 客户端对空源键数组抛
     * IllegalArgumentException（PFMERGE 至少要一个源键），而"空窗口"
     * 业务上是正常分支（前端传空 days），不该炸 500；也不建空目标键
     * 留残留。守卫必须在服务层：控制器过滤空白后可能传空列表下来。
     */
    public long mergedUv(String windowName, List<LocalDate> days) {
        if (days == null || days.isEmpty()) {
            return 0;
        }
        String destKey = uvPrefix + "window:" + windowName;
        String[] sourceKeys = days.stream().map(this::dayKey).toArray(String[]::new);
        redis.opsForHyperLogLog().union(destKey, sourceKeys);
        Long count = redis.opsForHyperLogLog().size(destKey);
        return count == null ? 0 : count;
    }

    /**
     * 【文章 27-2】日键拼装：UV + yyyyMMdd。
     * 按天分键让"当日实时 UV"与"历史归档"天然分离，
     * 过期策略可对历史日键设 TTL 自动回收（本服务不主动设 TTL，
     * 归档/清理由运维策略统一决定，避免业务代码与运维策略互相覆盖）。
     */
    private String dayKey(LocalDate day) {
        return uvPrefix + day.format(DAY_FMT);
    }
}