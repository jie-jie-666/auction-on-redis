package com.example.gavel.demo.structure;

import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.RedisCoordinates;
import com.example.gavel.support.RespClient;
import com.example.gavel.support.TestKeyCleanup;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【文章 27-3】【复杂】BrpopTimeoutDemo 镜像测试：阻塞弹出/超时/FIFO 实证。
 *
 * <p>验证什么（5.0 基线命令，无需版本守卫，内嵌真跑）：
 * <ol>
 *   <li>空队列 BRPOP 1s 超时返回 null（nil 是正常分支不抛异常），
 *       耗时实证"服务端挂起客户端"而非立即返回；</li>
 *   <li>LPUSH 左进 BRPOP 右出构成 FIFO；RPOP 对照非阻塞姿势
 *       （空队列立即 null 零等待）；</li>
 *   <li>★阻塞唤醒：另一线程延迟 LPUSH，BRPOP 即刻被服务端唤醒
 *       弹出——零轮询毫秒级触达（对照 RPOP 忙等的 RTT 空转）。</li>
 * </ol>
 *
 * <p>业务边界：BRPOP 弹出后崩溃消息即丢（at-most-once），可靠队列
 * 诉求走 LMOVE/BLMOVE（ReliableListQueue 对照）；测试用 1s/5s
 * 短超时绝不 0（永久阻塞）。5.0 只支持整数秒。
 *
 * <p>★连接模型实证（字节码核实 LettuceConnection.execute →
 * getAsyncConnection → 非事务/管道时走共享连接）：原生 execute
 * 的 BRPOP 阻塞的是 Lettuce 共享连接，而 Redis 对被阻塞客户端
 * 只放行 PING/SUBSCRIBE 等少数命令——同一模板再发 LPUSH 会被
 * 服务端拒绝。故延迟生产者必须走独立连接（RespClient 原生
 * socket），这正是"阻塞命令独占连接"生产纪律的实证。
 *
 * <p>每测试独立子前缀键；@AfterAll SCAN+UNLINK。
 *
 * <p>【复杂】复杂点：①队头阻塞/连接模型——原生 execute 的 BRPOP
 * 阻塞的是 Lettuce 共享连接（字节码核实 execute → getAsyncConnection
 * → 非事务/管道走共享连接），Redis 对被阻塞客户端只放行 PING/
 * SUBSCRIBE 等少数命令，同一模板再发 LPUSH 会被服务端拒绝——
 * 延迟生产者必须走 RespClient 原生 socket 独立连接，这正是
 * "阻塞命令独占连接"生产纪律的实证；②异步编排——独立线程
 * 300ms 后 LPUSH，主线程 brpop(5s) 被服务端唤醒，producerError
 * （AtomicReference）传递生产者异常 + join(5000) 限时防挂死；
 * ③时间测量——超时耗时 ≥900ms 实证"服务端挂起客户端"（立即
 * 返回说明姿势错了），唤醒耗时 ∈[250,4500) 双证"真等到了推送"
 * 且"没等满超时"。读者需注意：测试用 1s/5s 短超时绝不 0（永久
 * 阻塞）；BRPOP 弹出后崩溃消息即丢（at-most-once），可靠队列
 * 诉求走 LMOVE/BLMOVE（ReliableListQueue 对照）。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：阻塞弹出/超时/FIFO/阻塞唤醒（5.0 基线
 *       命令无需版本守卫），对应任务队列的消费者形态：空队列
 *       BRPOP 1s 超时返回 null（nil 是正常分支不抛异常）；LPUSH
 *       左进 BRPOP 右出 FIFO；RPOP 对照非阻塞立即 null；延迟推送
 *       毫秒级唤醒零轮询。</li>
 *   <li><b>②怎么测</b>：真实 Redis + 容器 demo + RespClient 独立
 *       连接延迟生产者；超时耗时 ≥900ms + 唤醒耗时 ∈[250,4500)
 *       时间断言；producerError 传递 + join 限时；每测试独立子
 *       前缀键，@AfterAll SCAN+UNLINK；超时预算基类继承。</li>
 *   <li><b>③为什么可以这样测</b>：耗时断言区分"服务端挂起"与
 *       "立即返回"——立即返回说明姿势错了（非阻塞命令或键错）；
 *       唤醒窗口 [250,4500) 是性质断言（300ms 延迟推送 + RTT
 *       抖动），非掩盖：没等满 4500 证明唤醒及时、≥250 证明真
 *       等到了；共享连接被拒是 Redis 对被阻塞客户端的服务端事实，
 *       独立连接是唯一正确生产者姿势（字节码 + 真跑双重实证）。</li>
 * </ul>
 */
class BrpopTimeoutDemoTest extends AbstractEmbeddedRedisTest {

    /** 本类专属清场器 */
    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    /** 被测演示：手动实例化（纯 POJO，键由调用方给定） */
    private final BrpopTimeoutDemo demo;

    /** 字符串模板：终态直读 */
    private final StringRedisTemplate redis;

    /** 【文章 27-3】构造器注入（测试构造器必须显式 @Autowired） */
    @Autowired
    BrpopTimeoutDemoTest(StringRedisTemplate redis) {
        this.redis = redis;
        this.demo = new BrpopTimeoutDemo(redis);
    }

    /**
     * 【文章 27-3】空队列超时：BRPOP 挂起至 timeout 返回 null。
     * 业务：消费者线程不会永久挂死（优雅停机的前提），
     * 也不忙等轮询（服务端 blocking 链表挂起，零 RTT 空转）。
     * 语法点：BRPOP key timeout（5.0 整数秒）→ 超时 nil；
     * 耗时断言 ≥900ms 实证真的阻塞了（立即返回说明姿势错了）；
     * 对照 RPOP 空队列立即 null（非阻塞姿势）。
     */
    @Test
    void brpopOnEmptyQueueTimesOutToNull() {
        String key = CLEANUP.keyPrefix() + "brpop:empty";
        long start = System.nanoTime();
        assertThat(demo.brpop(key, 1)).isNull();
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertThat(elapsedMs).isGreaterThanOrEqualTo(900L);
        assertThat(redis.hasKey(key)).isFalse();

        // 对照：RPOP 非阻塞空队列立即 null（零等待）
        assertThat(demo.rpop(key)).isNull();
    }

    /**
     * 【文章 27-3】FIFO 顺序 + 阻塞唤醒全链路。
     * 业务：任务流左进右出保序；生产者晚到时消费者阻塞等待，
     * LPUSH 即刻唤醒（服务端维护键→阻塞客户端链表按 FIFO 唤醒）。
     * 手法：①lpush a,b,c 后列表 [c,b,a]，brpop 右弹必是 a；
     * ②rpop 依次 b、c，空后 null；③独立线程 300ms 后经 RespClient
     * 独立连接 LPUSH "late"（★共享连接被 BRPOP 阻塞期间 Redis 拒绝
     * 同连接其他命令，生产者必须另开连接），主线程 brpop(5s) 被
     * 唤醒拿到 "late"——耗时 ≥250ms（真等到了推送）且 <4500ms
     * （没等满超时，唤醒及时）。
     */
    @Test
    void brpopPopsFifoOrderAndWakesOnLatePush() throws InterruptedException {
        String key = CLEANUP.keyPrefix() + "brpop:fifo";
        demo.lpush(key, "a");
        demo.lpush(key, "b");
        demo.lpush(key, "c");
        assertThat(demo.brpop(key, 1)).isEqualTo("a");
        assertThat(demo.rpop(key)).isEqualTo("b");
        assertThat(demo.rpop(key)).isEqualTo("c");
        assertThat(demo.rpop(key)).isNull();

        // 延迟生产者：300ms 后经独立连接 LPUSH，主线程阻塞等待被唤醒
        String lateKey = CLEANUP.keyPrefix() + "brpop:late";
        // 坐标经 RedisCoordinates 解析：默认内嵌，external 自动跟随云密码 + db15
        AtomicReference<Throwable> producerError = new AtomicReference<>();
        Thread producer = new Thread(() -> {
            try {
                Thread.sleep(300);
                // ★独立连接：共享连接正被 BRPOP 阻塞，同连接 LPUSH 会被 Redis 拒绝
                try (RespClient client = new RespClient(RedisCoordinates.host(), RedisCoordinates.port(),
                        RedisCoordinates.password(), RedisCoordinates.database())) {
                    client.command("LPUSH", lateKey, "late");
                }
            } catch (Throwable t) {
                producerError.set(t);
            }
        });
        producer.start();
        long start = System.nanoTime();
        String popped = demo.brpop(lateKey, 5);
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        producer.join(5000);

        assertThat(producerError.get()).isNull();
        assertThat(popped).isEqualTo("late");
        assertThat(elapsedMs).isGreaterThanOrEqualTo(250L).isLessThan(4500L);
    }

    /** 【文章 27-16】类级清场：SCAN MATCH 本类 runId 前缀 → UNLINK，只删自己 */
    @AfterAll
    static void cleanupKeys() {
        CLEANUP.cleanup();
    }
}