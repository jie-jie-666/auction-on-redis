package com.example.gavel.controller;

import com.example.gavel.common.Result;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【文章 27-6】【复杂】排行 API 序列化契约测试：RankView 四字段 + Result 三字段。
 *
 * <p>验证什么（leader 冻结契约的 JSON 层钉死，与 RankControllerTest
 * 的 HTTP 层冒烟互补——那边验端点链路，这边验序列化形态本身）：
 * <ol>
 *   <li>RankView 序列化恰好四字段 {userId, username, amount, rank}，
 *       不多不少（多字段=契约破坏，前端严格解析报错）；</li>
 *   <li>★amount 是 JSON 数值字面量且无浮点尾数——BigDecimal 直达
 *       Jackson writeNumber，12500.50 保留两位小数原样输出，
 *       绝不 double 中转（12500.5 或 12500.499999 都是精度事故）；</li>
 *   <li>Result 外壳恰好 {code, message, data} 三字段——isSuccess()/
 *       isError() 必须 @JsonIgnore，否则 Jackson 按 JavaBean 规范
 *       把 isXxx() 当 getter，JSON 凭空多出 success/error 字段
 *       （Result 类头记载的既有踩坑，本测试是它的回归防线）；</li>
 *   <li>反序列化回环：public 全参构造 + 非 final POJO 形态纪律
 *       保证跨服务调用方能从 JSON 重建对象。</li>
 * </ol>
 *
 * <p>装配手法：纯 JUnit + 原生 ObjectMapper——零 Redis/DB/Spring
 * 依赖（序列化契约与容器无关），不继承 AbstractEmbeddedRedisTest，
 * 毫秒级。用默认配置 ObjectMapper 而非 Spring 定制版：契约必须
 * 在最朴素的 Jackson 环境下也成立（跨服务调用方配置不可控）。
 *
 * <p>【复杂】复杂点：①BigDecimal 精度陷阱——amount 直达 Jackson
 * writeNumber，12500.50 保留两位小数原样输出绝不 double 中转
 * （12500.5 或 12500.499999 都是精度事故），decimalValue
 * isEqualByComparingTo + 原始 JSON 文本含 "12500.50" 双重钉死；
 * ②@JsonIgnore getter 泄漏回归防线（既有踩坑）——isSuccess()/
 * isError() 是 Java 侧便捷方法，若无 @JsonIgnore，Jackson 按
 * JavaBean 规范把 isXxx() 当 boolean getter，JSON 凭空多出
 * success/error 字段，严格解析的前端直接报错；③Result 外壳冻结
 * 文件反序列化边界——immutable 三字段、无默认构造器/无
 * @JsonCreator，朴素 ObjectMapper 不能直接重建，外壳只验序列化
 * 形态不验回环。读者需注意：用默认配置 ObjectMapper 而非 Spring
 * 定制版（契约必须在最朴素 Jackson 环境下也成立，跨服务调用方
 * 配置不可控）；RankView 非 final POJO + 无参构造 + setter 形态
 * 纪律保证回环重建。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：排行 API 序列化契约的 JSON 层钉死（与
 *       RankControllerTest HTTP 层冒烟互补——那边验端点链路，这边
 *       验序列化形态本身）——RankView 序列化恰好四字段
 *       {userId,username,amount,rank} 不多不少、★amount 是 JSON 数值
 *       字面量且无浮点尾数（BigDecimal 直达 writeNumber）、Result
 *       外壳恰好 {code,message,data} 三字段（isSuccess()/isError()
 *       必须 @JsonIgnore 否则凭空多字段）、反序列化回环（public
 *       全参构造 + 非 final POJO 形态纪律保证跨服务调用方从 JSON
 *       重建对象）。对应 leader 冻结契约的 JSON 形态与 Jackson
 *       序列化规范。</li>
 *   <li><b>②怎么测</b>：纯 JUnit + 原生 ObjectMapper（默认配置非
 *       Spring 定制版）——零 Redis/DB/Spring 依赖（序列化契约与
 *       容器无关），不继承 AbstractEmbeddedRedisTest，毫秒级；
 *       序列化后读回 JsonNode，字段名集合 containsExactlyInAnyOrder
 *       精确相等（不多不少）；amount 节点 isNumber + decimalValue
 *       isEqualByComparingTo + 原始 JSON 文本含 "12500.50"（双重
 *       钉死无浮点尾数）；成功/失败两种外壳都验字段集合精确相等；
 *       RankView 序列化→反序列化→逐字段等值（金额 compareTo 不用
 *       equals）；Result 外壳只验序列化后嵌套载荷完整（冻结文件
 *       朴素 ObjectMapper 不能直接重建）。</li>
 *   <li><b>③为什么可以这样测</b>：契约必须在最朴素的 Jackson 环境
 *       下也成立（跨服务调用方配置不可控），故用默认配置
 *       ObjectMapper 而非 Spring 定制版——这是"序列化契约与容器
 *       无关"的合法性边界；BigDecimal 直达 writeNumber 绝不 double
 *       中转是精度纪律（12500.5 或 12500.499999 都是精度事故），
 *       decimalValue + 原始文本双重钉死数值字面量形态；@JsonIgnore
 *       回归防线钉死既有踩坑（isXxx() 按 JavaBean 规范被当 boolean
 *       getter 凭空多出 success/error 字段，严格解析前端报错），
 *       便捷方法只在 Java 侧可用（@JsonIgnore 不影响方法本身）；
 *       Result 外壳是骨架冻结文件（immutable 三字段、无默认构造器/
 *       无 @JsonCreator）朴素 ObjectMapper 不能重建——只验序列化
 *       不验回环是诚实边界（跨服务重建外壳需调用方自定义 Creator，
 *       不是本模块契约，冻结文件不加注解）；RankView 非 final POJO
 *       + 无参构造 + setter 形态纪律保证 Jackson 重建（跨服务
 *       Feign/消息传输）。</li>
 * </ul>
 */
class RankViewContractTest {

    /** 原生 ObjectMapper：最朴素配置下契约也必须成立 */
    private final ObjectMapper mapper = new ObjectMapper();

    /**
     * 【文章 27-6】RankView 恰好四字段 + amount 数值字面量无浮点尾数。
     * 业务：竞价页榜单按 {userId,username,amount,rank} 直接画表。
     * 手法：序列化后读回 JsonNode，字段名集合精确相等（不多不少）；
     * amount 节点 isNumber（不是字符串）且 decimalValue 精确等值；
     * 原始 JSON 文本含 "12500.50"（两位小数原样，无 double 尾数）。
     */
    @Test
    void rankViewSerializesExactlyFourFieldsWithDecimalAmount() throws Exception {
        RankView view = new RankView(1L, "bidder_a", new BigDecimal("12500.50"), 1);

        String json = mapper.writeValueAsString(view);
        JsonNode node = mapper.readTree(json);

        // 字段名集合恰好四个（多一个少一个都是契约破坏）
        List<String> fields = new ArrayList<>();
        node.fieldNames().forEachRemaining(fields::add);
        assertThat(fields).containsExactlyInAnyOrder("userId", "username", "amount", "rank");
        // 逐字段类型与值
        assertThat(node.get("userId").isNumber()).isTrue();
        assertThat(node.get("userId").longValue()).isEqualTo(1L);
        assertThat(node.get("username").asText()).isEqualTo("bidder_a");
        assertThat(node.get("rank").isInt()).isTrue();
        assertThat(node.get("rank").intValue()).isEqualTo(1);
        // ★amount：数值字面量 + BigDecimal 精确十进制（无浮点尾数）
        assertThat(node.get("amount").isNumber()).isTrue();
        assertThat(node.get("amount").decimalValue()).isEqualByComparingTo(new BigDecimal("12500.50"));
        assertThat(json).contains("12500.50");
    }

    /**
     * 【文章 27-16】Result 外壳恰好三字段：success/error 不得泄漏进 JSON。
     * 业务：前端只解析 {code,message,data} 一套外壳。
     * 既有踩坑回归：isSuccess()/isError() 是 Java 侧便捷方法，
     * 若无 @JsonIgnore，Jackson 按 isXxx()=boolean getter 规范
     * 凭空多出 "success"/"error" 字段——严格解析的前端直接报错。
     * 手法：成功/失败两种外壳都验字段集合精确相等。
     */
    @Test
    void resultShellHasExactlyThreeFieldsNoSuccessErrorLeak() throws Exception {
        String successJson = mapper.writeValueAsString(Result.success(new RankView(
                2L, "bidder_b", new BigDecimal("9000.00"), 2)));
        JsonNode success = mapper.readTree(successJson);
        List<String> successFields = new ArrayList<>();
        success.fieldNames().forEachRemaining(successFields::add);
        assertThat(successFields).containsExactlyInAnyOrder("code", "message", "data");
        assertThat(success.get("code").intValue()).isEqualTo(200);
        assertThat(success.get("message").asText()).isEqualTo("ok");
        assertThat(success.get("data").get("username").asText()).isEqualTo("bidder_b");

        // 失败外壳同契约（data 为 null 仍占位，三字段不少）
        String failJson = mapper.writeValueAsString(Result.fail(409, "落槌处理中，请稍后重试"));
        JsonNode fail = mapper.readTree(failJson);
        List<String> failFields = new ArrayList<>();
        fail.fieldNames().forEachRemaining(failFields::add);
        assertThat(failFields).containsExactlyInAnyOrder("code", "message", "data");
        assertThat(fail.get("code").intValue()).isEqualTo(409);
        assertThat(fail.get("message").asText()).isEqualTo("落槌处理中，请稍后重试");
        assertThat(fail.get("data").isNull()).isTrue();
        // 便捷方法只在 Java 侧可用（@JsonIgnore 不影响方法本身）
        assertThat(Result.success().isSuccess()).isTrue();
        assertThat(Result.fail(500, "x").isError()).isTrue();
    }

    /**
     * 【文章 27-6】反序列化回环：跨服务调用方能从 JSON 重建 RankView。
     * 业务：排行数据将来可能经 Feign/消息跨服务传输——非 final
     * POJO + 无参构造 + setter 的形态纪律保证 Jackson 能重建。
     * 手法：序列化→反序列化→逐字段等值（金额 compareTo 不用
     * equals，BigDecimal 精度纪律：9000.0 与 9000.00 值等）。
     * 边界：Result 外壳是骨架冻结文件（immutable 三字段、无默认
     * 构造器/无 @JsonCreator），朴素 ObjectMapper 不能直接重建——
     * 外壳只验序列化形态（上一测试），不验回环；跨服务重建外壳
     * 需调用方自定义 Creator，不是本模块契约。
     */
    @Test
    void rankViewAndResultRoundTripThroughJson() throws Exception {
        RankView original = new RankView(3L, "bidder_c", new BigDecimal("8000.00"), 3);
        RankView rebuilt = mapper.readValue(mapper.writeValueAsString(original), RankView.class);
        assertThat(rebuilt.getUserId()).isEqualTo(3L);
        assertThat(rebuilt.getUsername()).isEqualTo("bidder_c");
        assertThat(rebuilt.getAmount()).isEqualByComparingTo(new BigDecimal("8000.00"));
        assertThat(rebuilt.getRank()).isEqualTo(3);

        // Result 外壳：只验序列化后嵌套载荷完整（重建需调用方
        // 自定义 Creator，冻结文件不加注解——边界见方法注释）
        JsonNode shell = mapper.readTree(mapper.writeValueAsString(Result.success(original)));
        assertThat(shell.get("code").intValue()).isEqualTo(200);
        assertThat(shell.get("message").asText()).isEqualTo("ok");
        assertThat(shell.get("data").get("username").asText()).isEqualTo("bidder_c");
        assertThat(shell.get("data").get("amount").decimalValue())
                .isEqualByComparingTo(new BigDecimal("8000.00"));
    }
}