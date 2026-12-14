package com.example.gavel.demo.lua;

import com.example.gavel.support.EmbeddedRedisExtension;
import com.example.gavel.support.ExternalRedisGuard;
import com.example.gavel.support.TestKeyCleanup;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.protocol.ProtocolVersion;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.data.redis.connection.RedisPassword;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 【文章 29-3】【文章 27-12】【复杂】LuaScriptCacheDemo 的实测：把脚本缓存全链路钉死成
 * 可回归的断言。
 *
 * <p>验证什么：SCRIPT LOAD 返回的 SHA 与客户端 getSha1() 一致、EVALSHA 凭 SHA 执行、
 * SCRIPT EXISTS 查询存在性、SCRIPT FLUSH 后 EXISTS 为假且 EVALSHA 抛 NOSCRIPT、
 * DefaultRedisScript 自动回退 EVAL 成功并重新缓存。
 *
 * <p>为什么用专属实例：SCRIPT FLUSH 清空整个实例的脚本缓存，若在共享内嵌实例上跑
 * 会波及其他测试的 EVALSHA。故默认 profile 用纯 JUnit + EmbeddedRedisExtension 起一个
 * 类专属实例，手动构建 StringRedisTemplate 与被测 Demo，FLUSH 只影响本实例。
 *
 * <p>双模式路由（任务26）：external 模式扩展改发布云坐标（db15 + 密码），
 * 本类直连云实测。★FLUSH 语义边界：SCRIPT FLUSH 清的是脚本缓存（不删任何
 * 键数据，缓存可重建，后续 EVAL 自动重新缓存），与 FLUSHDB/FLUSHALL（数据
 * 清库，严禁对云执行）本质不同；云端目标是测试专属实例，无其他使用方。
 * 本类无版本守卫（SCRIPT 命令全版本可用），external 不可达的体面跳过由
 * @BeforeAll 首行 assumeExternalRedisAvailable 负责（否则建连报错变 error）。
 *
 * <p>接入方式：@ExtendWith(EmbeddedRedisExtension.class) 在 BeforeAll 写入坐标
 * （内嵌或云）；据此手动建 LettuceConnectionFactory（固定 RESP2，因内嵌 5.0.14
 * 无 HELLO，云 8.2 同样支持），密码/库号从系统属性跟随模式。
 * @AfterAll 清场并销毁工厂。本类不写键，CLEANUP 仅按协议保留。
 *
 * <p>【复杂】复杂点：①类专属内嵌实例——SCRIPT FLUSH 清空整个实例的
 * 脚本缓存，共享实例上跑会波及其他测试的 EVALSHA（生产共享 Redis 上
 * SCRIPT FLUSH 同样是危险操作）；②FLUSH 语义边界——清的是脚本缓存
 * 不删键数据，缓存可重建（后续 EVAL 自动重新缓存），与 FLUSHDB/
 * FLUSHALL（数据清库，严禁对云执行）本质不同；③纯 JUnit 手动建工厂
 * 不走 Spring 属性绑定，基类 @TestPropertySource 覆盖不到——显式
 * commandTimeout 30s（任务33 同款预算单一口径，防隐式默认 60s 随库
 * 版本漂移）；RESP2 固定（内嵌 5.0.14 无 HELLO）；④体面跳过双保险——
 * @BeforeAll 首行 assumeExternalRedisAvailable（不可达整类跳过而非建连
 * 报错变 error）+ @AfterAll 工厂判空（跳过场景无键可清，cleanup 建连
 * 必失败）；⑤NOSCRIPT 自动回退——DefaultRedisScript 先 EVALSHA 遇
 * NOSCRIPT 回退 EVAL 并重新缓存（生产脚本缓存被清后的自愈链路）。
 * 读者需注意：既有机制注释（专属实例/FLUSH 边界/timeout 固化段）是
 * 根因单一来源，本段只做复杂度索引；本类无版本守卫（SCRIPT 命令
 * 全版本可用）。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：脚本缓存全生命周期，对应 EVALSHA 带宽优化与
 *       NOSCRIPT 自愈机制：LOAD 返回 SHA 与客户端 getSha1() 一致；
 *       EVALSHA 凭 SHA 执行；EXISTS 查询；FLUSH 后 EXISTS 假且 EVALSHA
 *       抛 NOSCRIPT；自动回退 EVAL 成功并重新缓存。</li>
 *   <li><b>②怎么测</b>：纯 JUnit + EmbeddedRedisExtension 双模式路由
 *       （默认类专属内嵌，external 直连云 db15+密码）；手动建工厂
 *       （RESP2 + 显式 30s）；全链路单测试顺序断言（LOAD→SHA 一致→
 *       EXISTS 真→EVALSHA→FLUSH→EXISTS 假→NOSCRIPT→回退→EXISTS
 *       又真）；@AfterAll 判空后清场 + 销毁工厂。</li>
 *   <li><b>③为什么可以这样测</b>：专属实例是脚本缓存全局影响的隔离
 *       必要；SCRIPT FLUSH 不删数据且缓存可重建故对云专属实例合法；
 *       SHA 一致性是 SHA1 算法确定性事实；NOSCRIPT 文案是确定性契约；
 *       回退后 EXISTS 又真证明自愈链路闭环；显式超时固化防隐式默认值
 *       漂移（任务33 队头阻塞根因单一口径）；体面跳过不把 skipped
 *       变 error。</li>
 * </ul>
 */
@ExtendWith(EmbeddedRedisExtension.class)
class LuaScriptCacheDemoTest {

    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    private static LettuceConnectionFactory factory;
    private static LuaScriptCacheDemo demo;

    /**
     * 【文章 29-3】【文章 27-12】按模式装配模板与 Demo：默认起类专属内嵌，
     * external 直连云（不可达则首行假设整类跳过，不误报失败）。
     * 坐标/密码/库号取自扩展写入的系统属性；固定 RESP2 协议兼容内嵌 5.0.14。
     */
    @BeforeAll
    static void setUp() {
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
        demo = new LuaScriptCacheDemo(new StringRedisTemplate(factory));
    }

    /**
     * 【文章 29-3】【文章 27-12】脚本缓存全链路：LOAD→SHA 一致→EXISTS 真→EVALSHA→
     * FLUSH→EXISTS 假→EVALSHA 抛 NOSCRIPT→自动回退 EVAL→EXISTS 又真。
     */
    @Test
    void fullScriptCacheLifecycle() {
        String lua = "return 7";

        String sha = demo.load(lua);
        assertThat(sha).isEqualTo(demo.clientSha(lua));
        assertThat(demo.exists(sha)).isTrue();
        assertThat(demo.evalSha(sha)).isEqualTo(7L);

        demo.flush();
        assertThat(demo.exists(sha)).isFalse();
        assertThatThrownBy(() -> demo.evalSha(sha))
                .rootCause()
                .hasMessageContaining("NOSCRIPT");

        assertThat(demo.executeAutoFallback(lua)).isEqualTo(7L);
        assertThat(demo.exists(sha)).isTrue();
    }

    /**
     * 【文章 29-3】【文章 27-12】类级清场并销毁工厂。
     * 工厂非空才清场：@BeforeAll 假设跳过时 @AfterAll 仍会执行，
     * 此时目标不可达，cleanup 建连必失败——跳过场景无键可清，
     * 直接返回才是体面跳过（不把 skipped 变成 AfterAll error）。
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