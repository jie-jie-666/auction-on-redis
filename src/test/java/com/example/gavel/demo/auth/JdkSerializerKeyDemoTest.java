package com.example.gavel.demo.auth;

import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.TestKeyCleanup;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【文章 27-16】【复杂】JdkSerializerKeyDemo 反例测试：键二进制化三后果逐一实证。
 *
 * <p>验证什么（反例的验证闭环——缺陷必须可被测试证明，而非"听说有坑"）：
 * ①默认 JDK 序列化把键写成 0xAC 0xED 魔数开头的二进制流，与逻辑键名
 * 文本完全不同；②双模板数据分裂——StringRedisTemplate 与 JDK 模板
 * 写同一逻辑键名是两个物理键，互不命中、互相覆盖不了；③SCAN MATCH
 * 文本前缀* 永远扫不到二进制键（定向清理脚本失效），同前缀文本键
 * 扫得到（对照）；④字符串模板 delete(逻辑键名) 删不到二进制键，
 * 写入时的同一序列化器（demo.delete）才删得到。
 *
 * <p>清理纪律（本类是"清理失效"的活教材）：逻辑键名走 CLEANUP.keyPrefix()
 * （测试前缀），但二进制物理键 CLEANUP 的文本 SCAN 扫不到——必须
 * 静态 demo 桥接在 @AfterAll 逐键 demo.delete（同一序列化器拼物理键）；
 * 同逻辑名的文本物理键（分裂对照写入的）用字符串模板显式删；
 * CLEANUP.cleanup() 兜底扫残留文本键。三道防线缺一即残留。
 *
 * <p>语法机制：byte 是 signed——0xAC 即 -84，断言用 (byte) 0xAC 对齐
 * （直接写 0xAC 是 int 172，与 byte 比较恒不等，经典陷阱）；
 * RedisTemplate.scan(ScanOptions) 返回 Cursor（服务端游标资源），
 * try-with-resources 关闭；MATCH 是服务端对物理键字节的 glob 匹配，
 * 二进制键字节不以文本前缀开头故不命中。测试构造器显式 @Autowired。
 *
 * <p>【复杂】复杂点：①codec 陷阱——JDK 序列化把键写成 0xAC 0xED 魔数开头的
 * 二进制流，同一逻辑键名在双模板下是两个物理键（数据静默分裂），SCAN MATCH
 * 文本前缀永远扫不到二进制键（定向清理脚本失效）；②Java byte 是 signed，
 * 断言必须 (byte) 0xAC 对齐（直接写 0xAC 是 int 172，与 byte 比较恒不等）；
 * ③清理失效活教材——二进制物理键逃过文本 SCAN，@AfterAll 必须三道防线
 * （demo.delete 同序列化器逐键删 + cleanupTemplate 删同逻辑名文本物理键 +
 * CLEANUP.cleanup() 兜底），缺一即残留；④Cursor 是服务端游标资源，
 * try-with-resources 关闭。读者需注意：本类的清理编排本身就是教材的一部分——
 * 反例的缺陷（清理失效）会反噬测试自身的隔离纪律。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：JDK 默认键序列化器把键二进制化的三后果反例实证
 *       （魔数字节流≠逻辑键名文本、双模板数据分裂、SCAN/DELETE 文本路径
 *       全部失效），对应多模板共存冻结契约下最隐蔽的 codec 陷阱。</li>
 *   <li><b>②怎么测</b>：真实 Redis（AbstractEmbeddedRedisTest 双模式路由）+
 *       容器 demo 与 stringRedisTemplate（@Qualifier 消歧）；(byte) 0xAC/0xED
 *       魔数断言 + 双模板交叉写读断言链（互不命中、互相覆盖不了）+ SCAN
 *       文本键/二进制键对照 + 字符串 delete false 对照 demo.delete 生效；
 *       逻辑键名 CLEANUP.keyPrefix()（runId）+ UUID 后缀防撞并登记
 *       LOGICAL_KEYS，@AfterAll 静态桥接三道防线清场。</li>
 *   <li><b>③为什么可以这样测</b>：MATCH 是服务端对物理键字节的 glob 匹配——
 *       同前缀文本键扫得到而二进制键扫不到的对照，证明问题在键字节形态
 *       而非 SCAN 本身；清理必须用写入时同一序列化器拼物理键，这是反例
 *       自证的闭环（缺陷可被测试证明，而非"听说有坑"）；byte signed 是
 *       Java 语言事实；runId+UUID 保证多人/多次运行互不踩踏。</li>
 * </ul>
 */
class JdkSerializerKeyDemoTest extends AbstractEmbeddedRedisTest {

    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    /** 自追踪逻辑键名：@AfterAll 双序列化器各删一遍（二进制+文本物理键） */
    private static final List<String> LOGICAL_KEYS = new ArrayList<>();

    /** @AfterAll 静态清理的 demo 桥接（构造器赋值，容器单例幂等） */
    private static JdkSerializerKeyDemo demoBridge;

    /** @AfterAll 静态清理的模板桥接（删同逻辑名的文本物理键） */
    private static StringRedisTemplate cleanupTemplate;

    private final JdkSerializerKeyDemo demo;
    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 27-16】构造器注入：@Autowired 显式标注，@Qualifier 消歧字符串模板 */
    @Autowired
    JdkSerializerKeyDemoTest(JdkSerializerKeyDemo demo,
                             @Qualifier("stringRedisTemplate") StringRedisTemplate stringRedisTemplate) {
        this.demo = demo;
        this.stringRedisTemplate = stringRedisTemplate;
        demoBridge = demo;
        cleanupTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 27-16】后果①：键字节以 JDK 流魔数开头，不是逻辑键名文本。
     *
     * <p>业务作用：redis-cli/GUI 里键名乱码的根源实证——物理键是
     * Java 序列化流（STREAM_MAGIC 0xACED 大端两字节），逻辑键名
     * 只是流里承载的字符串对象。断言魔数 + 字节序列不等于 UTF-8
     * 文本 + 长度大于文本（序列化流有协议头开销）。
     */
    @Test
    void keyBytesStartWithJdkMagicNotPlainText() {
        String key = newLogicalKey("magic");
        byte[] keyBytes = demo.writeWithDefaultJdkSerializer(key, "demo-value");

        assertThat(keyBytes).isNotNull();
        assertThat(keyBytes[0]).isEqualTo((byte) 0xAC);
        assertThat(keyBytes[1]).isEqualTo((byte) 0xED);
        assertThat(keyBytes).isNotEqualTo(key.getBytes(StandardCharsets.UTF_8));
        assertThat(keyBytes.length).isGreaterThan(key.getBytes(StandardCharsets.UTF_8).length);
    }

    /**
     * 【文章 27-16】后果②：双模板同逻辑键名=两个物理键，数据静默分裂。
     *
     * <p>业务作用：多模板共存（冻结契约）最隐蔽的坑——业务代码以为
     * 在读写同一个键，实际字符串模板与 JDK 模板各写各的物理键。
     * 断言链：demo 写入后字符串模板 hasKey=false/get=null（互不命中）；
     * 字符串模板再写同名键，demo.readBack 仍是旧值（互相覆盖不了）、
     * 字符串模板读到自己的新值——两份数据并存，静默分裂。
     */
    @Test
    void dualTemplatesWriteSameLogicalKeyAsTwoPhysicalKeys() {
        String key = newLogicalKey("split");
        demo.writeWithDefaultJdkSerializer(key, "jdk-value");

        assertThat(stringRedisTemplate.hasKey(key)).isFalse();
        assertThat(stringRedisTemplate.opsForValue().get(key)).isNull();
        assertThat(demo.readBack(key)).isEqualTo("jdk-value");

        stringRedisTemplate.opsForValue().set(key, "text-value");
        assertThat(demo.readBack(key)).isEqualTo("jdk-value");
        assertThat(stringRedisTemplate.opsForValue().get(key)).isEqualTo("text-value");
    }

    /**
     * 【文章 27-16】后果③：SCAN MATCH 文本前缀扫不到二进制键，文本键扫得到。
     *
     * <p>业务作用：定向清理脚本失效的实证——MATCH 是服务端对物理键
     * 字节的 glob 匹配，二进制键以 0xAC 0xED 开头不以文本前缀开头，
     * 永远不命中；残留键静默堆积。同前缀文本键（字符串模板写入）
     * 正常命中，对照证明不是 SCAN 本身的问题而是键字节形态的问题。
     * Cursor try-with-resources 关闭（游标是服务端资源）。
     */
    @Test
    void scanFindsTextKeyButNeverBinaryKey() {
        String prefix = CLEANUP.keyPrefix();
        String binaryKey = newLogicalKey("scan-binary");
        String textKey = prefix + "scan-text-" + UUID.randomUUID();
        LOGICAL_KEYS.add(textKey);
        demo.writeWithDefaultJdkSerializer(binaryKey, "v");
        stringRedisTemplate.opsForValue().set(textKey, "v");

        List<String> scanned = new ArrayList<>();
        try (Cursor<String> cursor = stringRedisTemplate.scan(
                ScanOptions.scanOptions().match(prefix + "*").count(200).build())) {
            cursor.forEachRemaining(scanned::add);
        }
        assertThat(scanned).contains(textKey).doesNotContain(binaryKey);
    }

    /**
     * 【文章 27-16】后果④：字符串模板删不到二进制键，同序列化器才删得到。
     *
     * <p>业务作用：清理必须用写入时的同一序列化器拼物理键——
     * stringRedisTemplate.delete(逻辑键名) 删的是文本物理键（不存在，
     * 返回 false），二进制键原样存活；demo.delete（JDK 序列化器拼键）
     * 才真正删掉。这正是 @AfterAll 清理要双管齐下的原因。
     */
    @Test
    void stringDeleteMissesBinaryKeyDemoDeleteHits() {
        String key = newLogicalKey("delete");
        demo.writeWithDefaultJdkSerializer(key, "v");

        assertThat(stringRedisTemplate.delete(key)).isFalse();
        assertThat(demo.readBack(key)).isEqualTo("v");

        demo.delete(key);
        assertThat(demo.readBack(key)).isNull();
    }

    // ==================== 辅助与清理 ====================

    /**
     * 【文章 27-16】生成测试前缀逻辑键名并登记追踪：CLEANUP.keyPrefix()
     * 含 runId（多人/多次运行互不踩踏），后缀区分用途 + UUID 防撞。
     */
    private static String newLogicalKey(String purpose) {
        String key = CLEANUP.keyPrefix() + purpose + "-" + UUID.randomUUID();
        LOGICAL_KEYS.add(key);
        return key;
    }

    /**
     * 【文章 27-16】类级清场（三道防线）：①demo.delete 逐键删二进制
     * 物理键（CLEANUP 文本 SCAN 对它们无效——反例本身的清理失效）；
     * ②字符串模板删同逻辑名的文本物理键（分裂对照写入的）；
     * ③CLEANUP.cleanup() 兜底扫测试前缀残留文本键。
     */
    @AfterAll
    static void cleanupKeys() {
        if (demoBridge != null) {
            for (String key : LOGICAL_KEYS) {
                demoBridge.delete(key);
                cleanupTemplate.delete(key);
            }
        }
        LOGICAL_KEYS.clear();
        CLEANUP.cleanup();
    }
}