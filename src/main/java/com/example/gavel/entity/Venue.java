package com.example.gavel.entity;

import java.math.BigDecimal;

/**
 * 【文章 27-16】预展场馆实体：与 schema.sql 的 venue 表逐列对应。
 *
 * <p>业务作用：线下预展的物理场馆。M3 把场馆经纬度写入 GEO 集合
 * （VENUE_GEO 键，member=venueId），用 GEOSEARCH 做"附近的预展场馆"
 * 检索——竞买人看线上拍品之余可就近实物验看。没有它，GEO 场景无数据可演。
 *
 * <p>形态决策（实测记录）：record 隐式 final 与 NON_FINAL 类型指纹不兼容
 * （详见 GavelUser 类注释），故采用非 final POJO。
 *
 * <p>语法机制：经纬度用 BigDecimal 对应 DECIMAL(10,6)——六位小数约 0.1 米
 * 精度，远超场馆定位所需；不用 double 是因为十进制坐标转二进制浮点会引入
 * 末位漂移，虽然 GEO 计算本身按 double 进行，但存储层保持十进制精确、可审计。
 */
public class Venue {

    /** 场馆主键（BIGINT AUTO_INCREMENT）：GEO 集合的 member，插入前 null 由库生成 */
    private Long id;

    /** 场馆名（VARCHAR(128)）：如"云江国际会议中心"（虚构地名），检索结果展示主文本 */
    private String name;

    /** 街道地址（VARCHAR(256)）：人类可读的补充定位——经纬度给机器算距离，地址给人找路，两者缺一不可 */
    private String address;

    /** 经度（DECIMAL(10,6)）：种子数据 120.1x 附近（虚构云江市）；GEOADD 参数顺序"经度在前纬度在后"，与直觉相反，写反会定位到地球另一侧 */
    private BigDecimal longitude;

    /** 纬度（DECIMAL(10,6)）：种子数据 30.2x 附近；M3 接入 GEOADD 时务必核对经纬度顺序 */
    private BigDecimal latitude;

    /** 【文章 27-16】无参构造：Jackson 反序列化入口（场馆列表缓存读回需要） */
    public Venue() {
    }

    /** 【文章 27-16】主键访问器：GEO 集合 member 与详情回查键 */
    public Long getId() {
        return id;
    }

    /** 【文章 27-16】主键设置器：RowMapper 回填生成键用 */
    public void setId(Long id) {
        this.id = id;
    }

    /** 【文章 27-16】场馆名访问器：附近检索结果的展示标题 */
    public String getName() {
        return name;
    }

    /** 【文章 27-16】场馆名设置器：建场馆/RowMapper 装配用 */
    public void setName(String name) {
        this.name = name;
    }

    /** 【文章 27-16】地址访问器：检索结果的距离之外的找路信息 */
    public String getAddress() {
        return address;
    }

    /** 【文章 27-16】地址设置器：建场馆/资料完善用 */
    public void setAddress(String address) {
        this.address = address;
    }

    /** 【文章 27-16】经度访问器：GEOADD 第一坐标参数（经度在前！） */
    public BigDecimal getLongitude() {
        return longitude;
    }

    /** 【文章 27-16】经度设置器：建场馆时赋值 */
    public void setLongitude(BigDecimal longitude) {
        this.longitude = longitude;
    }

    /** 【文章 27-16】纬度访问器：GEOADD 第二坐标参数 */
    public BigDecimal getLatitude() {
        return latitude;
    }

    /** 【文章 27-16】纬度设置器：建场馆时赋值 */
    public void setLatitude(BigDecimal latitude) {
        this.latitude = latitude;
    }
}