package com.example.gavel.scenario;

import java.math.BigDecimal;

/**
 * 【文章 27-7】附近场馆检索结果条目：GEO 命中 + 数据库详情回查的联合投影。
 *
 * <p>业务作用：GEOSEARCH 只回 member（venueId）与距离，名称/地址在
 * MySQL venue 表——本类把两段数据拼成一条可渲染的结果。分离两层的原因：
 * GEO 集合是"坐标索引"，数据库是"资料事实源"，索引命中后回查补全
 * 是标准的"索引 + 回表"形态（与搜索引擎 docId→正排字段同理）。
 *
 * <p>形态决策：非 final POJO（无参构造 + getter/setter），与全平台
 * 实体形态纪律一致，将来可直接作为缓存载荷（NON_FINAL 类型指纹）。
 *
 * <p>语法机制：距离用 BigDecimal 承载——GEO 计算底层是 double，
 * 经 BigDecimal.valueOf(double) 转最短十进制表示（不暴露二进制尾数），
 * 展示层保留两位小数即"约 X.XX 公里"。GEO 距离本身有 ~0.5% 误差
 * （geohash 52 位整数坐标 + 球面近似），展示"约"字是诚实口径。
 */
public class NearbyVenue {

    /** 场馆主键：GEO 集合的 member，也是 venue 表回查键 */
    private Long venueId;

    /** 场馆名：venue 表回查补全（索引里没有名称） */
    private String name;

    /** 街道地址：人类找路信息，与机器算距离互补 */
    private String address;

    /** 距检索中心点的公里数：GEOSEARCH WITHDIST / GEORADIUS WITHDIST 回传 */
    private BigDecimal distanceKm;

    /** 【文章 27-7】无参构造：Jackson 反序列化入口（形态纪律统一保留） */
    public NearbyVenue() {
    }

    /** 【文章 27-7】装配构造器：检索命中 + 回查补全后一次给齐 */
    public NearbyVenue(Long venueId, String name, String address, BigDecimal distanceKm) {
        this.venueId = venueId;
        this.name = name;
        this.address = address;
        this.distanceKm = distanceKm;
    }

    /** 【文章 27-7】场馆主键访问器 */
    public Long getVenueId() {
        return venueId;
    }

    /** 【文章 27-7】场馆主键设置器 */
    public void setVenueId(Long venueId) {
        this.venueId = venueId;
    }

    /** 【文章 27-7】场馆名访问器 */
    public String getName() {
        return name;
    }

    /** 【文章 27-7】场馆名设置器 */
    public void setName(String name) {
        this.name = name;
    }

    /** 【文章 27-7】地址访问器 */
    public String getAddress() {
        return address;
    }

    /** 【文章 27-7】地址设置器 */
    public void setAddress(String address) {
        this.address = address;
    }

    /** 【文章 27-7】距离访问器（公里） */
    public BigDecimal getDistanceKm() {
        return distanceKm;
    }

    /** 【文章 27-7】距离设置器（公里） */
    public void setDistanceKm(BigDecimal distanceKm) {
        this.distanceKm = distanceKm;
    }
}