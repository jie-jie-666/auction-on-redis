package com.example.gavel.demo.lua;

import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.TestKeyCleanup;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 【文章 29-3】【文章 27-12】【复杂】RedisCallVsPcallDemo 的逐项实测：把 call/pcall 错误
 * 语义与 KEYS/ARGV 分离钉死成可回归的断言。
 *
 * <p>验证什么：call 遇错中断且错误传到客户端（中断前的写已生效）、pcall 遇错返回
 * err 表、pcall 后脚本继续执行、KEYS/ARGV 各自填充与读回。
 *
 * <p>为什么这样测：call 与 pcall 的选择直接影响脚本健壮性，错误文案与 err 表结构
 * 是文章讲解的依据，必须实测。涉及键，统一用测试前缀并 @AfterAll 清场。
 *
 * <p>接入方式：继承 AbstractEmbeddedRedisTest；构造器显式 @Autowired 注入被测 Demo
 * 与字符串模板（后者用于验证键的副作用）。
 *
 * <p>【复杂】复杂点：①Lua 原子性边界——call 遇错中断且中断前的写已生效
 * 不回滚（对非数字值 INCR 报错，但之前的 SET 已生效），rootCause 错误文案
 * 含 "value is not an integer" + 键值 "not-a-number" 保留双重断言；②pcall
 * 遇错返回 err 表（type 为 table + err 字段是错误消息）且脚本继续执行
 * （第二键照常写入读回 "true|after-error"）——call/pcall 的选择直接影响
 * 脚本健壮性；③KEYS/ARGV 分离——键走 KEYS、值走 ARGV（集群兼容前提），
 * 读回 "gavel-price|1|1"。读者需注意：错误文案与 err 表结构是文章讲解
 * 依据必须实测；rootCause 穿透 Spring 包装异常取底层 Redis 错误；call
 * 无回滚意味着"半执行"脚本会留下脏数据，生产脚本要么 pcall 捕获要么
 * 保证参数前置校验。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：call/pcall 错误语义与 KEYS/ARGV 分离，对应生产
 *       脚本的健壮性选型：call 遇错中断且错误传到客户端（中断前的写
 *       已生效）；pcall 遇错返回 err 表；pcall 后脚本继续执行；KEYS/ARGV
 *       各自填充与读回。</li>
 *   <li><b>②怎么测</b>：真实 Redis + 容器 demo + 字符串模板直查键副作用；
 *       call 错误用 rootCause 断言文案子串 + 键值保留双重断言；pcall
 *       err 表 "table|ERR value is not an integer or out of range" 精确
 *       断言；继续执行 "true|after-error" 返回值 + 第二键读回双重断言；
 *       键全 TestKeyCleanup 前缀（runId），@AfterAll 定向清场；超时预算
 *       基类继承。</li>
 *   <li><b>③为什么可以这样测</b>：无回滚是 Redis 官方语义事实（错误只
 *       中断未来不撤销过去），返回值与键状态双重断言才是完整实证；
 *       err 表结构（type=table + err 字段）是确定性契约可逐字断言；
 *       KEYS 声明是集群兼容前提（集群需按键路由），分离断言钉死该纪律。</li>
 * </ul>
 */
class RedisCallVsPcallDemoTest extends AbstractEmbeddedRedisTest {

    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    private final RedisCallVsPcallDemo demo;
    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 29-3】【文章 27-12】构造器注入被测 Demo 与字符串模板，@Autowired 必须显式标注。 */
    @Autowired
    RedisCallVsPcallDemoTest(RedisCallVsPcallDemo demo, StringRedisTemplate stringRedisTemplate) {
        this.demo = demo;
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 29-3】【文章 27-12】call 遇错中断：客户端收到含 "value is not an integer"
     * 的底层异常；中断前的 SET 已生效（键值保留，脚本不回滚）。
     */
    @Test
    void callErrorAbortsScriptAndPropagates() {
        String key = CLEANUP.keyPrefix() + "call-abort";
        assertThatThrownBy(() -> demo.callIncrErrorPropagates(key))
                .rootCause()
                .hasMessageContaining("value is not an integer");
        assertThat(stringRedisTemplate.opsForValue().get(key)).isEqualTo("not-a-number");
    }

    /**
     * 【文章 29-3】【文章 27-12】pcall 遇错返回 err 表：type 为 table，err 字段是错误消息。
     */
    @Test
    void pcallReturnsErrTableWithoutAborting() {
        String key = CLEANUP.keyPrefix() + "pcall-err";
        assertThat(demo.pcallReturnsErrTable(key))
                .isEqualTo("table|ERR value is not an integer or out of range");
    }

    /**
     * 【文章 29-3】【文章 27-12】pcall 后脚本继续：检测到错误且第二个键照常写入读回。
     */
    @Test
    void pcallAllowsScriptToContinue() {
        String key = CLEANUP.keyPrefix() + "pcall-cont";
        String afterKey = CLEANUP.keyPrefix() + "pcall-after";
        assertThat(demo.pcallAllowsContinue(key, afterKey)).isEqualTo("true|after-error");
        assertThat(stringRedisTemplate.opsForValue().get(afterKey)).isEqualTo("after-error");
    }

    /**
     * 【文章 29-3】【文章 27-12】KEYS/ARGV 分离：键走 KEYS、值走 ARGV，读回值与两数组个数。
     */
    @Test
    void keysAndArgvAreSeparateArrays() {
        String key = CLEANUP.keyPrefix() + "routing";
        assertThat(demo.keysArgvRouting(key, "gavel-price")).isEqualTo("gavel-price|1|1");
        assertThat(stringRedisTemplate.opsForValue().get(key)).isEqualTo("gavel-price");
    }

    /** 【文章 29-3】【文章 27-12】类级清场：只删本类 runId 前缀键，共享内嵌实例零污染。 */
    @AfterAll
    static void cleanupKeys() {
        CLEANUP.cleanup();
    }
}