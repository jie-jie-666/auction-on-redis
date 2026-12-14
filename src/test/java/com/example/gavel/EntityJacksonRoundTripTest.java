package com.example.gavel;

import com.example.gavel.entity.DealOrder;
import com.example.gavel.entity.Lot;
import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.TestKeyCleanup;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.serializer.GenericJackson2JsonRedisSerializer;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【文章 27-16】【复杂】实体 JSON 序列化契约实测：Lot/DealOrder 经生产同款
 * GenericJackson2JsonRedisSerializer 往返必须等值还原。
 *
 * <p>业务作用：M1 会把 Lot 实体直接写进 LOT_DETAIL 缓存，M3 会缓存订单——
 * 模块读缓存走的是 RedisTemplate 的"无类型反序列化"路径（deserialize(byte[])，
 * 不传目标 Class），全靠 JSON 里的 @class 指纹还原具体类型。
 * 本测试就是替五个模块提前踩这条路径：若实体形态（record/POJO）与
 * NON_FINAL 默认类型策略不兼容，这里先红，契约冻结前必须解决。
 *
 * <p>实测焦点：BigDecimal（精确小数）与 LocalDateTime（java.time）两类
 * 最易出事的字段——前者不能退化成 double，后者必须是 ISO 文本而非 epoch 数组。
 * 等值断言用 usingRecursiveComparison 逐字段递归比对，
 * 不依赖实体自身的 equals 实现，比对语义完全由测试掌控。
 *
 * <p>形态决策实测记录：本测试首版用 record 实体跑出不兼容——
 * record 隐式 final，被 NON_FINAL 默认类型策略跳过 @class 指纹，
 * 无类型反序列化抛 InvalidTypeIdException("missing type id property '@class'")。
 * 故实体全部改为非 final POJO（无参构造+getter/setter），本测试转绿即契约冻结。
 *
 * <p>【复杂】复杂点：TypeHints/codec 陷阱——GenericJackson2JsonRedisSerializer
 * 的 NON_FINAL 默认类型策略只给非 final 类写 @class 指纹，record 隐式 final
 * 被跳过→无类型反序列化抛 InvalidTypeIdException（首版实测踩坑，属真实
 * 缺陷：修实体形态转绿，而非放宽断言碰绿）。读者需注意：实体形态是
 * 序列化契约的一部分——改 record/加 final 会静默破坏模块读缓存的无类型
 * 还原路径；BigDecimal 不得退化 double、LocalDateTime 必须 ISO 文本，
 * 这两类字段的精度/形态断言是契约冻结的最后一道门。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：Lot/DealOrder 经生产同款序列化器往返必须等值
 *       还原：@class 指纹存在、BigDecimal 精确小数、LocalDateTime ISO
 *       文本——替五个模块提前踩「无类型反序列化」路径。</li>
 *   <li><b>②怎么测</b>：继承 AbstractEmbeddedRedisTest 获完整容器+共享
 *       内嵌 Redis（timeout=30s 预算基类继承）；双断言：序列化器直测
 *       （字节层面 JSON 形态）+ 模板 set/get 全链路（模块真实读写路径）；
 *       等值用 usingRecursiveComparison 逐字段递归比对；键走 runId 前缀，
 *       @AfterAll SCAN+UNLINK 定向清场（严禁 KEYS/FLUSHDB）。</li>
 *   <li><b>③为什么可以这样测</b>：模块读缓存走的就是 deserialize(byte[])
 *       不传目标 Class 的路径，测同一路径才等价于生产行为；递归比对把
 *       比对语义完全交给测试掌控（不依赖实体 equals 实现，实体未覆盖
 *       equals 也不影响断言强度）；往返等值是确定性契约——序列化无随机
 *       性无时间依赖，精确断言合法；record 不兼容是真实缺陷，修代码
 *       （实体改非 final POJO）不碰断言，转绿即契约冻结。</li>
 * </ul>
 */
class EntityJacksonRoundTripTest extends AbstractEmbeddedRedisTest {

    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    private final RedisTemplate<String, Object> redisTemplate;

    /**
     * 【文章 27-16】构造器注入主力模板：@Autowired 必须显式标注
     * （Spring 测试构造器默认不自动装配），@Qualifier 按 Bean 名消除双模板歧义。
     */
    @Autowired
    EntityJacksonRoundTripTest(@Qualifier("redisTemplate") RedisTemplate<String, Object> redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    /**
     * 【文章 27-16】Lot 往返：序列化器直测 + 模板 set/get 全链路双断言。
     * 直测验证字节层面（@class 指纹、ISO 时间、精确小数），
     * 全链路验证模块真实读写路径（无类型反序列化还原具体类型）。
     */
    @Test
    void lotRoundTripsThroughProductionSerializer() {
        // POJO 装配：无参构造 + setter，与 Jackson 反序列化的还原路径同构
        Lot lot = new Lot();
        lot.setId(1L);
        lot.setSessionId(1L);
        lot.setCategoryId(1L);
        lot.setTitle("青釉缠枝莲纹瓶");
        lot.setDescription("清中期，品相完好");
        lot.setStartPrice(new BigDecimal("8000.00"));
        lot.setCurrentPrice(new BigDecimal("9500.00"));
        lot.setStatus("BIDDING");
        lot.setRandomCode("GV270001");
        lot.setCreatedAt(LocalDateTime.of(2027, 6, 1, 10, 0));
        lot.setUpdatedAt(LocalDateTime.of(2027, 6, 1, 11, 30));

        GenericJackson2JsonRedisSerializer serializer =
                (GenericJackson2JsonRedisSerializer) redisTemplate.getValueSerializer();
        byte[] bytes = serializer.serialize(lot);
        assertThat(bytes).isNotNull();
        String json = new String(bytes, StandardCharsets.UTF_8);
        // 可读 JSON 而非 JDK 二进制；@class 指纹是无类型还原的前提
        assertThat(json.charAt(0)).isEqualTo('{');
        assertThat(json).contains("\"@class\"").contains("2027-06-01T10:00:00");

        Object back = serializer.deserialize(bytes);
        assertThat(back).usingRecursiveComparison().isEqualTo(lot);

        // 模块真实路径：模板写入 → 无类型读回
        String key = CLEANUP.keyPrefix() + "lot:1";
        redisTemplate.opsForValue().set(key, lot);
        Object fromRedis = redisTemplate.opsForValue().get(key);
        assertThat(fromRedis).usingRecursiveComparison().isEqualTo(lot);
    }

    /**
     * 【文章 27-16】DealOrder 往返：覆盖订单号/金额/支付截止/状态全字段。
     * payDeadline 是延时关单的依据，序列化丢精度或丢类型都会导致关单时刻漂移。
     */
    @Test
    void dealOrderRoundTripsThroughProductionSerializer() {
        DealOrder order = new DealOrder();
        order.setId(1L);
        order.setOrderNo("GVORD2706010001");
        order.setLotId(1L);
        order.setUserId(1L);
        order.setAmount(new BigDecimal("9500.00"));
        order.setStatus("UNPAID");
        order.setPayDeadline(LocalDateTime.of(2027, 6, 1, 18, 30));
        order.setCreatedAt(LocalDateTime.of(2027, 6, 1, 18, 0));

        GenericJackson2JsonRedisSerializer serializer =
                (GenericJackson2JsonRedisSerializer) redisTemplate.getValueSerializer();
        byte[] bytes = serializer.serialize(order);
        assertThat(bytes).isNotNull();
        Object back = serializer.deserialize(bytes);
        assertThat(back).usingRecursiveComparison().isEqualTo(order);

        String key = CLEANUP.keyPrefix() + "order:1";
        redisTemplate.opsForValue().set(key, order);
        Object fromRedis = redisTemplate.opsForValue().get(key);
        assertThat(fromRedis).usingRecursiveComparison().isEqualTo(order);
    }

    /** 【文章 27-16】类级清场：只删本类 runId 前缀键，共享内嵌实例零污染 */
    @AfterAll
    static void cleanupKeys() {
        CLEANUP.cleanup();
    }
}