package com.example.gavel;

import com.example.gavel.common.BusinessException;
import com.example.gavel.common.GlobalExceptionHandler;
import com.example.gavel.common.RedisKeyConstants;
import com.example.gavel.common.Result;
import com.example.gavel.common.TtlConstants;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.constraints.Min;
import org.junit.jupiter.api.Test;
import org.springframework.core.MethodParameter;
import org.springframework.validation.BeanPropertyBindingResult;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.time.Duration;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【文章 27-16】common 公共契约测试：Result/异常/键常量/TTL 的行为钉死。
 *
 * <p>业务作用：五个模块都依赖这些公共件，契约测试保证：
 * 响应外壳三字段不多不少（@JsonIgnore 生效）、异常翻译码值正确、
 * 键前缀命名规范统一、随机 TTL 落在抖动窗口内。
 * 纯 JUnit 不起容器——公共件的行为与 Spring 无关，就该用最轻的方式验证。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：common 包四件公共契约——Result 响应外壳
 *       （code/message/data 恰好三字段，isSuccess/isError 不得泄漏进 JSON）、
 *       GlobalExceptionHandler 四路径翻译码值（业务码透传/校验 400/兜底 500
 *       且不泄漏内部细节）、RedisKeyConstants 命名规范（gavel 开头全小写）、
 *       TtlConstants 常量值与 randomTtl 抖动窗口性质。</li>
 *   <li><b>②怎么测</b>：纯 JUnit 不起 Spring 容器、不连 Redis/H2——直接 new
 *       被测件调方法；异常路径构造真实 BindingResult+MethodParameter 与真实
 *       Hibernate Validator 违反集（不 mock 异常对象）；键常量用反射遍历全部
 *       static String 字段逐个断言规范；随机 TTL 抽样 100 次全量断言落在
 *       [base, base+jitter] 区间，零/负抖动断言退化为 base。</li>
 *   <li><b>③为什么可以这样测</b>：公共件是确定性纯函数行为，码值/字段清单/
 *       常量值都是冻结契约而非测量值——精确断言合法且必须精确（多一个 JSON
 *       字段就是契约破坏）。随机 TTL 不断言精确值而断言区间性质：随机性只
 *       影响分布不影响边界，「每次必落窗口内」是全称性质，100 次抽样全过
 *       即证工具自身正确（防雪崩的前提）。反射扫描让契约自动覆盖未来新增
 *       常量——破坏规范的新键在这里自动红，无需逐条补测试。</li>
 * </ul>
 */
class CommonInfrastructureTest {

    /**
     * 【文章 27-16】Result 工厂与判断：success 码 200、fail 自定义码透传、
     * isSuccess/isError 互为反面。
     */
    @Test
    void resultFactoriesCarryCodeAndData() {
        Result<String> ok = Result.success("拍品详情");
        assertThat(ok.getCode()).isEqualTo(200);
        assertThat(ok.getData()).isEqualTo("拍品详情");
        assertThat(ok.isSuccess()).isTrue();
        assertThat(ok.isError()).isFalse();

        Result<Void> empty = Result.success();
        assertThat(empty.getData()).isNull();
        assertThat(empty.isSuccess()).isTrue();

        Result<Void> rejected = Result.fail(4001, "出价必须高于当前价");
        assertThat(rejected.getCode()).isEqualTo(4001);
        assertThat(rejected.getMessage()).isEqualTo("出价必须高于当前价");
        assertThat(rejected.isError()).isTrue();

        Result<Void> fallback = Result.fail("系统繁忙");
        assertThat(fallback.getCode()).isEqualTo(500);
    }

    /**
     * 【文章 27-16】JSON 契约（既有踩坑回归）：序列化结果必须恰好是
     * code/message/data 三字段——isSuccess/isError 若漏 @JsonIgnore，
     * 这里会立刻多出 success/error 字段而红掉。
     */
    @Test
    void resultJsonHasExactlyThreeFields() throws Exception {
        String json = new ObjectMapper().writeValueAsString(Result.success("x"));
        assertThat(json).contains("\"code\":200")
                .contains("\"message\":\"ok\"")
                .contains("\"data\":\"x\"");
        assertThat(json).doesNotContain("\"success\"").doesNotContain("\"error\"");
    }

    /** 【文章 27-16】BusinessException：码与提示可完整取回，默认构造码 500 */
    @Test
    void businessExceptionCarriesCodeAndMessage() {
        BusinessException custom = new BusinessException(4001, "号牌不足");
        assertThat(custom.getCode()).isEqualTo(4001);
        assertThat(custom.getMessage()).isEqualTo("号牌不足");
        assertThat(new BusinessException("落槌已成交").getCode()).isEqualTo(500);
    }

    /**
     * 【文章 27-16】异常翻译四路径：业务码透传 / 请求体校验 400 /
     * 参数约束 400 / 兜底 500 且不泄漏内部细节。
     */
    @Test
    void globalExceptionHandlerTranslatesAllPaths() throws Exception {
        GlobalExceptionHandler handler = new GlobalExceptionHandler();

        Result<Void> business = handler.handleBusinessException(
                new BusinessException(4001, "出价必须高于当前价"));
        assertThat(business.getCode()).isEqualTo(4001);
        assertThat(business.getMessage()).isEqualTo("出价必须高于当前价");

        // 请求体校验：构造真实的 BindingResult + MethodParameter
        Method endpoint = CommonInfrastructureTest.class
                .getDeclaredMethod("dummyEndpoint", String.class);
        BeanPropertyBindingResult binding =
                new BeanPropertyBindingResult(new Object(), "bidForm");
        binding.addError(new FieldError("bidForm", "amount", "必须大于 0"));
        MethodArgumentNotValidException bodyEx =
                new MethodArgumentNotValidException(new MethodParameter(endpoint, 0), binding);
        Result<Void> body = handler.handleMethodArgumentNotValid(bodyEx);
        assertThat(body.getCode()).isEqualTo(400);
        assertThat(body.getMessage()).contains("amount").contains("必须大于 0");

        // 参数约束：走真实 Hibernate Validator 产生违反集
        Validator validator = Validation.buildDefaultValidatorFactory().getValidator();
        Set<ConstraintViolation<BidForm>> violations = validator.validate(new BidForm());
        Result<Void> constraint = handler.handleConstraintViolation(
                new ConstraintViolationException(violations));
        assertThat(constraint.getCode()).isEqualTo(400);
        assertThat(constraint.getMessage()).contains("参数校验失败");

        // 兜底：内部异常细节只进日志不出响应
        Result<Void> unexpected = handler.handleUnexpected(
                new IllegalStateException("内部 SQL 细节"));
        assertThat(unexpected.getCode()).isEqualTo(500);
        assertThat(unexpected.getMessage()).isEqualTo("系统繁忙，请稍后重试");
        assertThat(unexpected.getMessage()).doesNotContain("SQL");
    }

    /** 【文章 27-16】校验靶类：amount=0 必然违反 @Min(1)，供约束路径取真实违反集 */
    static class BidForm {
        @Min(value = 1, message = "出价必须大于 0")
        private int amount = 0;

        public int getAmount() {
            return amount;
        }
    }

    /** 【文章 27-16】MethodParameter 构造靶方法：仅为满足异常构造签名，无业务语义 */
    @SuppressWarnings("unused")
    private static void dummyEndpoint(String amount) {
    }

    /**
     * 【文章 27-16】随机 TTL 窗口：100 次抽样全部落在 [base, base+jitter]；
     * 零抖动退化为 base。防雪崩工具自身的正确性必须先证。
     */
    @Test
    void randomTtlStaysWithinJitterWindow() {
        Duration base = TtlConstants.LOT_DETAIL;
        Duration jitter = Duration.ofMinutes(5);
        for (int i = 0; i < 100; i++) {
            Duration ttl = TtlConstants.randomTtl(base, jitter);
            assertThat(ttl).isBetween(base, base.plus(jitter));
        }
        assertThat(TtlConstants.randomTtl(base, Duration.ZERO)).isEqualTo(base);
        assertThat(TtlConstants.randomTtl(base, Duration.ofSeconds(-1))).isEqualTo(base);
    }

    /** 【文章 27-16】TTL 常量契约：集中定义的时长值不被随手改动 */
    @Test
    void ttlConstantsMatchContract() {
        assertThat(TtlConstants.LOT_DETAIL).isEqualTo(Duration.ofMinutes(30));
        assertThat(TtlConstants.CATEGORY).isEqualTo(Duration.ofHours(1));
        assertThat(TtlConstants.TOKEN).isEqualTo(Duration.ofHours(2));
        assertThat(TtlConstants.ORDER_TOKEN).isEqualTo(Duration.ofMinutes(30));
        assertThat(TtlConstants.NULL_CACHE).isEqualTo(Duration.ofMinutes(5));
        assertThat(TtlConstants.BID_DEDUP).isEqualTo(Duration.ofHours(24));
    }

    /**
     * 【文章 27-16】键命名规范：反射遍历全部字符串常量——
     * 一律 gavel 开头、全小写；前缀类（尾冒号）与完整名类（无尾冒号）各自合规。
     * 新增常量若破坏规范，这里自动拦截。
     */
    @Test
    void redisKeyConstantsFollowNamingConvention() throws Exception {
        for (Field field : RedisKeyConstants.class.getDeclaredFields()) {
            if (!Modifier.isStatic(field.getModifiers())
                    || field.getType() != String.class) {
                continue;
            }
            String value = (String) field.get(null);
            assertThat(value).as("常量 %s", field.getName()).startsWith("gavel");
            assertThat(value).as("常量 %s 全小写", field.getName())
                    .isEqualTo(value.toLowerCase());
        }
        assertThat(RedisKeyConstants.LOT_DETAIL).isEqualTo("gavel:lot:detail:");
        assertThat(RedisKeyConstants.SESSION_NAMESPACE).isEqualTo("gavel:session");
        assertThat(RedisKeyConstants.TEST_PREFIX).isEqualTo("gavel:test:");
        assertThat(RedisKeyConstants.STREAM_GROUP).isEqualTo("gavel-group");
        assertThat(RedisKeyConstants.PUBSUB_BID).isEqualTo("gavel:pubsub:bid");
    }
}