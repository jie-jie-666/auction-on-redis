package com.example.gavel.config;

import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.jsontype.impl.LaissezFaireSubTypeValidator;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.api.StatefulConnection;
import io.lettuce.core.protocol.ProtocolVersion;
import org.apache.commons.pool2.impl.GenericObjectPoolConfig;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.data.redis.LettuceClientConfigurationBuilderCustomizer;
import org.springframework.boot.autoconfigure.data.redis.RedisProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisPassword;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.connection.lettuce.LettucePoolingClientConfiguration;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.serializer.GenericJackson2JsonRedisSerializer;
import org.springframework.data.redis.serializer.StringRedisSerializer;
import org.springframework.util.StringUtils;

import java.time.Duration;

/**
 * 【文章 27-16】Redis 序列化与连接装配：整个平台访问 Redis 的统一底座。
 *
 * <p>业务作用：拍品详情缓存、出价排行榜、关注清单、签到、UV 等所有模块
 * 都通过这里定义的两个模板读写 Redis。序列化方案一旦定错（如默认 JDK 序列化），
 * 后续所有模块的缓存数据都会变成不可读的二进制，返工成本极高，所以必须在骨架期一次做对。
 *
 * <p>为什么禁用 RedisTemplate 默认的 JdkSerializationRedisSerializer：
 * <ol>
 *   <li>二进制不可读：redis-cli GET 出来是乱码，排查线上问题无法直接观察缓存内容；</li>
 *   <li>跨语言不兼容：JDK 序列化字节流只有 Java 能解，其他语言的服务无法共享这份缓存；</li>
 *   <li>类变更反序列化失败：字段增删导致 serialVersionUID 变化后，旧缓存直接抛
 *       InvalidClassException，发布即故障。JSON 文本 + 忽略未知字段则天然向前兼容。</li>
 * </ol>
 *
 * <p>双模板共存：{@code RedisTemplate<String,Object>}（JSON 值，存对象）与
 * {@code StringRedisTemplate}（纯字符串，计数器/分布式原语/原始 JSON 观察），
 * 注入点用 {@code @Qualifier} 按名区分，避免歧义。
 *
 * <p>连接工厂决策：显式声明 LettuceConnectionFactory。Redisson starter 的自动装配
 * 默认会以 RedissonConnectionFactory 接管 Spring Data Redis 连接（它声明在
 * RedisAutoConfiguration 之前），这里显式提供 Lettuce 工厂后，Redisson 的
 * {@code @ConditionalOnMissingBean(RedisConnectionFactory.class)} 条件退让——
 * 模板/会话走 Lettuce（RESP2 固定），分布式对象走 RedissonClient，两条通道各司其职。
 *
 * <p>★服务器配置（任务23）——连接底座依赖的服务端开关（互引
 * deploy/redis-production.conf 与文章 27 ch18；GET/SET 等命令本身开箱即用
 * 无需额外配置）：
 * <ul>
 *   <li><b>maxmemory 128mb + maxmemory-policy volatile-lru</b>：默认 0=不限/
 *       noeviction——不设上限 OOM Killer 杀进程；默认策略内存满写报 OOM
 *       读却正常。volatile-lru 只淘汰带 TTL 键（缓存键），无 TTL 锁/队列键
 *       免淘汰（混合负载权衡见 conf 的 maxmemory-policy 段）。
 *       conf/CONFIG SET 两态皆可。</li>
 *   <li><b>lazyfree-lazy-eviction/expire/server-del yes</b>：默认 no——淘汰/
 *       过期/隐式覆盖大键同步释放阻塞主线程；模板三件 yes 挪后台线程。
 *       conf/CONFIG SET 两态皆可。</li>
 *   <li><b>databases 16</b>：默认 16（db0-15）——external 测试 db15 隔离前提；
 *       改小 SELECT 15 报错；仅 conf＋重启可改（运行时不可改）；Cluster 仅
 *       db0，多 db 隔离与集群化不可兼得。</li>
 *   <li><b>requirepass/bind/protected-mode</b>：安全三件套见 conf 网络段——
 *       本工厂 password 来自 spring.data.redis.password，与服务端 requirepass
 *       配套；conf＋重启（或 CONFIG SET requirepass 运行时）。</li>
 * </ul>
 */
@Configuration
public class RedisConfig {

    /**
     * 【文章 27-16】Lettuce 协议版本定制器：强制 RESP2。
     *
     * <p>为什么需要（任务23 版本事实纠正，Alex 官方核实＋本地字节码实证）：
     * Lettuce 6.6 默认协议是 RESP3（ClientOptions.DEFAULT_PROTOCOL_VERSION=
     * ProtocolVersion.newestSupported()，javap 实证）——默认模式连接时发
     * HELLO 3 握手，遇 ERR unknown command/NOPROTO 才经 RedisHandshake
     * fallbackToResp2 回退 RESP2。而测试侧 embedded-redis 在 Windows 内置
     * redis-server 5.0.14，根本不认识 HELLO，默认模式会走"握手失败→回退"弯路。
     * ★显式 protocolVersion(RESP2) 根本不发送 HELLO（非回退）——直接以
     * RESP2 建连，实测 5.0.14 对 HELLO 3/HELLO 2 均回 -ERR unknown command，
     * 显式 RESP2 定向测试全绿。固定 RESP2 后 5.0.14（测试）与 8.2.13（云端）
     * 两端通吃——RESP2 是所有 Redis 版本都支持的基线协议，功能上对本平台
     * 完全够用（Redis 6+ 服务端每连接默认也仍是 RESP2，需客户端 HELLO 3 才切）。
     *
     * <p>语法机制：LettuceClientConfigurationBuilderCustomizer 是 Boot 提供的回调接口，
     * 这里把它注册为 Bean，由下方 redisConnectionFactory 在构建连接配置时逐一应用。
     */
    @Bean
    public LettuceClientConfigurationBuilderCustomizer resp2ProtocolCustomizer() {
        return builder -> builder.clientOptions(ClientOptions.builder()
                .protocolVersion(ProtocolVersion.RESP2)
                .build());
    }

    /**
     * 【文章 27-16】Lettuce 连接工厂：从 spring.data.redis.* 属性构建单机连接 + 连接池。
     *
     * <p>业务作用：所有模板与 Spring Session 的物理连接来源。显式声明它还有第二个目的——
     * 让 Redisson 自动装配的连接工厂退让（见类注释），保证 RESP2 定制器真正生效。
     *
     * <p>语法机制：方法参数由 Spring 自动注入——RedisProperties 是 Boot 对
     * spring.data.redis.* 的类型安全绑定；ObjectProvider 是"延迟/可选注入"容器，
     * 这里收集所有定制器 Bean 并按 @Order 排序应用，与 Boot 官方自动装配的行为一致。
     * 连接池必须用 LettucePoolingClientConfiguration（而不是普通 LettuceClientConfiguration），
     * 且类路径要有 commons-pool2，否则 yml 里的 lettuce.pool 配置是无效摆设。
     */
    @Bean
    public LettuceConnectionFactory redisConnectionFactory(
            RedisProperties properties,
            ObjectProvider<LettuceClientConfigurationBuilderCustomizer> customizers) {

        // 单机模式连接坐标：host/port/database/password 全部来自外部化配置，
        // 切 external/prod profile 时无需改一行代码
        RedisStandaloneConfiguration standalone = new RedisStandaloneConfiguration();
        standalone.setHostName(properties.getHost());
        standalone.setPort(properties.getPort());
        standalone.setDatabase(properties.getDatabase());
        if (StringUtils.hasText(properties.getPassword())) {
            standalone.setPassword(RedisPassword.of(properties.getPassword()));
        }

        // 连接池参数：max-active 上限、max-idle 空闲保留、min-idle 预热、max-wait 借连接等待。
        // 不配池时 Lettuce 单连接共享虽也能跑，但阻塞命令（BLPOP 等）会卡住整条连接。
        // 泛型必须是 StatefulConnection<?,?>：池里借还的对象是 Lettuce 有状态连接，
        // 写成 Object 会编译不过——这是 LettucePoolingClientConfiguration 的签名约束
        GenericObjectPoolConfig<StatefulConnection<?, ?>> pool = new GenericObjectPoolConfig<>();
        RedisProperties.Pool poolProps = properties.getLettuce().getPool();
        if (poolProps != null) {
            pool.setMaxTotal(poolProps.getMaxActive());
            pool.setMaxIdle(poolProps.getMaxIdle());
            pool.setMinIdle(poolProps.getMinIdle());
            if (poolProps.getMaxWait() != null) {
                pool.setMaxWait(poolProps.getMaxWait());
            }
        }

        LettucePoolingClientConfiguration.LettucePoolingClientConfigurationBuilder builder =
                LettucePoolingClientConfiguration.builder()
                        .poolConfig(pool)
                        .commandTimeout(properties.getTimeout() != null
                                ? properties.getTimeout() : Duration.ofSeconds(5));
        if (properties.getLettuce().getShutdownTimeout() != null) {
            builder.shutdownTimeout(properties.getLettuce().getShutdownTimeout());
        }
        // 应用全部定制器（含上面的 RESP2 固定），顺序与 Boot 自动装配一致
        customizers.orderedStream().forEach(customizer -> customizer.customize(builder));

        return new LettuceConnectionFactory(standalone, builder.build());
    }

    /**
     * 【文章 27-16】JSON 值序列化器：对象 ↔ JSON 文本，带 @class 类型指纹。
     *
     * <p>语法机制：GenericJackson2JsonRedisSerializer 默认会在 JSON 里写入
     * {@code "@class":"全限定类名"}，反序列化据此还原具体类型（多态支持）。
     * 传入自定义 ObjectMapper 时该指纹机制需自行开启：activateDefaultTyping
     * 用 NON_FINAL 级别——非 final 的业务类带 @class，而 String/LocalDateTime 等
     * final 类不包裹（否则 java.time 会被拆成数组，可读性尽失）。
     *
     * <p>JavaTimeModule + 关闭 WRITE_DATES_AS_TIMESTAMPS：让 LocalDateTime 输出
     * "2027-06-01T10:00:00" 这样的 ISO 文本而不是 epoch 数组，人可读且跨语言通用。
     * FAIL_ON_UNKNOWN_PROPERTIES=false：类加字段后旧 JSON 仍能反序列化，缓存平滑演进。
     *
     * <p>安全边界：LaissezFaireSubTypeValidator 放行所有子类型，只适用于
     * "Redis 里全是自己写入的可信数据"的内部缓存场景；若缓存可能混入外部输入，
     * 必须换用白名单校验器，否则存在反序列化 gadget 风险。
     */
    private GenericJackson2JsonRedisSerializer jsonSerializer() {
        ObjectMapper mapper = new ObjectMapper();
        mapper.registerModule(new JavaTimeModule());
        mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        mapper.configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
        mapper.activateDefaultTyping(
                LaissezFaireSubTypeValidator.instance,
                ObjectMapper.DefaultTyping.NON_FINAL,
                JsonTypeInfo.As.PROPERTY);
        return new GenericJackson2JsonRedisSerializer(mapper);
    }

    /**
     * 【文章 27-16】主力模板：key 用字符串、value 用 JSON。
     *
     * <p>业务作用：拍品详情、场次索引、关注清单等"对象型"缓存的统一读写入口。
     * key/hashKey 用 StringRedisSerializer 保证 redis-cli 里键名可读可 SCAN；
     * value/hashValue 用 JSON 序列化器保证值可读、跨语言、类演进安全。
     *
     * <p>afterPropertiesSet 必调：它校验连接工厂与序列化器齐备并初始化内部状态，
     * 漏调会在首次操作时抛 IllegalStateException("template not initialized")。
     * 作为 @Bean 时 Spring 生命周期也会回调一次，这里显式调用是为了让
     * "手动 new 模板"的用法（如纯 JUnit 场景）同样安全。
     */
    @Bean
    public RedisTemplate<String, Object> redisTemplate(LettuceConnectionFactory connectionFactory) {
        RedisTemplate<String, Object> template = new RedisTemplate<>();
        template.setConnectionFactory(connectionFactory);
        StringRedisSerializer keySerializer = new StringRedisSerializer();
        GenericJackson2JsonRedisSerializer valueSerializer = jsonSerializer();
        template.setKeySerializer(keySerializer);
        template.setHashKeySerializer(keySerializer);
        template.setValueSerializer(valueSerializer);
        template.setHashValueSerializer(valueSerializer);
        template.afterPropertiesSet();
        return template;
    }

    /**
     * 【文章 27-16】字符串模板：key/value 全字符串，显式声明供 @Qualifier 双模板共存。
     *
     * <p>业务作用：INCR 计数（UV/签到）、SETNX 幂等占位、ZSET 排行榜、
     * 以及"直接观察 JSON 原文"的调试场景。StringRedisTemplate 内部固定
     * StringRedisSerializer，与 JSON 模板互不干扰；若只声明一个模板，
     * 注入点会因类型歧义或序列化器不匹配而报错或写坏数据。
     */
    @Bean
    public StringRedisTemplate stringRedisTemplate(LettuceConnectionFactory connectionFactory) {
        return new StringRedisTemplate(connectionFactory);
    }
}