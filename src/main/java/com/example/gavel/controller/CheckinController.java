package com.example.gavel.controller;

import com.example.gavel.common.Result;
import com.example.gavel.scenario.CheckinService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.time.YearMonth;

/**
 * 【文章 27-2】签到控制器：Bitmap 每日签到的 HTTP 入口。
 *
 * <p>四问框架：
 * <ol>
 *   <li><b>解决什么问题</b>：竞买人每日签到（积分/活跃运营）——
 *       签到写入、当日是否已签、当月签到数、连续签到天数四个
 *       端点，底层全是 CheckinService 的位操作。</li>
 *   <li><b>不用会怎样</b>：签到落 MySQL 一行一签——百万用户
 *       每月三千万行，"连续签到"要窗口函数递归查询；Bitmap
 *       一人一月 31 位（4 字节），百万用户月存储 4MB。</li>
 *   <li><b>替代方案（只列同等或更优）</b>：需要"签到明细审计
 *       （几点几分签的）"时 DB 流水表更优——Bitmap 只有 0/1
 *       没有时刻信息；本平台签到只关心"签没签"，Bitmap 靶心。</li>
 *   <li><b>利用 Redis 什么性质 / 适用边界</b>：Bitmap 是 String
 *       （SDS）的位视图——SETBIT 返回旧值（0=首次签到，原子
 *       判重无需先 GETBIT）；BITCOUNT 按字节并行 popcount 数 1；
 *       连续天数逐位 GETBIT 探测（跨月自动切键）。边界：
 *       userId 显式传参是演示口径（生产从 M4 登录上下文取）；
 *       日期参数缺省今天（服务端时钟为准，客户端日期可伪造）。</li>
 * </ol>
 */
@RestController
@RequestMapping("/api/checkin")
public class CheckinController {

    /** 签到服务：Bitmap 位操作四件套 */
    private final CheckinService checkinService;

    /** 【文章 27-2】构造器注入 */
    public CheckinController(CheckinService checkinService) {
        this.checkinService = checkinService;
    }

    /**
     * 【文章 27-2】签到：POST /api/checkin/{userId}。
     * SETBIT 当月键 day-1 位——返回 true=今日首次签到（旧值 0），
     * false=重复签到（旧值 1，幂等不报错）。日期取服务端今天。
     */
    @PostMapping("/{userId}")
    public Result<Boolean> checkin(@PathVariable long userId) {
        return Result.success(checkinService.checkin(userId, LocalDate.now()));
    }

    /**
     * 【文章 27-2】今日是否已签：GET /api/checkin/{userId}/today。
     * GETBIT 单点 O(1)——签到按钮态判定。
     */
    @GetMapping("/{userId}/today")
    public Result<Boolean> isCheckedInToday(@PathVariable long userId) {
        return Result.success(checkinService.isCheckedIn(userId, LocalDate.now()));
    }

    /**
     * 【文章 27-2】当月签到数：GET /api/checkin/{userId}/monthly?month=yyyy-MM。
     * BITCOUNT 整键数 1；month 缺省当月（YearMonth.parse 解析
     * ISO yyyy-MM，格式非法抛 DateTimeParseException 由全局
     * 异常处理器统一回 400 口径）。
     */
    @GetMapping("/{userId}/monthly")
    public Result<Long> monthlyCount(@PathVariable long userId,
                                     @RequestParam(required = false) String month) {
        YearMonth target = month == null || month.isBlank()
                ? YearMonth.now() : YearMonth.parse(month);
        return Result.success(checkinService.monthlyCount(userId, target));
    }

    /**
     * 【文章 27-2】连续签到天数：GET /api/checkin/{userId}/streak。
     * 从今天（未签则从昨天）向前逐位探测，断签即停——
     * 运营"连签 7 天送礼"的判定数据源。
     */
    @GetMapping("/{userId}/streak")
    public Result<Integer> streak(@PathVariable long userId) {
        return Result.success(checkinService.streak(userId, LocalDate.now()));
    }
}