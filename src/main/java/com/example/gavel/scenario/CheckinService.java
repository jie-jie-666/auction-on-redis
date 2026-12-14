package com.example.gavel.scenario;

import com.example.gavel.common.RedisKeyConstants;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;

/**
 * 【文章 27-2】每日签到服务（Bitmap 结构）：竞买人活跃度的位压缩存储。
 *
 * <p>四问框架：
 * <ol>
 *   <li><b>解决什么问题</b>：记录"某用户某天是否签到"，支撑连续签到奖励
 *       （连签 7 天送号牌加价券）、月度活跃报表。数据形态是布尔矩阵：
 *       用户 × 日期 → 0/1，天然适合位图。</li>
 *   <li><b>不用会怎样</b>：落 MySQL 签到表，一人一年 365 行，百万用户
 *       3.65 亿行/年，"连续签到天数"要按日期倒序逐行查或写窗口函数；
 *       而 Bitmap 一人一月只占 4 字节（31 位），百万用户一月 4MB，
 *       连续签到是几次 GETBIT 的位探测，成本差几个数量级。</li>
 *   <li><b>替代方案（只列同等或更优）</b>：MySQL 签到表在"精确审计 +
 *       复杂报表（按渠道/地域分组统计）"上更优，是签到事实源；
 *       Redis Bitmap 承担在线高频读写（签到按钮、连签徽标）。
 *       Set（SADD 日期字符串）也能判存，但一个日期成员至少十几字节，
 *       位图一位只差 1 bit——纯布尔场景 Bitmap 内存最优，没有更优替代。</li>
 *   <li><b>利用 Redis 什么性质 / 适用边界</b>：Bitmap 不是独立类型，
 *       是 String 的位操作视图——底层 SDS 字节数组，SETBIT offset 把
 *       第 offset 位置 1，O(1)；offset 超出当前长度自动零扩展
 *       （最大 2^32 位 = 512MB/键）。BITCOUNT 按字节查表统计 1 的个数
 *       （SWAR 并行位计数），O(N) 但 N 是字节数（月图 4 字节），极快。
 *       单线程原子：SETBIT 返回"该位的旧值"，签到幂等判断一条命令完成，
 *       并发重复点击不会重复计奖。边界：位图只存 0/1，签到时刻/渠道等
 *       属性要另落库；跨月连续性要读相邻两个月的键拼接。</li>
 * </ol>
 *
 * <p>键设计：CHECKIN + userId + ":" + yyyyMM → 当月位图，
 * offset = day - 1（1 号在第 0 位）。按月分键而非全年一键：
 * 单键最大 31 位，BITCOUNT/清理都按月粒度，冷热分离自然。
 *
 * <p>键名前缀可注入：生产构造器固定引用冻结常量；测试构造器注入
 * TEST_PREFIX 命名空间，配合 TestKeyCleanup 定向清场。
 */
@Service
public class CheckinService {

    /** 月份键后缀格式：yyyyMM（如 202706），DateTimeFormatter 线程安全可共享 */
    private static final DateTimeFormatter MONTH_FMT = DateTimeFormatter.ofPattern("yyyyMM");

    /** 字符串模板：Bitmap 命令（SETBIT/GETBIT/BITCOUNT）都挂在 String 命令族 */
    private final StringRedisTemplate redis;

    /** 签到键前缀：生产 = RedisKeyConstants.CHECKIN（gavel:checkin:） */
    private final String checkinPrefix;

    /** 【文章 27-2】生产构造器：键前缀委托冻结常量，单一来源 */
    @Autowired
    public CheckinService(StringRedisTemplate redis) {
        this(redis, RedisKeyConstants.CHECKIN);
    }

    /** 【文章 27-2】全参构造器：测试注入 TEST_PREFIX 命名空间 */
    public CheckinService(StringRedisTemplate redis, String checkinPrefix) {
        this.redis = redis;
        this.checkinPrefix = checkinPrefix;
    }

    /**
     * 【文章 27-2】签到（SETBIT key day-1 1）。
     * 语法：opsForValue().setBit(key, offset, true) 即 SETBIT——
     * 返回该位的<b>旧值</b>：true=今天已签过（幂等命中），false=首次签到。
     * 业务：首次签到才发奖励，重复点击不重复计奖——旧值判断一条命令
     * 原子完成，无需"先 GETBIT 再 SETBIT"两步（两步之间并发会双发奖）。
     * offset = dayOfMonth - 1：1 号对应第 0 位，31 号对应第 30 位。
     */
    public boolean checkin(long userId, LocalDate date) {
        Boolean previous = redis.opsForValue().setBit(
                monthKey(userId, date), date.getDayOfMonth() - 1L, true);
        return !Boolean.TRUE.equals(previous);
    }

    /**
     * 【文章 27-2】某天是否已签到（GETBIT）。
     * O(1) 位探测；键不存在/位未设置都返回 0——"未签到"与"键还没建"
     * 业务语义相同，统一 false，调用方无需区分。
     */
    public boolean isCheckedIn(long userId, LocalDate date) {
        Boolean bit = redis.opsForValue().getBit(
                monthKey(userId, date), date.getDayOfMonth() - 1L);
        return Boolean.TRUE.equals(bit);
    }

    /**
     * 【文章 27-2】当月签到总天数（BITCOUNT key）。
     * 语法：execute + stringCommands().bitCount(keyBytes)——
     * BITCOUNT 统计整个字符串里 1 位的个数，服务端按字节查表累加，
     * 月图至多 4 字节，微秒级。返回 Long，键不存在回 0。
     * 业务：个人中心"本月已签 N 天"进度条。
     */
    public long monthlyCount(long userId, YearMonth month) {
        String key = checkinPrefix + userId + ":" + month.format(MONTH_FMT);
        Long count = redis.execute((RedisCallback<Long>) connection ->
                connection.stringCommands().bitCount(key.getBytes(StandardCharsets.UTF_8)));
        return count == null ? 0 : count;
    }

    /**
     * 【文章 27-2】连续签到天数（从今天/昨天向前逐位探测）。
     * 业务规则：今天已签 → 从今天往前数；今天未签 → 从昨天往前数
     * （连签在当天结束前仍"存活"，今天补签即可延续；昨天也断则归零）。
     * 跨月拼接：探测日期逐日 minusDays(1)，键随日期所在月自动切换——
     * 6 月 1 日的前一天落到 5 月键的第 30 位，月图分键不影响连续性。
     * 成本：连签 N 天 = N 次 GETBIT（每次 O(1) 一次 RTT）；
     * 生产若连签可达数百天，可改 BITFIELD 一次取整月位段再客户端数尾随 1，
     * 本场景连签奖励上限 30 天，逐位探测足够且语义直白。
     * 防御上限 366：脏数据/时钟异常不至于让循环失控。
     */
    public int streak(long userId, LocalDate today) {
        LocalDate cursor = isCheckedIn(userId, today) ? today : today.minusDays(1);
        int streak = 0;
        while (streak < 366 && isCheckedIn(userId, cursor)) {
            streak++;
            cursor = cursor.minusDays(1);
        }
        return streak;
    }

    /**
     * 【文章 27-2】月图键拼装：CHECKIN + userId + ":" + yyyyMM。
     * 与冻结常量注释的键形（CHECKIN+userId:yyyyMM）严格一致；
     * 冒号分层让 SCAN gavel:checkin:* 可按用户/按月审计清理。
     */
    private String monthKey(long userId, LocalDate date) {
        return checkinPrefix + userId + ":" + YearMonth.from(date).format(MONTH_FMT);
    }
}