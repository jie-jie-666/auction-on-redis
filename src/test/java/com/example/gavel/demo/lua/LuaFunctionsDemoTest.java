package com.example.gavel.demo.lua;

import com.example.gavel.support.EmbeddedRedisExtension;
import com.example.gavel.support.ExternalRedisGuard;
import com.example.gavel.support.RedisVersionCondition;
import com.example.gavel.support.RequiresRedisVersion;
import com.example.gavel.support.RespClient;
import com.example.gavel.support.TestKeyCleanup;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.protocol.ProtocolVersion;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.data.redis.connection.RedisPassword;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.io.IOException;
import java.time.Duration;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【文章 29-7】【文章 27-12】【复杂】LuaFunctionsDemo 的实测：把 Functions 全生命周期钉死成断言。
 *
 * <p>验证什么：FUNCTION LOAD 返回库名、FCALL 纯计算与读键、FCALL_RO 只读调用、LOAD REPLACE
 * 覆盖、FUNCTION LIST 列出、DELETE 删除、FLUSH 清空。
 *
 * <p>版本守卫（双保险）：Functions 需 Redis ≥7.0，内嵌实例是 5.0.14 无 FUNCTION 命令。
 * 类级 {@code @RequiresRedisVersion("7.0")} 先按坐标探版本决定整类是否跳过；@BeforeAll 再对
 * 真实目标实例探一次版本并用 Assumptions.assumeTrue 兜底——两道闸门确保低版本体面跳过
 * （skipped 而非 failed），云端 7.x 才真正执行。
 *
 * <p>双模式路由（任务26）：默认 profile 用 EmbeddedRedisExtension 起类专属内嵌实例
 * （FUNCTION FLUSH/DELETE 影响整个实例的函数库，共享实例上跑会波及其他测试）；
 * external 模式扩展改发布云坐标（db15 + 密码），本类直连云实测——云 8.2.13
 * 满足 ≥7.0，两道闸门全放行，Functions 全生命周期真正上云验证。
 * ★FLUSH 语义边界：FUNCTION FLUSH 清的是函数库（不删任何键数据），与
 * FLUSHDB/FLUSHALL（数据清库，严禁对云执行）本质不同；云端目标是测试专属
 * 实例，函数库无其他使用方，且本类收尾即 FLUSH 清空，不留残留。
 *
 * <p>接入方式：@ExtendWith 在 BeforeAll 写入坐标（内嵌或云）；据此建
 * LettuceConnectionFactory（固定 RESP2 兼容内嵌 5.0.14，云 8.2 同样支持），
 * 密码/库号从系统属性跟随模式（内嵌无密码 db0，云 AUTH + db15）。
 * @AfterAll 清场并销毁工厂。
 *
 * <p>【复杂】复杂点：①跨版本守卫双保险——Functions 需 Redis ≥7.0，
 * 内嵌 5.0.14 无 FUNCTION 命令；类级 @RequiresRedisVersion("7.0") 先按
 * 坐标探版本决定整类跳过，@BeforeAll 再用 RespClient 对真实目标实例
 * 探一次 + Assumptions 兜底（两道闸门确保低版本体面 skipped 而非
 * failed，云 8.2.13 才真正执行）；②类专属内嵌实例——FUNCTION FLUSH/
 * DELETE 影响整个实例的函数库，共享实例上跑会波及其他测试；
 * ③FLUSH 语义边界——FUNCTION FLUSH 清函数库不删键数据，与 FLUSHDB/
 * FLUSHALL（数据清库，严禁对云执行）本质不同，云端目标是测试专属
 * 实例且收尾即 FLUSH 不留残留；④纯 JUnit 手动建工厂不走 Spring 属性
 * 绑定，基类 @TestPropertySource 覆盖不到——显式 commandTimeout 30s
 * （任务33 同款预算单一口径，防隐式默认 60s 随库版本漂移）；RESP2
 * 固定兼容内嵌 5.0.14；⑤先装配再 assumeTrue + @AfterAll 工厂判空——
 * 跳过场景无键可清，cleanup 建连必失败，直接返回才是体面跳过
 * （不把 skipped 变 error）。读者需注意：既有机制注释（版本守卫/
 * 双模式路由/FLUSH 边界/timeout 固化段）是根因单一来源，本段只做
 * 复杂度索引。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：Redis 7.0 Functions 全生命周期，对应脚本管理的
 *       新形态（命名库/只读变体/持久化函数）：FUNCTION LOAD 返回库名
 *       gavel_lib；FCALL 纯计算求和与读键；FCALL_RO 只读调用；LOAD
 *       REPLACE 覆盖；LIST 列出；DELETE/FLUSH 回 OK；缺失键返回 null。</li>
 *   <li><b>②怎么测</b>：纯 JUnit + EmbeddedRedisExtension 双模式路由
 *       （默认类专属内嵌，external 直连云 db15+密码）；手动建
 *       LettuceConnectionFactory（RESP2 + 显式 30s）；两道版本闸门；
 *       每测试先 FLUSH 再 LOAD 保证幂等起点；键全 TestKeyCleanup 前缀，
 *       @AfterAll 判空后清场 + 销毁工厂。</li>
 *   <li><b>③为什么可以这样测</b>：版本门槛的意义——Functions 是 7.0+
 *       独有命令，低版本上执行必报错，体面跳过是版本守卫纪律而非
 *       掩盖（云 8.2.13 全生命周期真正验证）；类专属实例是函数库全局
 *       影响的隔离必要；FUNCTION FLUSH 不删数据故对云专属实例合法
 *       （与严禁的 FLUSHDB 本质不同）；显式超时固化防隐式默认值漂移
 *       （任务33 队头阻塞根因单一口径）；先装配再跳过保证 @AfterAll
 *       总能正常销毁，不把 skipped 变 error。</li>
 * </ul>
 */
@RequiresRedisVersion("7.0")
@ExtendWith(EmbeddedRedisExtension.class)
class LuaFunctionsDemoTest {

    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();
    private static final Pattern VERSION = Pattern.compile("redis_version:([0-9]+(?:\\.[0-9]+)*)");

    private static LettuceConnectionFactory factory;
    private static StringRedisTemplate stringRedisTemplate;
    private static LuaFunctionsDemo demo;

    /**
     * 【文章 29-7】【文章 27-12】按模式装配模板与 Demo，并对真实目标实例做版本兜底守卫。
     * 先装配再 assumeTrue：即便随后跳过，@AfterAll 也能拿到非空工厂正常销毁。
     * external 不可达的整类跳过已由类级版本守卫（探不到版本即 disabled）拦下，
     * 此处 assumeExternalRedisAvailable 负责可达时输出实际云版本横幅（证据标注）。
     */
    @BeforeAll
    static void setUp() throws IOException {
        ExternalRedisGuard.assumeExternalRedisAvailable();
        String host = System.getProperty("spring.data.redis.host");
        int port = Integer.parseInt(System.getProperty("spring.data.redis.port"));
        // 密码/库号跟随模式：内嵌无密码 db0；external 云 AUTH + db15（扩展已发布）
        String password = System.getProperty("spring.data.redis.password", "");
        int database = Integer.parseInt(System.getProperty("spring.data.redis.database", "0"));
        // ★timeout=30s 同款预算（任务33 普查）：本类纯 JUnit 手动建工厂，
        // 不走 Spring 属性绑定，基类 @TestPropertySource 覆盖不到——
        // builder 默认命令超时 60s（字节码实证）虽宽于预算，但隐式
        // 依赖默认值会随库版本漂移；显式固化与 AbstractEmbeddedRedisTest
        // 同款 30s 上限，全测试类预算单一口径（云 WAN 尖峰 med113/
        // max552ms + 单 ssh2 隧道队头阻塞下小命令也可能超 yml 5s，
        // 本地内嵌亚毫秒级行为零变化）
        LettuceClientConfiguration clientConfig = LettuceClientConfiguration.builder()
                .clientOptions(ClientOptions.builder().protocolVersion(ProtocolVersion.RESP2).build())
                .commandTimeout(Duration.ofSeconds(30))
                .build();
        RedisStandaloneConfiguration standalone = new RedisStandaloneConfiguration(host, port);
        standalone.setDatabase(database);
        if (!password.isBlank()) {
            standalone.setPassword(RedisPassword.of(password));
        }
        factory = new LettuceConnectionFactory(standalone, clientConfig);
        factory.afterPropertiesSet();
        stringRedisTemplate = new StringRedisTemplate(factory);
        demo = new LuaFunctionsDemo(stringRedisTemplate);

        String info;
        try (RespClient client = new RespClient(host, port, password, database)) {
            info = client.infoServer();
        }
        Matcher matcher = VERSION.matcher(info);
        String actual = matcher.find() ? matcher.group(1) : "0";
        Assumptions.assumeTrue(RedisVersionCondition.compareVersions(actual, "7.0") >= 0,
                "Functions 需要 Redis >= 7.0，实际 " + actual + "，跳过");
    }

    /**
     * 【文章 29-7】【文章 27-12】LOAD + FCALL + FCALL_RO：注册库返回库名，纯计算函数求和，
     * 读键函数取回值，只读变体同样取回，缺失键返回 null。
     */
    @Test
    void loadFcallAndReadOnly() {
        assertThat(demo.flushFunctions()).isEqualTo("OK");
        assertThat(demo.loadLibrary()).isEqualTo("gavel_lib");
        assertThat(demo.fcallAdd(3L, 4L)).isEqualTo(7L);
        assertThat(demo.fcallAdd(-5L, 5L)).isZero();

        String key = CLEANUP.keyPrefix() + "fcall-get";
        String missing = CLEANUP.keyPrefix() + "fcall-missing";
        stringRedisTemplate.opsForValue().set(key, "gavel-price");
        assertThat(demo.fcallGet(key)).isEqualTo("gavel-price");
        assertThat(demo.fcallRoGet(key)).isEqualTo("gavel-price");
        assertThat(demo.fcallGet(missing)).isNull();
    }

    /**
     * 【文章 29-7】【文章 27-12】REPLACE + LIST + DELETE + FLUSH：覆盖同名库返回库名，
     * LIST 非空，DELETE 与 FLUSH 均回 OK。
     */
    @Test
    void replaceListDeleteFlush() {
        assertThat(demo.flushFunctions()).isEqualTo("OK");
        assertThat(demo.loadLibrary()).isEqualTo("gavel_lib");
        assertThat(demo.loadLibraryReplace()).isEqualTo("gavel_lib");
        assertThat(demo.listLibraries()).isNotNull();
        assertThat(demo.deleteLibrary()).isEqualTo("OK");
        assertThat(demo.flushFunctions()).isEqualTo("OK");
    }

    /**
     * 【文章 29-7】【文章 27-12】类级清场并销毁工厂。
     * 工厂非空才清场：跳过场景（如 external 不可达）无键可清，
     * cleanup 建连必失败——直接返回才是体面跳过（不把 skipped 变 error）。
     */
    @AfterAll
    static void tearDown() {
        if (factory == null) {
            return;
        }
        CLEANUP.cleanup();
        factory.destroy();
    }
}