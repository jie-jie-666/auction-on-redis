package com.example.gavel.messaging;

import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.RequiresRedisVersion;
import com.example.gavel.support.TestKeyCleanup;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【文章 27-8】【复杂】DealStreamService 镜像测试：消费组 + PEL + 确认 + 认领全链路。
 *
 * <p>验证什么：
 * <ol>
 *   <li>ensureGroup 幂等（BUSYGROUP 吞掉）：多实例启动都调不报错；</li>
 *   <li>XADD → XREADGROUP → XACK 正路径：消费即确认，PEL 清零；
 *       BLOCK 超时无消息返回空列表（正常分支）；</li>
 *   <li>★崩溃恢复核心场景：消费者 A 读走不 ack（模拟崩溃）→
 *       消息滞留 PEL（pendingCount=1、pendingIds 可查）→ 消费者 B
 *       XCLAIM minIdle=0 认领并确认 → PEL 清零，消息不丢；</li>
 *   <li>XAUTOCLAIM 自动认领（≥6.2 守卫）：省去先查 id 再认领两步；</li>
 *   <li>XACKDEL/XDELEX（≥8.2 守卫）：确认并删/按 id 删，
 *       逐 id 状态码数组解析（1/-1/2 语义）。</li>
 * </ol>
 *
 * <p>崩溃模拟手法：原生 execute 直发 XREADGROUP（不带后续 XACK）
 * ——服务 consumeOnce 是"读+确认"一体，无法制造 PEL 滞留，
 * 故测试用裸命令精确复现"读走后进程消失"的瞬间状态。
 * XCLAIM/XPENDING/XACK 是 5.0 基线，崩溃认领在内嵌上照样实证。
 *
 * <p>隔离纪律：每测试独立流键（CLEANUP 前缀下），组随键生灭；
 * @AfterAll SCAN+UNLINK 定向清场；严禁 FLUSHDB/KEYS。
 *
 * <p>版本守卫清单（供 T3 云端补测）：claimIdle → 6.2；
 * ackDel/xdel → 8.2。
 *
 * <p>【复杂】复杂点：①崩溃模拟手法——服务 consumeOnce 是
 * 「读+确认」一体无法制造 PEL 滞留；原生 execute 直发
 * XREADGROUP（不带后续 XACK）精确复现「读走后进程消失」
 * 的瞬间状态，XCLAIM/XPENDING/XACK 是 5.0 基线，崩溃认领
 * 在内嵌上照样实证；②minIdle=0 测试确定性——「不管滞留
 * 多久都认领」，生产给阈值防抢走正在处理的在途消息；
 * ③跨版本语义——XAUTOCLAIM（≥6.2）服务端自动扫 PEL 批量
 * 转移，省「先查 id 再认领」两步（两步之间 PEL 可能变化）；
 * XACKDEL/XDELEX（≥8.2）回复是逐 id 状态码数组不是标量
 * （1/-1/2 语义），断言状态码+流长度双重验证防解析真的
 * 取到首元素；④ensureGroup 幂等——BUSYGROUP 吞掉，多实例
 * 启动都调不报错。读者需注意：守卫标方法级（类级求值早于
 * 容器 refresh 会误探 localhost 致整类误 skip）；每测试独立
 * 流键，组随键生灭。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：Stream 消费组全链路——ensureGroup 幂等
 *       （BUSYGROUP）；XADD→XREADGROUP→XACK 正路径（消费即
 *       确认 PEL 清零，BLOCK 超时空列表正常分支）；崩溃恢复
 *       核心场景（读走不 ack→PEL 滞留可查→另一消费者 XCLAIM
 *       认领确认→PEL 清零消息不丢）；XAUTOCLAIM 自动认领；
 *       XACKDEL/XDELEX 逐 id 状态码。</li>
 *   <li><b>②怎么测</b>：真实 Redis+原生 execute 直发 XREADGROUP
 *       制造崩溃态；pendingCount/pendingIds 读 PEL 事实；
 *       claimManual(minIdle=0) 确定性认领；版本守卫 6.2/8.2
 *       方法级 skip 内嵌、云端补测；每测试独立流键（CLEANUP
 *       前缀）组随键生灭；@AfterAll SCAN+UNLINK。</li>
 *   <li><b>③为什么可以这样测</b>：PEL 是 Stream 引擎确定性状态
 *       （读走即记入、ack 即清），崩溃模拟用裸命令精确复现
 *       不依赖真实杀进程；at-least-once 语义（消息必在 PEL 或
 *       已归档）用状态事实精确断言；跨版本命令用版本门槛
 *       守卫——内嵌 5.0 不认识是合法 skip 非缺陷，云 8.2 补测
 *       覆盖全语义；状态码数组+流长度双重断言防解析陷阱假绿。</li>
 * </ul>
 */
class DealStreamServiceTest extends AbstractEmbeddedRedisTest {

    /** 本类专属清场器 */
    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    /** 测试消费组名：组隶属于流键，键隔离即组隔离 */
    private static final String GROUP = "test-group";

    /** 字符串模板：原生 XREADGROUP 制造 PEL + 直接读流长度 */
    private final StringRedisTemplate redis;

    /** 【文章 27-8】构造器注入（测试构造器必须显式 @Autowired） */
    @Autowired
    DealStreamServiceTest(StringRedisTemplate redis) {
        this.redis = redis;
    }

    /** 每测试独立流：子前缀隔离，方法顺序无关 */
    private DealStreamService streamFor(String testName) {
        return new DealStreamService(redis, CLEANUP.keyPrefix() + testName + ":deal", GROUP);
    }

    /** 成交事件消息体：全字符串 fields（冻结契约） */
    private static Map<String, String> dealFields(String orderNo) {
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("orderNo", orderNo);
        fields.put("lotId", "1");
        fields.put("userId", "2");
        fields.put("amount", "9000.00");
        return fields;
    }

    /**
     * 原生 XREADGROUP 读走不 ack：精确复现"消费者读走后崩溃"。
     * 语法：XREADGROUP GROUP group consumer COUNT 1 STREAMS key >
     * ——" > " 表示只取从未投递给本组的新消息；读走即记入 PEL，
     * 不 XACK 就永远滞留（这正是 at-least-once 的引擎机理）。
     */
    private void readWithoutAck(String streamKey, String consumer) {
        redis.execute((RedisCallback<Object>) connection -> connection.execute("XREADGROUP",
                "GROUP".getBytes(StandardCharsets.UTF_8),
                GROUP.getBytes(StandardCharsets.UTF_8),
                consumer.getBytes(StandardCharsets.UTF_8),
                "COUNT".getBytes(StandardCharsets.UTF_8),
                "1".getBytes(StandardCharsets.UTF_8),
                "STREAMS".getBytes(StandardCharsets.UTF_8),
                streamKey.getBytes(StandardCharsets.UTF_8),
                ">".getBytes(StandardCharsets.UTF_8)));
    }

    /**
     * 【文章 27-8】建组幂等 + 产出/消费/确认正路径。
     * 业务：落槌成交事件入流，结算消费者读走即确认。
     * 语法点：XGROUP CREATE $ MKSTREAM——$ 只消费建组后的新消息，
     * MKSTREAM 顺带建流键；重复建组 BUSYGROUP 是正常分支（幂等）。
     * XADD 返回服务端生成的 RecordId（毫秒时间戳-序号）；
     * consumeOnce 逐条 XACK 后 PEL 清零；再读 BLOCK 超时回空列表。
     */
    @Test
    void groupCreateIsIdempotentAndConsumeAcks() {
        DealStreamService stream = streamFor("happy");
        stream.ensureGroup();
        stream.ensureGroup(); // BUSYGROUP 幂等分支：不抛异常

        Map<String, String> fields = dealFields("GV1001");
        RecordId id = stream.addDeal(fields);
        assertThat(id).isNotNull();

        List<MapRecord<String, String, String>> consumed =
                stream.consumeOnce("consumer-1", Duration.ofMillis(500), 10);
        assertThat(consumed).hasSize(1);
        assertThat(consumed.get(0).getId()).isEqualTo(id);
        assertThat(consumed.get(0).getValue()).isEqualTo(fields);
        assertThat(stream.pendingCount()).isZero();

        // 无新消息：BLOCK 500ms 超时回空列表（正常分支不报错）
        assertThat(stream.consumeOnce("consumer-1", Duration.ofMillis(500), 10)).isEmpty();
    }

    /**
     * 【文章 27-8】★崩溃未 ack → PEL 滞留 → 另一消费者 XCLAIM 认领。
     * 业务：结算消费者读走成交事件后进程崩溃——消息绝不能丢，
     * 也不能无人处理；另一实例巡检 PEL 后认领继续处理。
     * 手法：裸 XREADGROUP 读走不 ack（模拟崩溃瞬间）→
     * pendingCount=1、pendingIds 含该 id → claimManual(consumer-B,
     * minIdle=0) 认领并确认 → PEL 清零、消息体原样拿回。
     * 语法点：XCLAIM key group consumer min-idle id...（5.0 基线）；
     * minIdle=0 表示"不管滞留多久都认领"（测试确定性；生产给
     * 阈值防抢走正在处理的在途消息）。
     */
    @Test
    void crashedConsumerLeavesPelAndAnotherClaimsViaXclaim() {
        String streamKey = CLEANUP.keyPrefix() + "crash:deal";
        DealStreamService stream = new DealStreamService(redis, streamKey, GROUP);
        stream.ensureGroup();
        RecordId id = stream.addDeal(dealFields("GV2001"));

        // 消费者 A 读走不 ack——模拟处理到一半崩溃
        readWithoutAck(streamKey, "consumer-A");
        assertThat(stream.pendingCount()).isEqualTo(1L);
        assertThat(stream.pendingIds(10)).containsExactly(id);

        // 消费者 B 认领（minIdle=0）并确认：消息体原样拿回，PEL 清零
        List<MapRecord<String, String, String>> claimed =
                stream.claimManual("consumer-B", Duration.ZERO, id);
        assertThat(claimed).hasSize(1);
        assertThat(claimed.get(0).getId()).isEqualTo(id);
        assertThat(claimed.get(0).getValue()).isEqualTo(dealFields("GV2001"));
        assertThat(stream.pendingCount()).isZero();
        assertThat(stream.pendingIds(10)).isEmpty();
    }

    /**
     * 【文章 27-8】XAUTOCLAIM 自动认领（≥6.2）。
     * 业务：与 XCLAIM 同一恢复语义，但服务端自动扫 PEL 批量转移，
     * 省去"先 XPENDING 查 id 再 XCLAIM"两步（两步之间 PEL 可能变化）。
     * 语法点：XAUTOCLAIM key group consumer min-idle 0-0 COUNT n，
     * RESP2 回复 [新游标, [[id,[f,v,...]],...], 已删id列表(7.0+)]。
     * 内嵌 5.0 不认识该命令 → 守卫 skip，云端补测。
     */
    @Test
    @RequiresRedisVersion("6.2")
    void autoclaimRecoversCrashedMessagesInOneCommand() {
        String streamKey = CLEANUP.keyPrefix() + "autoclaim:deal";
        DealStreamService stream = new DealStreamService(redis, streamKey, GROUP);
        stream.ensureGroup();
        stream.addDeal(dealFields("GV3001"));
        readWithoutAck(streamKey, "consumer-A");
        assertThat(stream.pendingCount()).isEqualTo(1L);

        assertThat(stream.claimIdle("consumer-B", 0L, 10)).isEqualTo(1);
        assertThat(stream.pendingCount()).isZero();
    }

    /**
     * 【文章 27-8】XACKDEL/XDELEX 确认并删/按 id 删（≥8.2）。
     * 业务：8.2 前 XACK 只清 PEL，消息体仍占内存要另发 XDEL；
     * XACKDEL 一条命令"确认+删除"，XDELEX 是 XDEL 的引用策略升级版。
     * ★回复形态：逐 id 状态码数组（不是标量！）——
     * XACKDEL：1=确认且删/-1=PEL 无此 id；XDELEX：1=已删/-1=无条目。
     * 断言状态码 + 流长度双重验证（防御解析真的取到了首元素）。
     */
    @Test
    @RequiresRedisVersion("8.2")
    void ackDelAndXdelReturnPerIdStatusCodes() {
        String streamKey = CLEANUP.keyPrefix() + "ackdel:deal";
        DealStreamService stream = new DealStreamService(redis, streamKey, GROUP);
        stream.ensureGroup();

        // 读走不 ack → XACKDEL 一步完成确认+删除
        RecordId id1 = stream.addDeal(dealFields("GV4001"));
        readWithoutAck(streamKey, "consumer-A");
        assertThat(stream.ackDel(id1)).isEqualTo(1L);
        assertThat(stream.pendingCount()).isZero();
        assertThat(redis.opsForStream().size(streamKey)).isZero();

        // 已确认的消息体用 XDELEX 删除
        RecordId id2 = stream.addDeal(dealFields("GV4002"));
        assertThat(stream.consumeOnce("consumer-A", Duration.ofMillis(500), 10)).hasSize(1);
        assertThat(stream.xdel(id2)).isEqualTo(1L);
        assertThat(redis.opsForStream().size(streamKey)).isZero();

        // 不存在的 id：两条命令都回 -1（正常分支不报错）
        RecordId ghost = RecordId.of("1-1");
        assertThat(stream.ackDel(ghost)).isEqualTo(-1L);
        assertThat(stream.xdel(ghost)).isEqualTo(-1L);
    }

    /** 【文章 27-16】类级清场：SCAN MATCH 本类 runId 前缀 → UNLINK，只删自己 */
    @AfterAll
    static void cleanupKeys() {
        CLEANUP.cleanup();
    }
}