package com.example.gavel;

import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.TestKeyCleanup;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.math.BigDecimal;
import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【文章 27-16】【复杂】JSON 序列化往返冒烟：RedisConfig 序列化契约的实证。
 *
 * <p>验证什么：
 * <ol>
 *   <li>POJO 经 RedisTemplate 写入再读回，类型与字段完整还原（含 java.time）；</li>
 *   <li>StringRedisTemplate 读同一键拿到的是可读 JSON 文本——
 *       以 '{' 开头、含 @class 类型指纹，绝非 JDK 序列化的二进制乱码；</li>
 *   <li>双模板 @Qualifier 共存注入无歧义。</li>
 * </ol>
 *
 * <p>接入方式：继承 AbstractEmbeddedRedisTest 即获得完整应用上下文 +
 * 内嵌 Redis，本类只写断言。键走 TestKeyCleanup 前缀，@AfterAll 定向清场。
 *
 * <p>【复杂】复杂点：codec/TypeHints 契约——@class 类型指纹是无类型
 * 反序列化还原具体类型的前提，双模板读同一键是「序列化契约一致性」
 * 的交叉验证。读者需注意两处断言语义差异：BigDecimal 用
 * isEqualByComparingTo 只比数值不比标度（8000.00 与 8000.0 数值等但
 * 标度不同，比的是数值契约非字节契约）；JDK 二进制首字节 0xAC vs
 * JSON 首字节 '{' 是确定性判别器，一眼可辨序列化器是否被误换回
 * JdkSerializationRedisSerializer。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：RedisConfig 序列化契约——POJO 经 RedisTemplate
 *       写入读回类型与字段完整还原（含 java.time）；原始字节是可读
 *       JSON（'{' 开头、含 @class、ISO 时间文本）绝非 JDK 二进制；
 *       双模板 @Qualifier 共存注入无歧义。</li>
 *   <li><b>②怎么测</b>：继承基类获完整容器+共享内嵌 Redis（timeout=30s
 *       预算基类继承）；嵌套 public static LotSnapshot 覆盖字符串/
 *       BigDecimal/LocalDateTime 三类典型字段；对象模板写→读回
 *       instanceof+逐字段断言；字符串模板读同一键断言原始文本形态；
 *       键走 runId 前缀，@AfterAll SCAN+UNLINK 定向清场。</li>
 *   <li><b>③为什么可以这样测</b>：双模板读同一键能交叉证明值序列化器
 *       是 JSON——对象模板写的字节字符串模板能按文本读出，若误配
 *       JDK 序列化则首字节 0xAC 断言立刻红；往返等值是确定性契约
 *       （无随机无时间依赖），精确断言合法；isEqualByComparingTo 的
 *       标度容忍是合法宽容非掩盖：金额契约关心数值不关心尾零个数，
 *       精度丢失（double 中转）仍会被数值不等捕获；嵌套 POJO 而非
 *       真实实体：冒烟只验序列化器契约，与实体形态解耦（实体级
 *       契约由 EntityJacksonRoundTripTest 另行钉死）。</li>
 * </ul>
 */
class RedisTemplateJacksonRoundTripTest extends AbstractEmbeddedRedisTest {

    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    private final RedisTemplate<String, Object> redisTemplate;
    private final StringRedisTemplate stringRedisTemplate;

    /**
     * 【文章 27-16】构造器注入双模板：@Qualifier 按 Bean 名区分，
     * final 字段保证不可变——与主代码同一套注入纪律。
     * @Autowired 必须显式标注：Spring 测试构造器默认不自动装配，
     * 漏标会报 No ParameterResolver registered（实测踩坑）。
     */
    @Autowired
    RedisTemplateJacksonRoundTripTest(
            @Qualifier("redisTemplate") RedisTemplate<String, Object> redisTemplate,
            StringRedisTemplate stringRedisTemplate) {
        this.redisTemplate = redisTemplate;
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 27-16】测试载荷 POJO：覆盖字符串/精确小数/java.time 三类典型字段。
     * public static 嵌套类 + 无参构造 + getter/setter：Jackson 还原的标准形态。
     */
    public static class LotSnapshot {
        private Long id;
        private String title;
        private BigDecimal price;
        private LocalDateTime onView;

        public Long getId() {
            return id;
        }

        public void setId(Long id) {
            this.id = id;
        }

        public String getTitle() {
            return title;
        }

        public void setTitle(String title) {
            this.title = title;
        }

        public BigDecimal getPrice() {
            return price;
        }

        public void setPrice(BigDecimal price) {
            this.price = price;
        }

        public LocalDateTime getOnView() {
            return onView;
        }

        public void setOnView(LocalDateTime onView) {
            this.onView = onView;
        }
    }

    /**
     * 【文章 27-16】往返断言：写入对象 → 读回对象逐字段相等；
     * 原始 JSON 以 '{' 开头（JDK 二进制首字节是 0xAC，一眼可辨）、
     * 含 @class 指纹、时间是 ISO 文本而非 epoch 数组。
     */
    @Test
    void pojoRoundTripsAsReadableJson() {
        LotSnapshot lot = new LotSnapshot();
        lot.setId(1L);
        lot.setTitle("青釉缠枝莲纹瓶");
        lot.setPrice(new BigDecimal("8000.00"));
        lot.setOnView(LocalDateTime.of(2027, 6, 1, 10, 0));

        String key = CLEANUP.keyPrefix() + "lot:1";
        redisTemplate.opsForValue().set(key, lot);

        Object back = redisTemplate.opsForValue().get(key);
        assertThat(back).isInstanceOf(LotSnapshot.class);
        LotSnapshot restored = (LotSnapshot) back;
        assertThat(restored.getId()).isEqualTo(1L);
        assertThat(restored.getTitle()).isEqualTo("青釉缠枝莲纹瓶");
        assertThat(restored.getPrice()).isEqualByComparingTo("8000.00");
        assertThat(restored.getOnView()).isEqualTo(LocalDateTime.of(2027, 6, 1, 10, 0));

        String raw = stringRedisTemplate.opsForValue().get(key);
        assertThat(raw).isNotNull();
        assertThat(raw.charAt(0)).isEqualTo('{');
        assertThat(raw).contains("\"@class\"").contains("青釉缠枝莲纹瓶")
                .contains("2027-06-01T10:00:00");
    }

    /** 【文章 27-16】类级清场：只删本类 runId 前缀键，共享实例零污染 */
    @AfterAll
    static void cleanupKeys() {
        CLEANUP.cleanup();
    }
}