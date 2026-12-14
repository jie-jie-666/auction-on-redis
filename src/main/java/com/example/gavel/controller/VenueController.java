package com.example.gavel.controller;

import com.example.gavel.common.Result;
import com.example.gavel.scenario.NearbyVenue;
import com.example.gavel.scenario.VenueService;
import org.springframework.data.geo.Point;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 【文章 27-7】附近场馆控制器：GEO 空间检索的 HTTP 入口。
 *
 * <p>四问框架：
 * <ol>
 *   <li><b>解决什么问题</b>："离我最近的预展场馆"——地图页按
 *       用户坐标找附近场馆（距离升序 + 公里数展示）、两场馆
 *       距离、geohash/坐标反查。GEO 预热把 DB 场馆坐标灌进
 *       Redis，检索零 DB 往返。</li>
 *   <li><b>不用会怎样</b>：DB 全表拉坐标回应用层算 Haversine——
 *       每次请求全表扫描 + N 次三角函数；或 MySQL 空间索引
 *       （ST_Distance_Sphere）——可行但每次查库，高频"附近"
 *       请求压库。</li>
 *   <li><b>替代方案（只列同等或更优）</b>：PostGIS 在复杂空间
 *       查询（多边形围栏/路径规划/空间连接）上更优——专业 GIS
 *       引擎；本平台"圆半径找最近 N 个"是 GEO 靶心，零新增组件。</li>
 *   <li><b>利用 Redis 什么性质 / 适用边界</b>：GEO 底层就是 ZSet——
 *       经纬度交织成 52 位 geohash 整数作 score，"附近"= score
 *       区间检索（geohash 前缀相同即地理相邻），skiplist O(logN)。
 *       ★GEOADD 经度在前纬度在后（x=lon, y=lat，反了坐标落到
 *       地球另一端）。双路线端点：GEORADIUS（3.2 基线，内嵌
 *       5.0 可跑）与 GEOSEARCH（6.2 新语法，低版本 unknown
 *       command——守卫在镜像测试，云端补测）。边界：GEO 假设
 *       地球为标准球体（赤道半径），极地/跨 180° 经线误差略增，
 *       城市级"附近"场景无感。</li>
 * </ol>
 */
@RestController
@RequestMapping("/api/venues")
public class VenueController {

    /** GEO 服务：预热/双路线附近检索/距离/geohash/坐标 */
    private final VenueService venueService;

    /** 【文章 27-7】构造器注入 */
    public VenueController(VenueService venueService) {
        this.venueService = venueService;
    }

    /**
     * 【文章 27-7】GEO 预热：POST /api/venues/warmup。
     * DB 全量场馆逐条 GEOADD（经度在前！）——返回预热条数。
     * 幂等：重复预热同 member 覆盖坐标（ZADD 语义），不产生
     * 重复成员。开场前/场馆变更后调用。
     */
    @PostMapping("/warmup")
    public Result<Long> warmUp() {
        return Result.success(venueService.warmUp());
    }

    /**
     * 【文章 27-7】附近场馆（基线路线）：GET /api/venues/nearby。
     * GEORADIUS（3.2+，内嵌 5.0 可跑）：圆心 lon/lat 半径 km，
     * 距离升序取前 limit，WITHDIST 带公里数，DB 补全名称地址。
     * 参数：lon 经度 / lat 纬度 / km 半径（默认 10）/ limit（默认 5）。
     */
    @GetMapping("/nearby")
    public Result<List<NearbyVenue>> nearby(@RequestParam double lon, @RequestParam double lat,
                                            @RequestParam(defaultValue = "10") double km,
                                            @RequestParam(defaultValue = "5") int limit) {
        return Result.success(venueService.nearbyViaRadius(lon, lat, km, limit));
    }

    /**
     * 【文章 27-7】附近场馆（新语法路线）：GET /api/venues/nearby/search。
     * GEOSEARCH FROMLONLAT ... BYRADIUS ... ASC（6.2+）：与
     * GEORADIUS 同语义的新命令（6.2 起 GEORADIUS 标记 deprecated，
     * GEOSEARCH 支持 BYBOX 矩形/FROMMEMBER 以成员为圆心等扩展）。
     * ★内嵌 5.0 上本端点报 unknown command——版本差异的活教材，
     * 镜像测试 @RequiresRedisVersion("6.2") 守卫，云端补测。
     */
    @GetMapping("/nearby/search")
    public Result<List<NearbyVenue>> nearbyViaSearch(@RequestParam double lon, @RequestParam double lat,
                                                     @RequestParam(defaultValue = "10") double km,
                                                     @RequestParam(defaultValue = "5") int limit) {
        return Result.success(venueService.nearbyViaSearch(lon, lat, km, limit));
    }

    /**
     * 【文章 27-7】两场馆距离：GET /api/venues/distance?a=&b=。
     * GEODIST key m1 m2 km——服务端 Haversine 球面距离。
     * 任一成员不存在返回 null data（Optional 空是正常分支）。
     */
    @GetMapping("/distance")
    public Result<Double> distance(@RequestParam long a, @RequestParam long b) {
        return Result.success(venueService.distanceKm(a, b).orElse(null));
    }

    /**
     * 【文章 27-7】geohash 反查：GET /api/venues/{venueId}/geohash。
     * GEOHASH 返回 11 字符标准 geohash 文本（52 位分的 Base32
     * 编码）——可拼进分享 URL 在外部地图定位。不存在返回 null。
     */
    @GetMapping("/{venueId}/geohash")
    public Result<String> geohash(@PathVariable long venueId) {
        return Result.success(venueService.geohashOf(venueId).orElse(null));
    }

    /**
     * 【文章 27-7】坐标反查：GET /api/venues/{venueId}/position。
     * GEOPOS 返回 Point（x=经度, y=纬度）——转 {lon, lat} 明确
     * 语义的 Map 出参（Point 直接序列化是 {x,y}，前端易误解）。
     * 不存在返回 null data。
     */
    @GetMapping("/{venueId}/position")
    public Result<Map<String, Double>> position(@PathVariable long venueId) {
        Point point = venueService.positionOf(venueId).orElse(null);
        if (point == null) {
            return Result.success(null);
        }
        Map<String, Double> data = new LinkedHashMap<>();
        data.put("lon", point.getX());
        data.put("lat", point.getY());
        return Result.success(data);
    }
}