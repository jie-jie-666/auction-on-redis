package com.example.gavel.bid;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【文章 27-16】BidReceipt 镜像测试：字段白名单 / 不可变形态 / 序列化不外泄。
 *
 * <p>验证什么（纯 JUnit，不起 Spring 容器——回执是纯载体无依赖）：
 * <ol>
 *   <li>构造器五字段与访问器往返一致（金额 BigDecimal 精确）；</li>
 *   <li>类型设计封死篡改与外泄：全部字段 final、无任何 setter、
 *       不存在 randomCode 字段（反射逐一清点）；</li>
 *   <li>Jackson 序列化输出恰好 5 个白名单字段——敏感短码"字段不存在，
 *       序列化器想带也带不出去"的行为级实证。</li>
 * </ol>
 *
 * <p>与 BidControllerTest 的响应 JSON 断言构成双保险：本测试守类型设计，
 * 控制器测试守真实 HTTP 响应形状。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：BidReceipt 回执载体的冻结契约——五字段构造
 *       往返（金额 BigDecimal 精确）、不可变形态（全字段 final/
 *       无 setter/无 randomCode 字段）、Jackson 序列化白名单恰
 *       5 字段（敏感短码从类型上不外泄）。</li>
 *   <li><b>②怎么测</b>：纯 JUnit 不起 Spring 容器、不连 Redis/H2——
 *       回执是纯载体无依赖；直接 new 构造往返，反射逐一清点字段
 *       与方法，new ObjectMapper 序列化后 readTree 清点字段名；
 *       金额用 isEqualByComparingTo（BigDecimal 的 equals 连标度
 *       都比，2000.0 与 2000.00 数值相等却 equals 不等）。</li>
 *   <li><b>③为什么可以这样测</b>：字段清单/final 修饰/白名单是确定性
 *       冻结契约而非测量值——反射清点与精确断言合法且必须精确；
 *       序列化白名单是「字段不存在，序列化器想带也带不出去」的
 *       行为级实证，与 BidControllerTest 的真实 HTTP 响应形状断言
 *       构成双保险（类型设计 vs 线上形状）。</li>
 * </ul>
 */
class BidReceiptTest {

    /**
     * 【文章 27-16】构造往返：五字段一次给齐，访问器原样读回。
     * 金额用 isEqualByComparingTo（BigDecimal 断言纪律：equals 连标度都比，
     * 2000.0 与 2000.00 数值相等却 equals 不等）。
     */
    @Test
    void gettersRoundTripConstructorValues() {
        BigDecimal amount = new BigDecimal("2000.00");
        BidReceipt receipt = new BidReceipt(77L, 900001L, 900002L, amount, 1700000000000L);

        assertThat(receipt.getBidId()).isEqualTo(77L);
        assertThat(receipt.getLotId()).isEqualTo(900001L);
        assertThat(receipt.getUserId()).isEqualTo(900002L);
        assertThat(receipt.getAmount()).isEqualByComparingTo(amount);
        assertThat(receipt.getAt()).isEqualTo(1700000000000L);
    }

    /**
     * 【文章 27-16】不可变形态反射清点：字段恰好 5 个且全 final、
     * 无任何 set* 方法、无 randomCode 字段。
     * 回执一经构造不可变——序列化输出稳定，敏感字段从类型上不存在。
     */
    @Test
    void allFieldsFinalNoSettersAndNoRandomCodeField() {
        Field[] fields = BidReceipt.class.getDeclaredFields();
        List<String> names = new ArrayList<>();
        for (Field field : fields) {
            names.add(field.getName());
            assertThat(Modifier.isFinal(field.getModifiers()))
                    .as("字段 %s 必须 final（不可变载体）", field.getName()).isTrue();
        }
        assertThat(names).containsExactlyInAnyOrder("bidId", "lotId", "userId", "amount", "at");
        assertThat(names).as("randomCode 字段绝不声明（防遍历短码不外泄）")
                .doesNotContain("randomCode");

        for (Method method : BidReceipt.class.getDeclaredMethods()) {
            assertThat(method.getName()).as("不得存在任何 setter")
                    .doesNotStartWith("set");
        }
    }

    /**
     * 【文章 27-16】序列化白名单：Jackson 输出恰好 5 个字段。
     * 直接 new ObjectMapper（与 MVC 默认序列化器同族）——
     * 若有人给回执加了 randomCode getter，本测试立刻红。
     */
    @Test
    void serializationWhitelistHasExactlyFiveFields() throws Exception {
        BidReceipt receipt = new BidReceipt(77L, 900001L, 900002L,
                new BigDecimal("2000.00"), 1700000000000L);

        String json = new ObjectMapper().writeValueAsString(receipt);
        JsonNode node = new ObjectMapper().readTree(json);

        List<String> fieldNames = new ArrayList<>();
        node.fieldNames().forEachRemaining(fieldNames::add);
        assertThat(fieldNames).containsExactlyInAnyOrder("bidId", "lotId", "userId", "amount", "at");
        assertThat(json).as("响应 JSON 绝不出现 randomCode").doesNotContain("randomCode");
        assertThat(node.get("amount").decimalValue()).isEqualByComparingTo("2000.00");
    }
}