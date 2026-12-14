package com.example.gavel.controller;

import com.example.gavel.common.Result;
import com.example.gavel.scenario.UvService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * 【文章 27-2】UV 统计控制器：HyperLogLog 独立访客的 HTTP 入口。
 *
 * <p>四问框架：
 * <ol>
 *   <li><b>解决什么问题</b>：拍卖页"今日独立访客 N 人"运营指标——
 *       访客上报（去重计数）、当日 UV、多日窗口合并 UV 三个端点。
 *       同一访客刷十次只算一个 UV。</li>
 *   <li><b>不用会怎样</b>：Set 存全量 visitorId 精确去重——千万
 *       访客 × 36 字节 UUID ≈ 360MB/天；DB COUNT(DISTINCT) 全表
 *       扫描。HLL 固定 12KB/天，误差 0.81%（运营指标完全够用）。</li>
 *   <li><b>替代方案（只列同等或更优）</b>：ClickHouse 等分析库在
 *       "多维 UV 分析（按渠道/地域/时段下钻）"上更优——精确 +
 *       任意维度聚合；需要精确去重且量小时 Set 更优（零误差）。
 *       HLL 定位：单维海量基数的近似统计，12KB 换 0.81% 误差。</li>
 *   <li><b>利用 Redis 什么性质 / 适用边界</b>：HLL 是概率基数
 *       算法——16384 个桶记录"哈希前导零最大秩"，PFADD 更新桶、
 *       PFCOUNT 调和平均估算基数、PFMERGE 按桶取最大秩合并
 *       （合并无损：同一访客在多天出现，窗口 UV 不重复计）。
 *       边界：★不能查明细（"谁访问过"无法回答）、不能删单个
 *       访客；0.81% 是标准误差（真实值 ±1% 波动属正常，测试
 *       断言用容差不用精确相等）。</li>
 * </ol>
 */
@RestController
@RequestMapping("/api/uv")
public class UvController {

    /** UV 服务：HLL 上报/计数/合并 */
    private final UvService uvService;

    /** 【文章 27-2】构造器注入 */
    public UvController(UvService uvService) {
        this.uvService = uvService;
    }

    /**
     * 【文章 27-2】访客上报：POST /api/uv/visit?visitorId=&day=。
     * PFADD 当日键——返回 true=基数估计发生变化（新访客），
     * false=已见过（HLL 判重是概率性的，false 不保证绝对见过，
     * 注释留痕）。day 缺省今天（yyyy-MM-dd）；visitorId 前端
     * 埋点生成（登录 userId 或设备指纹）。
     */
    @PostMapping("/visit")
    public Result<Boolean> recordVisit(@RequestParam String visitorId,
                                       @RequestParam(required = false) String day) {
        LocalDate target = day == null || day.isBlank() ? LocalDate.now() : LocalDate.parse(day);
        return Result.success(uvService.recordVisit(target, visitorId));
    }

    /**
     * 【文章 27-2】当日 UV：GET /api/uv/daily?day=。
     * PFCOUNT 单键 O(1)——12KB 读回估算基数；day 缺省今天。
     */
    @GetMapping("/daily")
    public Result<Long> dailyUv(@RequestParam(required = false) String day) {
        LocalDate target = day == null || day.isBlank() ? LocalDate.now() : LocalDate.parse(day);
        return Result.success(uvService.dailyUv(target));
    }

    /**
     * 【文章 27-2】窗口合并 UV：GET /api/uv/merged?window=&days=。
     * days 逗号分隔 yyyy-MM-dd 列表（如 "2027-03-01,2027-03-02"）；
     * PFMERGE 到窗口键再 PFCOUNT——跨天去重的窗口独立访客
     * （"本周 UV"≠每日 UV 之和，同一访客多天只算一次）。
     * window 是窗口键名（测试注入命名空间内，防覆盖他人窗口）。
     */
    @GetMapping("/merged")
    public Result<Long> mergedUv(@RequestParam String window, @RequestParam String days) {
        List<LocalDate> targets = new ArrayList<>();
        for (String day : days.split(",")) {
            if (!day.isBlank()) {
                targets.add(LocalDate.parse(day.trim()));
            }
        }
        return Result.success(uvService.mergedUv(window, targets));
    }
}