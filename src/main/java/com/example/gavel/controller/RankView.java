package com.example.gavel.controller;

import java.math.BigDecimal;

/**
 * 【文章 27-6】排行榜对外视图：RankEntry + username + 1 起名次。
 *
 * <p>业务作用：GET /api/lots/{lotId}/rank 的 data 数组元素（冻结契约）：
 * {userId(Long), username(String), amount(BigDecimal), rank(int)}。
 * 服务层 RankEntry 只有 userId+amount（Redis 读端纯粹投影），
 * username 由控制器经 UserRepository 回查补全，rank 由遍历序 +1
 * 组装——展示编排归控制器，服务层不掺业务回查（分层纪律）。
 *
 * <p>形态决策：非 final POJO（无参构造 + getter/setter），与全平台
 * 实体/视图形态纪律一致（Jackson NON_FINAL 类型指纹兼容）。
 *
 * <p>精度纪律：amount 保持 BigDecimal 直达 JSON（Jackson 默认
 * 输出数值字面量，无浮点尾数）——绝不 double 中转。
 */
public class RankView {

    /** 竞买人 id：ZSet member 解析回的 Long */
    private Long userId;

    /** 竞买人用户名：UserRepository.findById 补全；用户不存在置 "unknown"（契约） */
    private String username;

    /** 当前最高出价：BigDecimal 精确十进制（DECIMAL(12,2) 口径） */
    private BigDecimal amount;

    /** 名次：1 起（人类习惯），ZREVRANGE 降序遍历序 +1 */
    private int rank;

    /** 【文章 27-6】无参构造：Jackson 反序列化入口（形态纪律统一保留） */
    public RankView() {
    }

    /** 【文章 27-6】装配构造器：控制器组装时一次给齐四字段 */
    public RankView(Long userId, String username, BigDecimal amount, int rank) {
        this.userId = userId;
        this.username = username;
        this.amount = amount;
        this.rank = rank;
    }

    /** 【文章 27-6】竞买人 id 访问器 */
    public Long getUserId() {
        return userId;
    }

    /** 【文章 27-6】竞买人 id 设置器 */
    public void setUserId(Long userId) {
        this.userId = userId;
    }

    /** 【文章 27-6】用户名访问器 */
    public String getUsername() {
        return username;
    }

    /** 【文章 27-6】用户名设置器 */
    public void setUsername(String username) {
        this.username = username;
    }

    /** 【文章 27-6】金额访问器 */
    public BigDecimal getAmount() {
        return amount;
    }

    /** 【文章 27-6】金额设置器 */
    public void setAmount(BigDecimal amount) {
        this.amount = amount;
    }

    /** 【文章 27-6】名次访问器（1 起） */
    public int getRank() {
        return rank;
    }

    /** 【文章 27-6】名次设置器 */
    public void setRank(int rank) {
        this.rank = rank;
    }
}