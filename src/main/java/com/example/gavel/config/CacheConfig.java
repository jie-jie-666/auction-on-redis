package com.example.gavel.config;

import com.example.gavel.cache.CategoryService;
import com.example.gavel.common.RedisKeyConstants;
import com.example.gavel.common.TtlConstants;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.jsontype.impl.LaissezFaireSubTypeValidator;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.cache.BatchStrategies;
import org.springframework.data.redis.cache.RedisCacheConfiguration;
import org.springframework.data.redis.cache.RedisCacheManager;
import org.springframework.data.redis.cache.RedisCacheWriter;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.serializer.GenericJackson2JsonRedisSerializer;
import org.springframework.data.redis.serializer.RedisSerializationContext;
import org.springframework.data.redis.serializer.StringRedisSerializer;

import java.util.Map;

/**
 * 【文章 27-16】Spring Cache 装配：@EnableCaching + RedisCacheManager 按名 TTL。
 *
 * <p>四问框架：
 * <ul>
 *   <li><b>为什么用 Redis 做 Spring Cache 后端</b>：@Cacheable 的默认后端是
 *       本地 ConcurrentMapCacheManager——多实例各自持有、失效不联动、
 *       重启即空。换 RedisCacheManager 后缓存共享一份：任何实例
 *       @CacheEvict 删键，全体实例下次读都回源，失效全局生效。</li>
 *   <li><b>利用 Redis 的什么性质</b>：① 键空间共享（上述）；
 *       ② 每键独立 TTL——RedisCacheConfiguration.entryTtl 落到 SET EX，
 *       分类 1 小时长 TTL 换高命中率；③ 键名可前缀化——
 *       prefixCacheNameWith 让 Spring Cache 键并入全平台 gavel: 命名空间，
 *       redis-cli 树形折叠与 SCAN 按层清理对注解缓存同样有效。</li>
 *   <li><b>怎么实现</b>：@EnableCaching 注册 CacheInterceptor 等 AOP 基础设施
 *       （不开它 @Cacheable 只是摆设，注解被静默忽略——与 @EnableScheduling
 *       同款坑）；RedisCacheManager 以 defaultCacheConfig 为底，
 *       withInitialCacheConfigurations 按缓存名覆盖 TTL。
 *       值序列化 GenericJackson2Json（@class 指纹）与主力模板同方案，
 *       redis-cli 里缓存内容可读可审计。</li>
 *   <li><b>同等或更优替代</b>：Caffeine 本地缓存更快（纳秒级）但多实例
 *       一致性弱，可作为 L1 与 Redis L2 组合（两级缓存）——本平台
 *       分类读频率下 Redis 单级足够，引 Caffeine 需新依赖（pom 冻结）。
 *       手写 Cache-Aside（LotCacheService）控制力更强，注解式在
 *       纯查询缓存场景代码更省，两者按场景分工而非互相替代。</li>
 * </ul>
 *
 * <p>键名构成讲透：computePrefixWith(cacheName -> LOT_CATEGORY + cacheName + "::")
 * + key。例：gavel:lot:category:lotCategory::findAll。双冒号是 Spring Cache 的
 * 缓存名/键分隔约定；前缀让注解缓存与手写缓存同落 gavel:lot:category: 层，
 * 键空间审计无死角。为什么不用 prefixCacheNameWith+disableKeyPrefix：
 * prefixCacheNameWith(p) 把前缀设为 p（丢掉缓存名），disableKeyPrefix 又清空前缀，
 * 两者叠加键变裸 key；computePrefixWith 一个 lambda 同时保留 gavel 前缀与缓存名。
 *
 * <p><b>Windows 开发环境坑点（内嵌实例健康检查 503，勿误判为应用故障）</b>：
 * 在 Windows 本机用内嵌 redis 跑真启动冒烟时，/actuator/health 可能聚合 503、
 * redis 分量 DOWN，但应用读写完全正常。根因不在缓存层：Spring Boot Actuator 的
 * RedisReactiveHealthIndicator 用 java.util.Properties.load() 解析 INFO 回复，
 * Properties 格式把反斜杠当转义引导符——内嵌 redis 的 executable: 字段是
 * Windows 路径（含反斜杠），路径段以反斜杠加字母 u 开头时被误当 Unicode 转义解析，
 * 抛 Malformed Unicode encoding 异常，健康检查据此判 DOWN。生产不受影响：
 * Linux + Redis 8.2 的 INFO executable 是 POSIX 正斜杠路径，无转义歧义。
 * 正确看待：health 503 ≠ 缓存不可用，开发冒烟以「HTTP 可响应 + 真实读写」
 * 为准；不要为「修」它去改共享配置关闭健康检查——那是掩盖而非修复，
 * 真实健康证据应在云侧 Linux 环境采集。同款转义陷阱也存在于 Java 源码：
 * javac 对源码（含注释）做 Unicode 转义预处理，注释里写出反斜杠加 u
 * 序列同样编译失败（非法的 Unicode 转义）——本段刻意用文字描述规避。
 *
 * <p>★服务器配置（任务23）——maxmemory/淘汰策略/lazyfree：
 * 本类注解缓存用的 SET EX/SCAN/UNLINK 命令全部开箱即用无需额外配置；
 * 真正需要服务器侧配置的是内存治理"行为开关"（互引
 * deploy/redis-production.conf 与文章 27 ch18）：
 * <ul>
 *   <li><b>maxmemory</b>：默认 0=不限（64 位）——不设上限会吃满内存直到
 *       操作系统 OOM Killer 杀进程；模板设 128mb（按业务键规模压测后调整）。
 *       conf/CONFIG SET 两态皆可（运行时改重启丢失，可 CONFIG REWRITE 回写）。</li>
 *   <li><b>maxmemory-policy</b>：默认 noeviction——内存满写报 OOM 读却正常
 *       （迷惑性故障）。模板设 volatile-lru：本服务是混合负载，缓存键
 *       （本类 entryTtl 全带 TTL）可淘汰（未命中回源重建即可），无 TTL 的
 *       锁/队列键免淘汰——allkeys-lru 会把不可再生键一并淘汰（互斥失效/
 *       任务丢失），完整权衡见 redis-production.conf 的 maxmemory-policy 段。
 *       conf/CONFIG SET 两态皆可。</li>
 *   <li><b>lazyfree-lazy-eviction/expire yes</b>：默认 no——淘汰/过期大键
 *       同步释放阻塞主线程秒级；设 yes 挪后台线程（UNLINK 命令本身恒异步，
 *       不受开关影响）。模板三件套 yes 在位。conf/CONFIG SET 两态皆可。</li>
 * </ul>
 */
@Configuration
@EnableCaching
public class CacheConfig {

    /**
     * 【文章 27-16】缓存管理器：默认配置 + 按缓存名 TTL 覆盖。
     *
     * <p>参数逐个讲作用：
     * <ul>
     *   <li>RedisCacheConfiguration.defaultCacheConfig()：起点模板，
     *       后续每个 with 都返回新实例（不可变配置对象，链式安全）；</li>
     *   <li>entryTtl(CATEGORY)：默认 1 小时——未单独配置的缓存名落此值；</li>
     *   <li>serializeKeysWith(StringRedisSerializer)：键可读，SCAN/CLI 友好；</li>
     *   <li>serializeValuesWith(GenericJackson2Json)：值 JSON + @class 指纹，
     *       与 RedisConfig 主力模板同方案（见 jsonSerializer 注释）；</li>
     *   <li>computePrefixWith(cacheName -> LOT_CATEGORY + cacheName + "::")：
     *       自定义键前缀函数——键全名 = gavel:lot:category: + 缓存名 + :: + key。
     *       为什么不用 prefixCacheNameWith + disableKeyPrefix：前者设前缀为
     *       LOT_CATEGORY（丢掉缓存名），后者又把前缀清成空串——两者叠加
     *       最终键变成裸 key（如 "findAll"），既丢 gavel 命名空间又丢缓存名，
     *       多缓存名还会互盖。computePrefixWith 一个函数同时保留
     *       gavel 前缀与缓存名，未来新增缓存名自动带各自名字不串。</li>
     *   <li>缓存 null 默认开启（allowNullValues 缺省 true）：查无结果也写占位，
     *       防穿透（Spring 内部以 NullValue 序列化，读回还原为 null）。
     *       注意 API 形态：只有退出开关 disableCachingNullValues()，
     *       没有"开启"方法——默认即开启，不调退出开关就是防穿透形态。</li>
     * </ul>
     *
     * <p>withInitialCacheConfigurations：按缓存名覆盖——lotCategory 显式
     * 给 CATEGORY TTL（当前与默认同值，显式声明是为了"改默认不串分类"：
     * 未来新增缓存名改默认 TTL 时，分类策略不受牵连）。
     * transactionAware 不开：本平台缓存写不参与 DB 事务（先更库再删缓存
     * 是业务时序，不是事务绑定），开了反而把删缓存推迟到事务提交后，
     * 拉长不一致窗口。
     *
     * <p>★cacheWriter 显式配 BatchStrategies.scan(...)（任务28 云侧实测生产修正）：
     * @CacheEvict(allEntries=true) 要删掉一个缓存名下的全部键，得先枚举
     * "前缀::*"匹配的所有键。builder(connectionFactory) 默认装配的
     * RedisCacheWriter 用 BatchStrategies.keys()——发 KEYS 前缀* 一次性全量
     * 枚举。KEYS 是 O(N) 阻塞命令（遍历期间所有其他命令排队），托管云
     * Redis 普遍直接禁用（云 8.2 实测回 ERR unknown command 'KEYS'），
     * 默认策略在云上一执行整缓存清除就炸。BatchStrategies.scan(batchSize)
     * 改用 SCAN 渐进游标枚举（每批 O(1)，命令间隙其他请求正常执行），
     * 枚举结果与删除语义完全等价，只是不碰 KEYS 禁令。batchSize 是每批
     * SCAN 的 COUNT 提示（服务端约略返回该数，非精确条数）：取 100 平衡
     * 往返次数与单批阻塞时长。本地内嵌 5.0 两策略都支持，行为不变。
     * （API 核实：3.5 的工厂在复数类 BatchStrategies，scan 需显式批大小
     * 参数且断言 >0；BatchStrategy 本身只是 cleanCache 函数式接口。）
     */
    @Bean
    public RedisCacheManager cacheManager(RedisConnectionFactory connectionFactory) {
        RedisCacheConfiguration defaultConfig = RedisCacheConfiguration.defaultCacheConfig()
                .entryTtl(TtlConstants.CATEGORY)
                .serializeKeysWith(RedisSerializationContext.SerializationPair
                        .fromSerializer(new StringRedisSerializer()))
                .serializeValuesWith(RedisSerializationContext.SerializationPair
                        .fromSerializer(jsonSerializer()))
                .computePrefixWith(cacheName -> RedisKeyConstants.LOT_CATEGORY + cacheName + "::");
        // 缓存 null 默认开启（防穿透）：不调 disableCachingNullValues() 即保留占位能力

        // 显式 SCAN 枚举策略：覆盖 builder 默认的 KEYS 策略（云禁 KEYS，根因见方法 javadoc）。
        // nonLocking 与默认装配同款（无分布式锁开销），只换枚举命令 KEYS→SCAN；
        // 批大小 100：每批 SCAN COUNT 提示，平衡往返次数与单批阻塞时长
        return RedisCacheManager.builder(connectionFactory)
                .cacheWriter(RedisCacheWriter.nonLockingRedisCacheWriter(
                        connectionFactory, BatchStrategies.scan(100)))
                .cacheDefaults(defaultConfig)
                .withInitialCacheConfigurations(Map.of(
                        CategoryService.CACHE_NAME, defaultConfig.entryTtl(TtlConstants.CATEGORY)))
                .build();
    }

    /**
     * 【文章 27-16】JSON 值序列化器：与 RedisConfig 主力模板同方案。
     *
     * <p>为什么重复装配而不复用 RedisConfig 的私有方法：两配置类各自内聚，
     * 跨类引用私有方法不可行；方案一致性靠注释与测试钉死
     * （EntityJacksonRoundTripTest 覆盖同一序列化形态）。
     *
     * <p>四个设置各解决什么：JavaTimeModule + 关 WRITE_DATES_AS_TIMESTAMPS
     * 让 LocalDateTime 输出 ISO 文本（可读、跨语言）；FAIL_ON_UNKNOWN_PROPERTIES=false
     * 让类加字段后旧缓存仍可反序列化（平滑演进）；activateDefaultTyping NON_FINAL
     * 给非 final 业务类写 @class 指纹（读回还原具体类型，List 元素多态不丢）；
     * LaissezFaireSubTypeValidator 放行所有子类型——仅限"缓存全是自己写入的
     * 可信数据"场景，混入外部输入必须换白名单校验器（反序列化 gadget 风险）。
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
}