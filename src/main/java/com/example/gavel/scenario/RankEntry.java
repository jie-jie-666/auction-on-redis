package com.example.gavel.scenario;

import java.math.BigDecimal;

/**
 * 【文章 27-6】排行榜条目：ZSet 读端的最小投影（userId + 金额）。
 *
 * <p>业务作用：BID_RANK 的一个成员就是一条"竞买人当前最高出价"，
 * 本类把 Redis 回复（member 字符串 + score 双精度）转成业务类型，
 * 控制器再补 username/rank 组装成对外视图。分离两层的原因：
 * 服务层不掺展示逻辑（username 回查是控制器的编排职责），
 * 视图层不碰 Redis 类型（TypedTuple 是 Spring 的传输形态，不出服务层）。
 *
 * <p>形态决策：非 final POJO（无参构造 + getter/setter），与全平台
 * 实体形态纪律一致——本类虽不落缓存，但保持同一形态便于将来
 * 直接作为缓存载荷（NON_FINAL 类型指纹要求非 final 类）。
 *
 * <p>语法机制：score → BigDecimal 用 BigDecimal.valueOf(double)
 * 而非 new BigDecimal(double)——后者把二进制浮点的精确值全盘托出
 * （0.1 变成 0.1000000000000000055511151231257827），valueOf 走
 * Double.toString 的最短十进制表示，得到干净的 "0.1"。
 * 精度边界：DECIMAL(12,2) 金额以"分"计最大约 10^12，远小于 double
 * 精确整数上限 2^53 ≈ 9×10^15，score 往返不丢分位。
 */
public class RankEntry {

    /** 竞买人 id：ZSet member 存的是 userId 字符串，读回解析为 Long */
    private Long userId;

    /** 当前最高出价：ZSet score（金额），BigDecimal 精确十进制形态 */
    private BigDecimal amount;

    /** 【文章 27-6】无参构造：Jackson 反序列化入口（形态纪律统一保留） */
    public RankEntry() {
    }

    /** 【文章 27-6】装配构造器：读端转换时一次给齐两个字段 */
    public RankEntry(Long userId, BigDecimal amount) {
        this.userId = userId;
        this.amount = amount;
    }

    /** 【文章 27-6】竞买人 id 访问器 */
    public Long getUserId() {
        return userId;
    }

    /** 【文章 27-6】竞买人 id 设置器 */
    public void setUserId(Long userId) {
        this.userId = userId;
    }

    /** 【文章 27-6】金额访问器 */
    public BigDecimal getAmount() {
        return amount;
    }

    /** 【文章 27-6】金额设置器 */
    public void setAmount(BigDecimal amount) {
        this.amount = amount;
    }
}