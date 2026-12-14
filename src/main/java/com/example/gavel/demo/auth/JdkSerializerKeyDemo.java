package com.example.gavel.demo.auth;

import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.serializer.JdkSerializationRedisSerializer;
import org.springframework.stereotype.Component;

/**
 * 【文章 27-16】反例演示：RedisTemplate 默认 JDK 序列化把键写成二进制。
 *
 * <p>【四问·是什么】一个刻意保留缺陷的演示组件（demo 包专用，本体代码
 * 严禁此写法）。手动 new 一个 RedisTemplate 只设连接工厂、不设任何
 * 序列化器，afterPropertiesSet 后键值全部走默认的
 * JdkSerializationRedisSerializer——本类用它写一个键，把序列化后的
 * 键字节返回给调用方观察，并提供读回/删除方法配套。
 *
 * <p>【四问·为什么需要它（反例的警示价值）】RedisTemplate 的默认序列化器
 * 是 JDK 序列化：键 "gavel:demo:key" 落库后不是这串文本，而是
 * 0xAC 0xED 魔数开头的 Java 序列化二进制流。三个直接后果：
 * ①redis-cli / GUI 里键名显示乱码，线上排查无从观察；
 * ②SCAN MATCH gavel:demo:* 按文本前缀匹配<b>永远扫不到</b>这些键——
 * 定向清理脚本失效，残留键静默堆积；
 * ③StringRedisTemplate（键走 StringRedisSerializer）与它写同一个
 * 逻辑键名，实际是两个不同的物理键，互不命中、互相覆盖不了，
 * 双模板共存时数据静默分裂。本反例让缺陷可被测试实证，
 * 而不是停留在"听说默认序列化有坑"。
 *
 * <p>【四问·替代方案】只列同等或更优：
 * <ol>
 *   <li><b>显式 StringRedisSerializer 键 + JSON 值</b>（更优，平台正解）：
 *       RedisConfig.redisTemplate 的装配——键是纯文本可 SCAN 可观察，
 *       值带 @class 指纹可还原类型。本反例存在的意义就是对照它。</li>
 *   <li><b>StringRedisTemplate</b>（更优，纯字符串场景）：键值全字符串，
 *       令牌/脚本/计数场景最直接，零序列化歧义。</li>
 * </ol>
 *
 * <p>【四问·边界与代价】JDK 序列化并非一无是处：它保留完整对象图
 * （循环引用/复杂继承），且不需要 Jackson 注解配合——但代价是
 * 载荷类必须 implements Serializable、二进制不可读、类演进后
 * serialVersionUID 变化即反序列化失败。键用它没有任何收益
 * （键本来就是字符串），值用它的代价平台已在 RedisConfig 类头讲透。
 * 本类不注册为业务 Bean 使用路径，仅供反例测试注入观察。
 *
 * <p>语法机制：RedisTemplate.afterPropertiesSet() 是 InitializingBean
 * 回调——手动 new 的模板必须显式调用它，否则 defaultSerializer 未装配，
 * 操作时抛 IllegalStateException（作为 @Bean 注册时 Spring 生命周期
 * 会代调，手动 new 不会）。键字节观察用同类显式实例的 serialize(key)
 * （模板 getKeySerializer() 返回通配符泛型，编译期不收 String，见字段注释）：
 * JDK 流以 0xAC 0xED（STREAM_MAGIC）开头，
 * 这是 Java 序列化协议的魔数，测试断言它实证"键已二进制化"。
 * 值用 String（实现了 Serializable）——若用 GavelUser 会直接抛
 * SerializationException（未实现 Serializable），那是另一个坑，
 * 本反例聚焦"键二进制化"单一变量。
 */
@Component
public class JdkSerializerKeyDemo {

    /** 刻意不设序列化器的模板：键值全走默认 JdkSerializationRedisSerializer（反例本体） */
    private final RedisTemplate<Object, Object> jdkTemplate;

    /**
     * 【文章 27-16】键字节观察器：与模板默认键序列化器<b>同一个类</b>的显式实例。
     * 为什么不直接调 jdkTemplate.getKeySerializer().serialize(key)：
     * 它返回 RedisSerializer&lt;?&gt;（通配符捕获），serialize(capture) 编译期
     * 不收 String——泛型边界陷阱。显式实例同类同字节，观察结果等价。
     */
    private final JdkSerializationRedisSerializer keyBytesSerializer = new JdkSerializationRedisSerializer();

    /**
     * 【文章 27-16】构造器注入连接工厂（RedisConfig 显式装配的 Lettuce 工厂），
     * 手动 new 模板并显式 afterPropertiesSet——复现"只设工厂不设序列化器"
     * 这一最常见的误装配形态。final 字段保证模板不可变。
     */
    public JdkSerializerKeyDemo(LettuceConnectionFactory connectionFactory) {
        RedisTemplate<Object, Object> template = new RedisTemplate<>();
        template.setConnectionFactory(connectionFactory);
        // 刻意不调 setKeySerializer/setValueSerializer：默认 JDK 序列化即反例主角
        template.afterPropertiesSet();
        this.jdkTemplate = template;
    }

    /**
     * 【文章 27-16】用默认 JDK 序列化写键值，返回键的序列化字节供观察。
     *
     * <p>业务作用（反例）：调用方传入逻辑键名（测试用 TestKeyCleanup 前缀），
     * 写入后返回的物理键字节以 0xAC 0xED 开头——与逻辑键名文本完全不同。
     * 后续 SCAN MATCH 文本前缀* 扫不到它，缺陷由此实证。
     *
     * <p>语法点：serialize 返回 byte[]；Java 序列化流魔数 STREAM_MAGIC
     * 高字节 0xAC、低字节 0xED（short 0xACED 按大端写出）。
     * byte 是 signed（0xAC 即 -84），测试断言用 (byte) 0xAC 对齐。
     */
    public byte[] writeWithDefaultJdkSerializer(String key, String value) {
        byte[] keyBytes = keyBytesSerializer.serialize(key);
        jdkTemplate.opsForValue().set(key, value);
        return keyBytes;
    }

    /**
     * 【文章 27-16】用同一 JDK 模板读回：物理键一致才能命中。
     *
     * <p>业务作用（反例对照）：本模板读得到自己写的键（序列化器一致），
     * 但 StringRedisTemplate 用同一逻辑键名读不到——物理键不同。
     * 测试两边对照实证"双模板数据分裂"。
     */
    public String readBack(String key) {
        return (String) jdkTemplate.opsForValue().get(key);
    }

    /**
     * 【文章 27-16】用同一 JDK 模板删除：清掉二进制物理键。
     *
     * <p>业务作用：反例键的清理必须用写入时的同一序列化器拼物理键，
     * 字符串模板 delete(逻辑键名) 删的是另一个物理键（删不到）。
     * 测试 @AfterAll 经本方法兜底清理，TestKeyCleanup 的文本 SCAN
     * 对二进制键无效——这正是反例要展示的清理失效。
     */
    public void delete(String key) {
        jdkTemplate.delete(key);
    }
}