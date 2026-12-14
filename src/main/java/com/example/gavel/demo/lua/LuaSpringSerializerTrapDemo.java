package com.example.gavel.demo.lua;

import com.example.gavel.common.RedisScripts;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.serializer.RedisSerializer;
import org.springframework.data.redis.serializer.StringRedisSerializer;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;

/**
 * 【文章 29-9】【文章 27-12】Spring 集成两件事：脚本参数序列化陷阱 + 把脚本外置成 .lua 资源。
 *
 * <p>为什么需要警惕序列化陷阱：RedisTemplate.execute(脚本, keys, args) 会用模板的"值序列化器"
 * 序列化 ARGV、用"键序列化器"序列化 KEYS。平台有两个模板——StringRedisTemplate（值=原始字符串）
 * 与 redisTemplate（值=GenericJackson2Json）。同一条"比较并删除"脚本，用字符串模板执行时
 * ARGV 是原始 token，能与 GET 的原始值相等；换成 JSON 模板执行，ARGV 被序列化成带双引号的
 * JSON 字符串 "token"，与 GET 的原始 token 永不相等——脚本静默返回 0，锁/令牌释放失败却无任何
 * 报错。这是最隐蔽的生产事故：逻辑值"看起来一样"，字节层面却差了一对引号。
 *
 * <p>机制：脚本载体是共享常量 RedisScripts.COMPARE_AND_DEL_SCRIPT（只读引用，绝不自写副本），
 * 结果类型 Long。GET 返回的是键里存的原样字节，ARGV 是调用方参数经模板值序列化器后的字节，
 * 脚本内 == 按字节精确比较。键序列化器两个模板都是 StringRedisSerializer，故键能对上，差异只在
 * ARGV。外置脚本经 ClassPathResource + setLocation 加载进 DefaultRedisScript，与 Java 解耦。
 *
 * <p>怎么实现：正确路径（字符串模板写+字符串模板执行）返回 1；错误令牌返回 0；陷阱路径（字符串
 * 模板写+JSON 模板执行）返回 0；argvBytesDifference 把两种序列化器的字节差异直接摆出来；
 * echoFromLuaResource 执行外置 .lua 验证资源加载。
 *
 * <p>同等或更优替代：分布式原语（锁/令牌/计数）一律用 StringRedisTemplate，保证键值与 ARGV 都是
 * 原始字符串、字节可比；对象缓存才用 JSON 模板。若必须用 JSON 模板执行比较类脚本，须让写入与
 * 比较走同一序列化器（同模板写、同模板执行），否则字节不一致。云侧事实：序列化是客户端行为，
 * 与服务端版本无关，8.2.13 同样适用。
 */
@Component
public class LuaSpringSerializerTrapDemo {

    private final StringRedisTemplate stringRedisTemplate;
    private final RedisTemplate<String, Object> jsonRedisTemplate;
    private final DefaultRedisScript<String> echoScript;

    /**
     * 【文章 29-9】【文章 27-12】构造器注入两个模板并加载外置脚本。
     * 字符串模板用于分布式原语；JSON 模板（@Qualifier 按名区分）用于制造序列化陷阱对照；
     * echoScript 从 classpath 的 .lua 资源加载，一次加载、全局复用。
     */
    public LuaSpringSerializerTrapDemo(StringRedisTemplate stringRedisTemplate,
                                       @Qualifier("redisTemplate") RedisTemplate<String, Object> jsonRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
        this.jsonRedisTemplate = jsonRedisTemplate;
        DefaultRedisScript<String> script = new DefaultRedisScript<>();
        script.setLocation(new ClassPathResource("scripts/lua/gavel_lua_demo_echo.lua"));
        script.setResultType(String.class);
        this.echoScript = script;
    }

    /**
     * 【文章 29-9】【文章 27-12】正确路径：字符串模板写 + 字符串模板执行比较并删除，值匹配返回 1。
     *
     * <p>写入与执行同用 StringRedisTemplate，键值与 ARGV 都是原始字节，GET==ARGV 成立，删键返回 1。
     * 这是分布式锁释放/令牌消费的标准姿势。
     *
     * @param key   锁/令牌键
     * @param token 持有者标识（写入值与期望值一致）
     * @return 1（匹配并删除）
     */
    public Long releaseWithMatchingToken(String key, String token) {
        stringRedisTemplate.opsForValue().set(key, token);
        return stringRedisTemplate.execute(RedisScripts.COMPARE_AND_DEL_SCRIPT, List.of(key), token);
    }

    /**
     * 【文章 29-9】【文章 27-12】期望值不符：字符串模板执行，传入错误令牌返回 0，键保留。
     *
     * @param key    锁/令牌键
     * @param stored 实际写入的值
     * @param wrong  传入的错误期望值
     * @return 0（不匹配，不删除）
     */
    public Long releaseWithWrongToken(String key, String stored, String wrong) {
        stringRedisTemplate.opsForValue().set(key, stored);
        return stringRedisTemplate.execute(RedisScripts.COMPARE_AND_DEL_SCRIPT, List.of(key), wrong);
    }

    /**
     * 【文章 29-9】【文章 27-12】序列化陷阱：字符串模板写入 + JSON 模板执行，逻辑值相同却返回 0。
     *
     * <p>键值用字符串模板写成原始 token；执行却换 JSON 模板，ARGV[1] 被序列化成带引号的 "token"。
     * GET 返回原始 token，与带引号的 ARGV 按字节比较不相等，脚本走 else 返回 0——锁没被释放，
     * 且全程无异常。这正是"换错模板静默失败"的陷阱。
     *
     * @param key   锁/令牌键
     * @param token 持有者标识（写入与执行传同一个逻辑值）
     * @return 0（陷阱：ARGV 被 JSON 加引号，与原始 GET 不等，未删除）
     */
    public Long jsonTemplateSilentlyFailsRelease(String key, String token) {
        stringRedisTemplate.opsForValue().set(key, token);
        return jsonRedisTemplate.execute(RedisScripts.COMPARE_AND_DEL_SCRIPT, List.of(key), token);
    }

    /**
     * 【文章 29-9】【文章 27-12】把陷阱根因摆到字节层面：同一个值经两种序列化器的字节差异。
     *
     * <p>StringRedisSerializer 原样输出 token；JSON 序列化器输出带双引号的 "token"（String 是
     * final 类，NON_FINAL 默认 typing 不加 @class，但仍是 JSON 字符串字面量）。多出的这对引号
     * 就是比较失败的根因。
     *
     * @param value 待序列化的值
     * @return 形如 token|"token"（竖线分隔两种序列化器的输出）
     */
    @SuppressWarnings("unchecked")
    public String argvBytesDifference(String value) {
        byte[] stringBytes = new StringRedisSerializer().serialize(value);
        RedisSerializer<Object> jsonSerializer = (RedisSerializer<Object>) jsonRedisTemplate.getValueSerializer();
        byte[] jsonBytes = jsonSerializer.serialize(value);
        return new String(stringBytes, StandardCharsets.UTF_8) + "|" + new String(jsonBytes, StandardCharsets.UTF_8);
    }

    /**
     * 【文章 29-9】【文章 27-12】执行外置 .lua 资源脚本：回显参数，验证资源加载成功。
     *
     * <p>脚本来自 classpath:scripts/lua/gavel_lua_demo_echo.lua，经 setLocation 加载。
     * 用字符串模板执行，ARGV[1] 是原始字符串，脚本原样回显。
     *
     * @param value 传入的参数
     * @return 原样回显的 value
     */
    public String echoFromLuaResource(String value) {
        return stringRedisTemplate.execute(echoScript, Collections.emptyList(), value);
    }
}