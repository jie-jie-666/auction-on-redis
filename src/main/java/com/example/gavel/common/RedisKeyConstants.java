package com.example.gavel.common;

/**
 * 【文章 27-16】Redis 键名单一来源：全平台所有键前缀/通道名在此一次给全。
 *
 * <p>业务作用：五个模块（缓存/锁与并发对象/数据结构与消息/认证与结算/运维）
 * 都引用本类常量拼键，严禁在各自代码里手写字符串前缀——散落的手写前缀
 * 必然出现拼写漂移（gavel:lot:detail 与 gavel:lot:details 并存），
 * 缓存互不命中、清理脚本漏键，排查成本极高。单一来源让键空间可全局审计。
 *
 * <p>命名规范：全小写 + 冒号分层 + 前缀常量以冒号结尾（使用时直接拼业务 id，
 * 如 LOT_DETAIL + lotId）；无尾冒号的常量是"完整键名/通道名/组名"，直接使用。
 * 冒号分层不是语法要求而是社区约定：redis-cli 与多数 GUI 按冒号折叠树形目录，
 * SCAN MATCH gavel:lot:* 也能按层精确清理。
 *
 * <p>语法机制：final 类 + 私有构造 + public static final String——
 * 常量类不可实例化不可继承；String 常量在编译期内联到使用方，零运行期开销。
 */
public final class RedisKeyConstants {

    /** 【文章 27-16】工具类禁实例化：私有构造堵死 new，所有成员皆静态常量 */
    private RedisKeyConstants() {
    }

    // ---------- M1 缓存一致性 ----------

    /** 拍品详情缓存：LOT_DETAIL + lotId → 拍品 JSON（Cache-Aside 主战场） */
    public static final String LOT_DETAIL = "gavel:lot:detail:";

    /** 分类树缓存：LOT_CATEGORY + categoryId → 分类 JSON */
    public static final String LOT_CATEGORY = "gavel:lot:category:";

    /** 场次索引（LIST）：SESSION_INDEX + sessionId → 该场次拍品 id 的 List */
    public static final String SESSION_INDEX = "gavel:session:index:";

    /** 热点拍品逻辑过期缓存：HOT_LOT + lotId → 带逻辑过期时间的包装 JSON */
    public static final String HOT_LOT = "gavel:hot:lot:";

    /** 拍品布隆过滤器（Redisson RBloomFilter）：拦截不存在的 lotId 防穿透 */
    public static final String BLOOM_LOT = "gavel:bloom:lot";

    // ---------- M2 锁 / 限流 / 幂等 / 并发对象 ----------

    /** 分布式锁：LOCK + 业务名:业务id（如 LOCK + "lot:" + lotId 落槌互斥） */
    public static final String LOCK = "gavel:lock:";

    /** 限流器：RATE + 维度:标识（如 RATE + "bid:" + userId 出价频率） */
    public static final String RATE = "gavel:rate:";

    /** 幂等占位：IDEMPOTENT + 请求唯一号，SETNX 成功才放行 */
    public static final String IDEMPOTENT = "gavel:idempotent:";

    /** 出价去重：BID_DEDUP + lotId:userId:amount → 24h 内重复出价拦截 */
    public static final String BID_DEDUP = "gavel:bid:dedup:";

    /** 号牌信号量：SEMAPHORE_PADDLE + sessionId → 场次号牌余量 */
    public static final String SEMAPHORE_PADDLE = "gavel:semaphore:paddle:";

    /** 开拍倒计时门闩：LATCH_START + sessionId → 统一开拍信号 */
    public static final String LATCH_START = "gavel:latch:start:";

    /** 发号器（INCR）：ID_SEGMENT + 业务名（如 "order"）→ 原子自增发全局订单号 */
    public static final String ID_SEGMENT = "gavel:id:segment:";

    // ---------- M3 数据结构场景 / 消息 / 延时队列 ----------

    /** 出价排行榜（ZSET）：BID_RANK + lotId → member=userId, score=金额 */
    public static final String BID_RANK = "gavel:bid:rank:";

    /** 出价历史（LIST）：BID_HISTORY + lotId → 时间序出价流水 */
    public static final String BID_HISTORY = "gavel:bid:history:";

    /** 关注清单（HASH）：WATCHLIST + userId → Hash，field=lotId（关注的拍品） */
    public static final String WATCHLIST = "gavel:watchlist:";

    /** 签到（BITMAP）：CHECKIN + userId:yyyyMM → 当月每日签到位图 */
    public static final String CHECKIN = "gavel:checkin:";

    /** UV 统计（HyperLogLog）：UV + yyyyMMdd → 当日独立访客基数 */
    public static final String UV = "gavel:uv:";

    /** 附近预展场馆（GEO）：VENUE_GEO → member=venueId, 经纬度 */
    public static final String VENUE_GEO = "gavel:venue:geo:";

    /** 随机码映射（方向冻结：lotId→码，绝非码→lotId 反查）：
     *  键 = RANDOM_CODE + lotId，值 = randomCode（防遍历的拍品短码）。
     *  M1 预热写入：优先用 DB lot.random_code 现值；DB 为 null 才生成
     *  UUID 去横线，并 updateRandomCode 回写 DB 保持两边一致；
     *  M2 出价校验：GET 本键后 equals 请求码（键不存在降级跳过校验）；
     *  任何详情接口绝不返回该码——短码只作 URL 标识与出价凭证，
     *  不进响应体避免二次泄露（T1.5 契约冻结值） */
    public static final String RANDOM_CODE = "gavel:lot:randomcode:";

    /** 延时队列（ZSET）：DELAY_QUEUE + "order"/"session" → member=JSON 载荷, score=执行时刻；
     *  轮询到期成员触发订单超时关闭/场次落槌等 */
    public static final String DELAY_QUEUE = "gavel:delay:";

    /** 成交事件 Stream：成交流水主通道 */
    public static final String STREAM_DEAL = "gavel:stream:deal:";

    /** Stream 消费组名（完整名，无尾冒号）：XGROUP CREATE 时使用 */
    public static final String STREAM_GROUP = "gavel-group";

    /** 出价 Pub/Sub 通道（完整名）：实时推送当前最高价 */
    public static final String PUBSUB_BID = "gavel:pubsub:bid";

    // ---------- M4 认证会话 / 结算 ----------

    /** 登录令牌：TOKEN + token → 用户上下文 JSON */
    public static final String TOKEN = "gavel:token:";

    /** 下单防重令牌：ORDER_TOKEN + userId → UUID（一次性消耗：提交订单时
     *  以 UUID 为 ARGV 执行 COMPARE_AND_DEL_SCRIPT，校验即消费） */
    public static final String ORDER_TOKEN = "gavel:order:token:";

    /** Spring Session 命名空间（完整名）：与 yml 的 spring.session.redis.namespace 一致 */
    public static final String SESSION_NAMESPACE = "gavel:session";

    // ---------- 测试隔离 ----------

    /** 测试键前缀：external 实测一律 TEST_PREFIX + runId + ":*"，SCAN/DEL 定向清理 */
    public static final String TEST_PREFIX = "gavel:test:";
}