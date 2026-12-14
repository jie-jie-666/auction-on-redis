package com.example.gavel.bid;

import java.math.BigDecimal;

/**
 * 【文章 27-16】出价回执：出价成功后返回给前端的最小凭证。
 *
 * <p>═══ 类头四问 ═══
 *
 * <p><b>① 为什么用它（不用会怎样）</b>：出价接口若直接返回 Lot 实体，
 * randomCode（防遍历短码）会随 JSON 一起泄进响应体、前端日志、浏览器缓存——
 * 短码一旦公开，脚本就能拿它反查内部 id，防遍历设计整个作废。
 * 专用回执 VO 把"能出接口"的字段白名单化：只有流水号/拍品 id/金额/时间，
 * 从类型设计上封死敏感字段外泄路径（字段不存在，序列化器想带也带不出去）。
 *
 * <p><b>② 利用 Redis 的什么性质</b>：本类是纯响应载体不直接触 Redis；
 * 它承载的 bidId 来自锁内 DB 事务落库，at 与 BID_HISTORY/PUBSUB_BID
 * 消息里的时间戳同源（服务端 System.currentTimeMillis），三处一致可对账。
 *
 * <p><b>③ 怎么实现</b>：非 final POJO + 全参构造 + 只读访问器（无设置器）——
 * 回执一经构造不可变，序列化输出稳定；金额 BigDecimal 精确十进制。
 *
 * <p><b>④ 同等或更优替代（只列同等或更好，附边界）</b>：
 * <ul>
 *   <li><b>Java record（同等偏简）</b>：不可变载体 record 一行即够；
 *       本平台实体层因 Jackson NON_FINAL 类型指纹约束统一 POJO（见 Lot 类注释），
 *       回执虽不进 Redis 缓存、record 本可用，但为全平台形态一致仍用 POJO。</li>
 * </ul>
 * 除 record 外无更优替代：纯响应载体的最优形态就是字段白名单化的不可变 VO，
 * 更重的方案（如 Protobuf/Avro schema）在纯 JSON REST 场景徒增复杂度。
 *
 * <p>安全纪律（反例讲解）：任何响应不得返回 randomCode。反例形态——
 * 图省事直接 Result.success(lot)：Lot.getRandomCode() 是标准 getter，
 * Jackson 必然序列化出 "randomCode":"GV270001"，短码从此暴露在所有
 * 抓包/日志/前端存储里，轮换短码（updateRandomCode）也追不回已泄露的旧码。
 * 本类刻意不声明该字段，配合 BidControllerTest 的响应 JSON 断言双保险。
 */
public class BidReceipt {

    /** 出价流水主键（bid_record.id）：纠纷仲裁/对账时定位唯一流水 */
    private final long bidId;

    /** 拍品 id：回执归属的拍品 */
    private final long lotId;

    /** 竞买人 id：出价归属账号（服务端从登录态解析，绝非客户端自报） */
    private final long userId;

    /** 成交出价金额：已通过锁内"高于当前价"校验的有效出价 */
    private final BigDecimal amount;

    /** 出价时刻（epochMillis）：服务端时钟，与历史流水/广播消息同源 */
    private final long at;

    /**
     * 【文章 27-16】全参构造：五个字段一次给齐，此后只读。
     * 无默认构造——回执只能由出价主链路构造，不存在"空回执"合法态。
     */
    public BidReceipt(long bidId, long lotId, long userId, BigDecimal amount, long at) {
        this.bidId = bidId;
        this.lotId = lotId;
        this.userId = userId;
        this.amount = amount;
        this.at = at;
    }

    /** 【文章 27-16】流水号访问器：Jackson 序列化输出 "bidId" */
    public long getBidId() {
        return bidId;
    }

    /** 【文章 27-16】拍品 id 访问器 */
    public long getLotId() {
        return lotId;
    }

    /** 【文章 27-16】竞买人 id 访问器 */
    public long getUserId() {
        return userId;
    }

    /** 【文章 27-16】金额访问器：BigDecimal 序列化为 JSON 数值，精确无浮点误差 */
    public BigDecimal getAmount() {
        return amount;
    }

    /** 【文章 27-16】出价时刻访问器：epochMillis，前端 new Date(at) 即可渲染 */
    public long getAt() {
        return at;
    }
}