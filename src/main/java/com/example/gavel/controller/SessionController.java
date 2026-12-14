package com.example.gavel.controller;

import com.example.gavel.common.Result;
import com.example.gavel.scenario.SessionIndexService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 【文章 27-3】场次索引控制器：SESSION_INDEX List 读端的 HTTP 入口。
 *
 * <p>四问框架：
 * <ol>
 *   <li><b>解决什么问题</b>：场次详情页"本场拍品清单/分页浏览"——
 *       SESSION_INDEX + sessionId 的 List（M1 预热写入的拍品 id
 *       序列）经本控制器读出。场次页高频访问，索引在 Redis
 *       零 DB 往返。</li>
 *   <li><b>不用会怎样</b>：每次场次页查 lot 表 WHERE session_id——
 *       高频读压库；或前端缓存清单——开场后拍品状态变化无从
 *       感知（本索引只存 id，详情/状态走 M1 缓存各自新鲜度）。</li>
 *   <li><b>替代方案（只列同等或更优）</b>：Set 在"无序去重集合"
 *       上更简——但场次拍品有展示顺序（图录号次序），List 保序
 *       是刚需；DB 分页在"超大规模+复杂过滤"上更优，本场次
 *       几十件拍品 List 足够。</li>
 *   <li><b>利用 Redis 什么性质 / 适用边界</b>：List quicklist
 *       （listpack 节点链）LRANGE 按偏移切片 O(S+N)——分页
 *       直接映射 offset=(page-1)*size；LLEN O(1) 拿总数。
 *       边界：★本控制器只读+不裁剪——索引写入归 M1 预热，
 *       trimTo 是运维操作不暴露 HTTP（防误清索引）；读端
 *       键不存在返回空列表（预热前访问是正常分支）。</li>
 * </ol>
 */
@RestController
@RequestMapping("/api/sessions")
public class SessionController {

    /** 场次索引读端：List 全量/计数/分页 */
    private final SessionIndexService sessionIndexService;

    /** 【文章 27-3】构造器注入 */
    public SessionController(SessionIndexService sessionIndexService) {
        this.sessionIndexService = sessionIndexService;
    }

    /**
     * 【文章 27-3】本场拍品 id 全量：GET /api/sessions/{sessionId}/lots。
     * LRANGE 0 -1 整表（图录次序）；未预热返回空列表。
     */
    @GetMapping("/{sessionId}/lots")
    public Result<List<String>> lotIds(@PathVariable long sessionId) {
        return Result.success(sessionIndexService.lotIds(sessionId));
    }

    /**
     * 【文章 27-3】本场拍品数：GET /api/sessions/{sessionId}/lots/count。
     * LLEN O(1)——场次页"共 N 件拍品"徽标。
     */
    @GetMapping("/{sessionId}/lots/count")
    public Result<Long> lotCount(@PathVariable long sessionId) {
        return Result.success(sessionIndexService.lotCount(sessionId));
    }

    /**
     * 【文章 27-3】本场拍品分页：GET /api/sessions/{sessionId}/lots/page。
     * HTTP 口径 page 1 起（人类习惯），服务层 lotIdPage 是 0 起——
     * 控制器换算 page-1（防御非法页码夹到 0），size 默认 10。
     * LRANGE 闭区间切片，越界页返回空列表（正常分支不报错）。
     */
    @GetMapping("/{sessionId}/lots/page")
    public Result<List<String>> lotIdPage(@PathVariable long sessionId,
                                          @RequestParam(defaultValue = "1") int page,
                                          @RequestParam(defaultValue = "10") int size) {
        return Result.success(sessionIndexService.lotIdPage(sessionId, Math.max(page - 1, 0), size));
    }
}