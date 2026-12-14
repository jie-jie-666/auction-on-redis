package com.example.gavel.entity;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 【文章 27-16】拍品实体：与 schema.sql 的 lot 表逐列对应，全平台核心资产。
 *
 * <p>业务作用：一件待竞拍的物品。M1 的详情缓存（LOT_DETAIL）、热点逻辑过期
 * （HOT_LOT）、布隆防穿透（BLOOM_LOT）都围绕它；M2 的每次出价推进
 * currentPrice 并受分布式锁（LOCK+"lot:"+id）保护；M3 落槌后生成订单。
 * 它是缓存一致性、并发互斥、防遍历三大主题的共同主角。
 *
 * <p>形态决策（实测记录）：record 隐式 final 与 NON_FINAL 类型指纹不兼容
 * （详见 GavelUser 类注释与 EntityJacksonRoundTripTest 实测），故采用非 final POJO——
 * Lot 是 M1 缓存的直接载荷，@class 指纹缺失会导致读缓存全员 ClassCastException。
 *
 * <p>语法机制：金额必须 BigDecimal 而非 double——二进制浮点无法精确表示
 * 0.1 这类十进制小数，累加出价会产生分位误差，拍卖金额差一分都是事故；
 * DECIMAL(12,2) 列与 BigDecimal 精确对应。比较金额用 compareTo 不用 equals
 * （equals 连标度都比：8000.0 与 8000.00 判不等，compareTo 只比数值）。
 */
public class Lot {

    /** 拍品主键（BIGINT AUTO_INCREMENT）：缓存/锁键的业务后缀，插入前 null 由库生成 */
    private Long id;

    /** 所属场次 id（BIGINT）：idx_lot_session 索引支撑"按场次查拍品"的高频路径 */
    private Long sessionId;

    /** 所属分类 id（BIGINT）：按类浏览与分类缓存的关联键 */
    private Long categoryId;

    /** 拍品标题（VARCHAR(128)）：如"青釉缠枝莲纹瓶"，列表/详情展示主文本 */
    private String title;

    /** 拍品描述（VARCHAR(512) 可空）：品相/年代/来源说明，详情展示用，列表可不加载以省带宽 */
    private String description;

    /** 起拍价（DECIMAL(12,2)）：首次出价不得低于它，由委托方与拍卖行约定，插入后不再变动 */
    private BigDecimal startPrice;

    /** 当前最高价（DECIMAL(12,2)）：随有效出价推进；更新必须在分布式锁内做"读-比-写"，否则并发出价互相覆盖 */
    private BigDecimal currentPrice;

    /** 拍品状态（VARCHAR(16) DEFAULT 'ON_VIEW'）：ON_VIEW 预展 → BIDDING 竞价中 → DEAL 成交 / PASSED 流拍 */
    private String status;

    /** 对外随机短码（VARCHAR(32)）：防遍历标识——自增 id 可被脚本逐件爬取，随机码不可枚举；M1 预热 RANDOM_CODE+lotId→randomCode 映射（lotId→码），M2 出价时 GET 后 equals 校验，详情接口绝不返回本字段（短码只作 URL 标识与出价凭证，不进响应体） */
    private String randomCode;

    /** 创建时间（TIMESTAMP DEFAULT CURRENT_TIMESTAMP）：数据库默认值生成，插入时不赋值 */
    private LocalDateTime createdAt;

    /** 最近更新时间（TIMESTAMP DEFAULT CURRENT_TIMESTAMP）：出价/状态变更后由业务层刷新，M1 缓存比对与逻辑过期方案用它判断缓存是否陈旧 */
    private LocalDateTime updatedAt;

    /** 【文章 27-16】无参构造：Jackson 反序列化入口——LOT_DETAIL 缓存读回全靠它先建空对象再逐字段 set */
    public Lot() {
    }

    /** 【文章 27-16】主键访问器：拼 LOT_DETAIL/HOT_LOT/LOCK 键的业务后缀 */
    public Long getId() {
        return id;
    }

    /** 【文章 27-16】主键设置器：RowMapper 回填生成键用 */
    public void setId(Long id) {
        this.id = id;
    }

    /** 【文章 27-16】场次外键访问器：按场次聚合拍品、校验场次状态用 */
    public Long getSessionId() {
        return sessionId;
    }

    /** 【文章 27-16】场次外键设置器：建拍品时指定归属场次 */
    public void setSessionId(Long sessionId) {
        this.sessionId = sessionId;
    }

    /** 【文章 27-16】分类外键访问器：按类浏览的过滤依据 */
    public Long getCategoryId() {
        return categoryId;
    }

    /** 【文章 27-16】分类外键设置器：建拍品时指定类目 */
    public void setCategoryId(Long categoryId) {
        this.categoryId = categoryId;
    }

    /** 【文章 27-16】标题访问器：列表/详情/出价推送消息的展示主文本 */
    public String getTitle() {
        return title;
    }

    /** 【文章 27-16】标题设置器：建拍品/RowMapper 装配用 */
    public void setTitle(String title) {
        this.title = title;
    }

    /** 【文章 27-16】描述访问器：详情页富文本，可空——调用方须判 null */
    public String getDescription() {
        return description;
    }

    /** 【文章 27-16】描述设置器：建拍品/资料完善用 */
    public void setDescription(String description) {
        this.description = description;
    }

    /** 【文章 27-16】起拍价访问器：首次出价的下限校验基准 */
    public BigDecimal getStartPrice() {
        return startPrice;
    }

    /** 【文章 27-16】起拍价设置器：仅建拍品时赋值，此后不可变 */
    public void setStartPrice(BigDecimal startPrice) {
        this.startPrice = startPrice;
    }

    /** 【文章 27-16】当前价访问器：出价校验"必须高于当前价"的比较基准 */
    public BigDecimal getCurrentPrice() {
        return currentPrice;
    }

    /** 【文章 27-16】当前价设置器：仅供仓储 updateCurrentPrice 之外的装配场景；业务推进走仓储单点更新，防并发覆盖 */
    public void setCurrentPrice(BigDecimal currentPrice) {
        this.currentPrice = currentPrice;
    }

    /** 【文章 27-16】状态访问器：出价/落槌前的状态门禁（非 BIDDING 拒绝出价） */
    public String getStatus() {
        return status;
    }

    /** 【文章 27-16】状态设置器：装配用；业务流转走仓储 updateStatus */
    public void setStatus(String status) {
        this.status = status;
    }

    /** 【文章 27-16】随机短码访问器：仅供仓储/RANDOM_CODE 映射预热与出价校验内部使用，严禁进详情响应体 */
    public String getRandomCode() {
        return randomCode;
    }

    /** 【文章 27-16】随机短码设置器：建拍品时生成写入，M1 同时预热 RANDOM_CODE+lotId→randomCode 映射键 */
    public void setRandomCode(String randomCode) {
        this.randomCode = randomCode;
    }

    /** 【文章 27-16】创建时间访问器：拍品档案信息 */
    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    /** 【文章 27-16】创建时间设置器：RowMapper 从数据库默认值列读回 */
    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }

    /** 【文章 27-16】更新时间访问器：M1 逻辑过期/缓存比对判断陈旧程度的依据 */
    public LocalDateTime getUpdatedAt() {
        return updatedAt;
    }

    /** 【文章 27-16】更新时间设置器：每次出价/状态变更后刷新 */
    public void setUpdatedAt(LocalDateTime updatedAt) {
        this.updatedAt = updatedAt;
    }
}