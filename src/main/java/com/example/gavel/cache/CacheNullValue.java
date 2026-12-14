package com.example.gavel.cache;

/**
 * 【文章 27-16】空值缓存哨兵：代表"这个 lotId 在数据库里确实不存在"的缓存占位对象。
 *
 * <p>四问框架：
 * <ul>
 *   <li><b>为什么用 Redis</b>：缓存穿透的根源是"不存在的 id 每次都落到数据库"。
 *       把"不存在"这一事实本身也缓存进 Redis，后续同样的无效请求在缓存层
 *       就被挡回，数据库零压力。不缓存空结果时，攻击者用随机 id 扫接口，
 *       每个请求都穿透到 DB，连接池很快被耗尽。</li>
 *   <li><b>利用 Redis 的什么性质</b>：① 内存级读取速度——哨兵命中与真实数据命中
 *       同样快；② TTL 自动过期——哨兵只活 5 分钟（TtlConstants.NULL_CACHE），
 *       新拍品上架后最多 5 分钟即可见，不需要人工清理。</li>
 *   <li><b>怎么实现</b>：查库为空时写入本类实例（而非 null——Redis 无法存 null，
 *       且 GET 返回 null 无法区分"键不存在"与"存了空值"）；读缓存时
 *       {@code instanceof CacheNullValue} 判定哨兵，直接返回空 Optional，不回源。</li>
 *   <li><b>同等或更优替代</b>：布隆过滤器前置拦截（本项目 BLOOM_LOT 已用，
 *       两者叠加：布隆挡掉绝大多数无效 id，漏网的误判由哨兵兜底）；
 *       接口层参数校验/风控限流属于更早的防线，与缓存层哨兵互补而非替代。
 *       没有比"哨兵+布隆"组合更优的纯缓存层方案——只写哨兵不加布隆时，
 *       海量随机 id 仍会各产生一次 DB 查询与一个哨兵键，内存与回源成本更高。</li>
 * </ul>
 *
 * <p>语法机制（为什么必须是"非 final 的 POJO"而不是字符串常量或 record）：
 * 主力模板的值序列化器开启了 NON_FINAL 默认类型指纹——非 final 类序列化时
 * 会写入 {@code "@class":"com.example.gavel.cache.CacheNullValue"}，读回时
 * Jackson 据此还原出本类实例，{@code instanceof} 判定才成立。
 * 若用 String 常量（如 "NULL"）做哨兵：String 是 final 类不带 @class，
 * 且与真实业务字符串无法区分；若用 record：隐式 final 同样丢指纹，
 * 读回变成 LinkedHashMap，instanceof 恒假，哨兵被当成脏数据——全员穿透。
 *
 * <p>为什么有一个恒 true 的 sentinel 标记字段（而不是纯空类体）：
 * Jackson 默认开启 FAIL_ON_EMPTY_BEANS——没有任何可序列化属性的空 Bean
 * 会直接抛 "No serializer found ... no properties discovered"。
 * 哨兵必须至少暴露一个属性才能写进 Redis；sentinel 恒 true 不携带
 * 任何业务语义（"不存在"的语义由 @class 类型指纹承载，instanceof 判定），
 * 它只是满足序列化框架的形态要求。读回时 Jackson 经 setter 还原标记，
 * 类型指纹保证还原出的仍是 CacheNullValue 实例。
 */
public class CacheNullValue {

    /**
     * 【文章 27-16】序列化标记：恒 true。空 Bean 在 Jackson FAIL_ON_EMPTY_BEANS
     * 下无法序列化，必须至少一个可写属性；本字段不携带业务语义，
     * "存在即语义"由 @class 类型指纹承载。getter/setter 是 Jackson 读写入口。
     */
    private boolean sentinel = true;

    /**
     * 【文章 27-16】显式无参构造：Jackson 反序列化的入口——先 new 空对象再逐字段 set。
     * 显式写出是为了与实体类的形态纪律保持一致（标准 JavaBean 形态）。
     */
    public CacheNullValue() {
    }

    /** 【文章 27-16】标记 getter：Jackson 据此发现可序列化属性（isXxx → sentinel） */
    public boolean isSentinel() {
        return sentinel;
    }

    /** 【文章 27-16】标记 setter：Jackson 反序列化回填入口（值恒 true，形态所需） */
    public void setSentinel(boolean sentinel) {
        this.sentinel = sentinel;
    }
}