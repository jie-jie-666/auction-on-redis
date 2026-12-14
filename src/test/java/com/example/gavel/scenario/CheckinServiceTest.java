package com.example.gavel.scenario;

import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.TestKeyCleanup;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.LocalDate;
import java.time.YearMonth;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【文章 27-2】CheckinService 镜像测试：Bitmap 签到（幂等/月计数/跨月连签）。
 *
 * <p>验证什么：
 * <ol>
 *   <li>SETBIT 返回旧值 → 首次签到 true、重复签到 false（一条命令完成幂等判断，
 *       并发重复点击不会双发奖励）；</li>
 *   <li>offset = day-1 的位映射（31 号在第 30 位），月键形如 prefix+userId:yyyyMM；</li>
 *   <li>BITCOUNT 月度天数；GETBIT 未签/键不存在统一 false；</li>
 *   <li>连签跨月拼接：5 月 30/31 + 6 月 1/2 → 连签 4 天；</li>
 *   <li>今天未签时从昨天起算（当天补签仍可延续），昨天也断则归零。</li>
 * </ol>
 *
 * <p>为什么用固定日期而不是 LocalDate.now()：连签/跨月断言必须确定性可复现，
 * 依赖"今天"会让测试在月末/月初随机翻车。服务方法都显式收日期参数，
 * 正是为可测性留的接缝（控制器才用 now()）。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：Bitmap 签到全契约——SETBIT 返回旧值首次
 *       签到 true 重复 false（一条命令完成幂等判断，并发重复
 *       点击不会双发奖励）；offset=day-1 位映射与月键形
 *       prefix+userId:yyyyMM；BITCOUNT 月度天数/GETBIT 未签与
 *       键不存在统一 false；跨月连签拼接（5 月 30/31+6 月 1/2
 *       =4 天）；今天未签从昨天起算（当天补签仍可延续），
 *       昨天也断则归零。</li>
 *   <li><b>②怎么测</b>：真实 Redis+手动 new 服务注入 CLEANUP
 *       前缀（键命名空间实证）；固定日期显式传参（2027-06 等
 *       不用 now()）；StringRedisTemplate 直接 GETBIT 验证位真的
 *       落在第 30 位（不只信服务返回值）；每测试专属 userId
 *       隔离月位图；@AfterAll SCAN+UNLINK。</li>
 *   <li><b>③为什么可以这样测</b>：SETBIT 旧值返回是单线程原子
 *       命令确定性语义——幂等精确断言，无「先 GETBIT 再
 *       SETBIT」两步竞态；固定日期是确定性接缝（服务显式收
 *       日期参数、控制器才用 now()）——连签/跨月边界可复现，
 *       不在月末/月初随机翻车；位映射/月键形直读 Redis 事实
 *       验证，跨月拼接按日期逐日回探算法精确断言。</li>
 * </ul>
 */
class CheckinServiceTest extends AbstractEmbeddedRedisTest {

    /** 本类专属清场器 */
    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    /** 字符串模板：直接 GETBIT 验证位映射与键形 */
    private final StringRedisTemplate redis;

    /** 被测服务：签到键前缀落在测试命名空间 */
    private final CheckinService checkin;

    /** 签到键前缀 */
    private final String checkinPrefix;

    /** 【文章 27-2】构造器注入（测试构造器必须显式 @Autowired） */
    @Autowired
    CheckinServiceTest(StringRedisTemplate redis) {
        this.redis = redis;
        this.checkinPrefix = CLEANUP.keyPrefix() + "checkin:";
        this.checkin = new CheckinService(redis, checkinPrefix);
    }

    /**
     * 【文章 27-2】签到幂等：SETBIT 旧值即"是否已签"。
     * 业务：连签 7 天送加价券——发奖判据必须是"首次签到"，
     * 用户狂点按钮不能重复计奖。
     * 语法点：SETBIT key offset 1 返回该位旧值（0/1），单线程原子，
     * 无需"先 GETBIT 再 SETBIT"两步（两步之间并发会双发奖）。
     */
    @Test
    void checkinIsIdempotentViaPreviousBitValue() {
        long userId = 2001L;
        LocalDate day = LocalDate.of(2027, 6, 15);

        assertThat(checkin.checkin(userId, day)).isTrue();
        assertThat(checkin.checkin(userId, day)).isFalse();
        assertThat(checkin.isCheckedIn(userId, day)).isTrue();
        assertThat(checkin.isCheckedIn(userId, day.plusDays(1))).isFalse();
        // 键不存在时 GETBIT 回 0：未签到与键还没建业务语义相同
        assertThat(checkin.isCheckedIn(2999L, day)).isFalse();
    }

    /**
     * 【文章 27-2】位映射与月键形 + BITCOUNT 月计数。
     * 业务：个人中心"本月已签 N 天"进度条；月图一人一月至多 4 字节。
     * 语法点：offset=day-1（1 号第 0 位、31 号第 30 位）；
     * 键 = 前缀+userId+":"+yyyyMM，按月分键让冷热分离与清理按月粒度。
     * 直接 GETBIT 验证位真的落在第 30 位（不是只信服务返回值）。
     */
    @Test
    void bitOffsetAndMonthlyCount() {
        long userId = 2002L;
        checkin.checkin(userId, LocalDate.of(2027, 6, 1));
        checkin.checkin(userId, LocalDate.of(2027, 6, 2));
        checkin.checkin(userId, LocalDate.of(2027, 6, 30));

        assertThat(checkin.monthlyCount(userId, YearMonth.of(2027, 6))).isEqualTo(3L);
        assertThat(checkin.monthlyCount(userId, YearMonth.of(2027, 7))).isZero();
        String juneKey = checkinPrefix + userId + ":202706";
        assertThat(redis.hasKey(juneKey)).isTrue();
        assertThat(redis.opsForValue().getBit(juneKey, 0)).isTrue();
        assertThat(redis.opsForValue().getBit(juneKey, 29)).isTrue();
        assertThat(redis.opsForValue().getBit(juneKey, 30)).isFalse();
        // 31 号签到落在第 30 位（月末边界）
        checkin.checkin(userId, LocalDate.of(2027, 7, 31));
        assertThat(redis.opsForValue().getBit(checkinPrefix + userId + ":202707", 30)).isTrue();
    }

    /**
     * 【文章 27-2】跨月连签拼接。
     * 业务：连签奖励不能因为"月份切换"断掉——5 月 30/31 与 6 月 1/2
     * 是连续 4 天，月图分键只是存储切分，连续性按日期逐日回探。
     * 语法点：streak 从 today（已签）或 yesterday（今天未签）起逐日
     * minusDays(1)，键随日期所在月自动切换，每次 GETBIT O(1)。
     */
    @Test
    void streakSpansMonthBoundary() {
        long userId = 2003L;
        checkin.checkin(userId, LocalDate.of(2027, 5, 30));
        checkin.checkin(userId, LocalDate.of(2027, 5, 31));
        checkin.checkin(userId, LocalDate.of(2027, 6, 1));
        checkin.checkin(userId, LocalDate.of(2027, 6, 2));

        assertThat(checkin.streak(userId, LocalDate.of(2027, 6, 2))).isEqualTo(4);
        // 中间断一天：连签从断点后重新计
        assertThat(checkin.streak(userId, LocalDate.of(2027, 6, 4))).isZero();
    }

    /**
     * 【文章 27-2】今天未签的连签存活规则。
     * 业务：当天还没结束，用户今天补签即可延续连签——所以今天未签时
     * 从昨天起算；昨天也断则归零（不能把前天的连签算进来）。
     * 语法点：cursor 起点由 isCheckedIn(today) 决定，其余逐位探测不变。
     */
    @Test
    void streakStartsFromYesterdayWhenTodayNotCheckedIn() {
        long userId = 2004L;
        checkin.checkin(userId, LocalDate.of(2027, 6, 1));
        checkin.checkin(userId, LocalDate.of(2027, 6, 2));

        // 6 月 3 日未签：从 6 月 2 日往前数 = 2 天
        assertThat(checkin.streak(userId, LocalDate.of(2027, 6, 3))).isEqualTo(2);
        // 6 月 4 日：昨天（6 月 3 日）也断 → 归零
        assertThat(checkin.streak(userId, LocalDate.of(2027, 6, 4))).isZero();
        // 从未签到的用户：0（不是异常）
        assertThat(checkin.streak(2998L, LocalDate.of(2027, 6, 3))).isZero();
    }

    /** 【文章 27-16】类级清场：只删本类 runId 前缀键 */
    @AfterAll
    static void cleanupKeys() {
        CLEANUP.cleanup();
    }
}