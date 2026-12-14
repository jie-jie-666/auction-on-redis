package com.example.gavel.controller;

import com.example.gavel.common.Result;
import com.example.gavel.scenario.WatchlistService;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;
import java.util.Set;

/**
 * 【文章 27-4】关注清单控制器：Hash 关注关系 + 离线合并的 HTTP 入口。
 *
 * <p>四问框架：
 * <ol>
 *   <li><b>解决什么问题</b>：竞买人"关注拍品"的增删查 + 未登录
 *       离线关注、登录后合并——WatchlistService 的 Hash 主存储
 *       （field=lotId、value=关注时间）与 Set 镜像（O(1) 判存在）
 *       经本控制器暴露给前端。</li>
 *   <li><b>不用会怎样</b>：关注关系落 MySQL——高频"是否已关注"
 *       判定每次 DB 往返；离线关注用 localStorage——换设备即丢，
 *       登录合并无从谈起。</li>
 *   <li><b>替代方案（只列同等或更优）</b>：Set 单结构在"只判存在"
 *       场景更简（本平台要关注时间戳故 Hash+Set 双结构）；
 *       关系型 DB 在"复杂关系查询（关注了我的人）"上更优——
 *       关注清单是单向简单关系，Redis 靶心。</li>
 *   <li><b>利用 Redis 什么性质 / 适用边界</b>：Hash 小数据 listpack
 *       紧凑内存，HSETNX 合并幂等（已有关注不覆盖时间戳）；
 *       Set 镜像 SISMEMBER O(1)。边界：userId 显式传参是演示
 *       口径——生产从 M4 登录上下文取，防越权操作他人清单
 *       （注释留接缝）；离线 tempId 由前端生成（UUID），
 *       合并后临时键 DEL 不留残留。</li>
 * </ol>
 */
@RestController
@RequestMapping("/api/watchlist")
public class WatchlistController {

    /** 关注清单服务：Hash 主存储 + Set 镜像 + 离线合并 */
    private final WatchlistService watchlistService;

    /** 【文章 27-4】构造器注入：单依赖单构造器自动装配 */
    public WatchlistController(WatchlistService watchlistService) {
        this.watchlistService = watchlistService;
    }

    /**
     * 【文章 27-4】关注：POST /api/watchlist/{userId}/{lotId}。
     * HSET 写关注时间 + SADD 镜像（服务层 Lua/双写编排），
     * 重复关注幂等（刷新时间戳）。只回报成败（Result.success()）。
     */
    @PostMapping("/{userId}/{lotId}")
    public Result<Void> watch(@PathVariable long userId, @PathVariable long lotId) {
        watchlistService.watch(userId, lotId);
        return Result.success();
    }

    /**
     * 【文章 27-4】取消关注：DELETE /api/watchlist/{userId}/{lotId}。
     * HDEL + SREM 双删；返回是否真的删掉（本未关注 false——
     * 幂等语义，前端按 false 提示"未关注过"）。
     */
    @DeleteMapping("/{userId}/{lotId}")
    public Result<Boolean> unwatch(@PathVariable long userId, @PathVariable long lotId) {
        return Result.success(watchlistService.unwatch(userId, lotId));
    }

    /**
     * 【文章 27-4】我的关注清单：GET /api/watchlist/{userId}。
     * HKEYS 全量 field（lotId 文本集合）——清单页数据源。
     * 空清单返回空集合（正常分支，键不存在 HKEYS 回空）。
     */
    @GetMapping("/{userId}")
    public Result<Set<String>> watchedLotIds(@PathVariable long userId) {
        return Result.success(watchlistService.watchedLotIds(userId));
    }

    /**
     * 【文章 27-4】是否已关注：GET /api/watchlist/{userId}/contains/{lotId}。
     * Set 镜像 SISMEMBER O(1)——详情页"关注"按钮态的高频判定。
     */
    @GetMapping("/{userId}/contains/{lotId}")
    public Result<Boolean> isWatching(@PathVariable long userId, @PathVariable long lotId) {
        return Result.success(watchlistService.isWatching(userId, lotId));
    }

    /**
     * 【文章 27-4】关注时间：GET /api/watchlist/{userId}/watched-at/{lotId}。
     * HGET 单字段（关注时间戳文本）；未关注返回 null data
     * （Optional 空是正常分支，前端显示"未关注"）。
     */
    @GetMapping("/{userId}/watched-at/{lotId}")
    public Result<LocalDateTime> watchedAt(@PathVariable long userId, @PathVariable long lotId) {
        return Result.success(watchlistService.watchedAt(userId, lotId).orElse(null));
    }

    /**
     * 【文章 27-4】离线关注：POST /api/watchlist/offline/{tempId}/{lotId}。
     * 未登录游客用前端生成的 tempId 暂存关注（临时 Hash，
     * TTL 7 天自动清理——服务端兜底防僵尸键）。
     */
    @PostMapping("/offline/{tempId}/{lotId}")
    public Result<Void> watchOffline(@PathVariable String tempId, @PathVariable long lotId) {
        watchlistService.watchOffline(tempId, lotId);
        return Result.success();
    }

    /**
     * 【文章 27-4】登录合并：POST /api/watchlist/merge?userId=&tempId=。
     * 离线清单逐条 HSETNX 进正式清单（已有关注不覆盖时间戳——
     * 正式关注时间优先）+ DEL 临时键。返回合并条数（前端提示
     * "已同步 N 件离线关注"）。
     */
    @PostMapping("/merge")
    public Result<Integer> mergeOnLogin(@RequestParam long userId, @RequestParam String tempId) {
        return Result.success(watchlistService.mergeOnLogin(userId, tempId));
    }
}