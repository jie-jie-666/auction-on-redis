package com.example.gavel.entity;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 【文章 27-16】出价流水实体：与 schema.sql 的 bid_record 表逐列对应。
 *
 * <p>业务作用：竞买人每一次有效出价的不可变流水。它是派生数据的唯一事实源——
 * M2 的排行榜（BID_RANK ZSET）、出价历史（BID_HISTORY）、24h 去重
 * （BID_DEDUP）都从这里派生或校验；M3 落槌时取最高一条生成订单。
 * 只增不改不删：拍卖纠纷仲裁时流水就是证据，改了流水等于篡改竞价记录。
 *
 * <p>形态决策（实测记录）：record 隐式 final 与 NON_FINAL 类型指纹不兼容
 * （详见 GavelUser 类注释），故采用非 final POJO。
 *
 * <p>语法机制：表上 idx_bid_record_lot 索引支撑高频的"按拍品查流水"；
 * 金额 BigDecimal 对应 DECIMAL(12,2)，杜绝浮点分位误差；
 * 本实体没有 update 类仓储方法——不可变语义由仓储 API 面强制。
 */
public class BidRecord {

    /** 流水主键（BIGINT AUTO_INCREMENT）：同金额出价按 id 升序 tie-break——先出价者优先，拍卖惯例也是确定性排序的需要 */
    private Long id;

    /** 拍品 id（BIGINT）：流水归属的拍品，排行榜键的业务后缀 */
    private Long lotId;

    /** 竞买人 id（BIGINT）：出价归属的账号，去重键的组成部分 */
    private Long userId;

    /** 出价金额（DECIMAL(12,2)）：必须高于当前价才入库；校验在分布式锁内完成，本表只记录已通过校验的有效出价 */
    private BigDecimal amount;

    /** 出价时间（TIMESTAMP DEFAULT CURRENT_TIMESTAMP）：数据库默认值生成，以服务端时间为准——客户端时间可伪造，竞价先后绝不能信客户端 */
    private LocalDateTime createdAt;

    /** 【文章 27-16】无参构造：Jackson 反序列化入口（出价历史缓存读回需要） */
    public BidRecord() {
    }

    /** 【文章 27-16】主键访问器：同额出价排序的 tie-break 依据 */
    public Long getId() {
        return id;
    }

    /** 【文章 27-16】主键设置器：RowMapper 回填生成键用 */
    public void setId(Long id) {
        this.id = id;
    }

    /** 【文章 27-16】拍品外键访问器：拼 BID_RANK/BID_HISTORY/BID_DEDUP 键 */
    public Long getLotId() {
        return lotId;
    }

    /** 【文章 27-16】拍品外键设置器：出价落库时指定归属拍品 */
    public void setLotId(Long lotId) {
        this.lotId = lotId;
    }

    /** 【文章 27-16】竞买人外键访问器：排行榜 member、去重键组成 */
    public Long getUserId() {
        return userId;
    }

    /** 【文章 27-16】竞买人外键设置器：出价落库时指定归属账号 */
    public void setUserId(Long userId) {
        this.userId = userId;
    }

    /** 【文章 27-16】金额访问器：排行榜 score、落槌取最高价的比较值 */
    public BigDecimal getAmount() {
        return amount;
    }

    /** 【文章 27-16】金额设置器：仅出价落库时赋值，流水不可变 */
    public void setAmount(BigDecimal amount) {
        this.amount = amount;
    }

    /** 【文章 27-16】出价时间访问器：历史流水的时间序展示 */
    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    /** 【文章 27-16】出价时间设置器：RowMapper 从数据库默认值列读回 */
    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }
}