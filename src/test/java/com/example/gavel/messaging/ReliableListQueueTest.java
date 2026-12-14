package com.example.gavel.messaging;

import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.RequiresRedisVersion;
import com.example.gavel.support.TestKeyCleanup;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【文章 27-3】【复杂】ReliableListQueue 镜像测试：三段 List 可靠队列 + BRPOP 基线。
 *
 * <p>验证什么：
 * <ol>
 *   <li>LPUSH+BRPOP 构成 FIFO（左进右出），基线命令内嵌 5.0 可跑；</li>
 *   <li>BRPOP 空队列阻塞到超时回 null（实测耗时钉死"真阻塞不空转"）；</li>
 *   <li>LMOVE 生命周期（≥6.2 守卫）：pending→processing 取走留痕、
 *       processing→done 确认归档、processing→pending 崩溃恢复，
 *       每一步三段长度同步变化——"任何阶段崩溃任务都在某段里"；</li>
 *   <li>BLMOVE 阻塞版（≥6.2 守卫）：空队列超时 null、有任务立即返回；</li>
 *   <li>recoverAll 幂等：processing 空时返回 0。</li>
 * </ol>
 *
 * <p>隔离纪律：每个测试方法用独立子前缀构造队列实例（方法执行顺序
 * 不保证，共享 pending 键会互相污染）；全部子前缀都在 CLEANUP.keyPrefix()
 * 之下，@AfterAll SCAN+UNLINK 一次清干净；严禁 FLUSHDB/KEYS。
 *
 * <p>★守卫为什么标在方法而不是类：ExecutionCondition 求值早于 Spring
 * 容器 refresh，类级守卫会在内嵌坐标尚未发布时误探 localhost:6379
 * 导致整类误 skip（连基线用例一起误伤）。方法级求值时容器已就绪。
 *
 * <p>版本守卫清单（供 T3 云端补测）：takeToProcessing/ackToDone/
 * recoverAll/takeToProcessingBlocking → 6.2（LMOVE/BLMOVE）。
 *
 * <p>【复杂】复杂点：①BRPOP 真阻塞测量——空队列超时回 null
 * 且耗时≥900ms（1s 超时留调度余量），钉死「真的阻塞了」而非
 * 立即返回 null 的假阻塞；阻塞命令独占一条连接直到返回
 * （连接池必须够用，RedisConfig 配 lettuce.pool 正是为此）；
 * ②LMOVE 三段原子状态机——一条原子命令完成「弹出+压入」，
 * 两步之间不存在「弹出了但没压入」的中间态；每一步三段长度
 * 同步变化（pending→processing 留痕→done 归档/崩溃 recoverAll
 * 搬回 pending），「任何阶段崩溃任务都在某段里」全轨迹钉死；
 * ③方法级守卫时序（统一纪律）——ExecutionCondition 求值早于
 * Spring 容器 refresh，类级守卫在内嵌坐标尚未发布时误探
 * localhost:6379 致整类误 skip（连基线用例一起误伤）；方法级
 * 求值时容器已就绪坐标已发布；④BLMOVE 阻塞版——空队列超时
 * null、有任务立即唤醒返回并留痕。读者需注意：每测试独立子
 * 前缀（方法顺序不保证，共享 pending 键互相污染）；recoverAll
 * 幂等空时 0；LMOVE/BLMOVE ≥6.2 内嵌 5.0 自动 skip 云端补测。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：三段 List 可靠队列全生命周期——LPUSH+
 *       BRPOP FIFO 基线（5.0 可跑）；BRPOP 空队列真阻塞超时
 *       null；LMOVE pending→processing 留痕/processing→done
 *       归档/processing→pending 崩溃恢复，三段长度同步变化；
 *       BLMOVE 阻塞版；recoverAll 幂等；空队列各操作 null/0
 *       正常分支。</li>
 *   <li><b>②怎么测</b>：真实 Redis+StringRedisTemplate 直读三段键
 *       长度（不只信服务返回值）；System.nanoTime 耗时测量
 *       ≥900ms 钉真阻塞；方法级 @RequiresRedisVersion("6.2")
 *       守卫（内嵌 skip 云端补测）；每测试独立子前缀队列实例；
 *       @AfterAll SCAN+UNLINK。</li>
 *   <li><b>③为什么可以这样测</b>：LMOVE 原子性是服务端单线程
 *       确定性语义——三段长度轨迹精确断言，无中间态是命令
 *       保证非时序运气；耗时下界断言是性质断言（证明阻塞发生）
 *       留调度余量非精确计时；方法级守卫是时序正确的版本门槛
 *       （类级求值早于坐标发布会误 skip——守卫首跑缺陷根因
 *       纪律），skip 是合法门槛非掩盖。</li>
 * </ul>
 */
class ReliableListQueueTest extends AbstractEmbeddedRedisTest {

    /** 本类专属清场器 */
    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    /** 字符串模板：直接读三段键长度验证状态机（不只信服务返回值） */
    private final StringRedisTemplate redis;

    /** 【文章 27-3】构造器注入（测试构造器必须显式 @Autowired） */
    @Autowired
    ReliableListQueueTest(StringRedisTemplate redis) {
        this.redis = redis;
    }

    /** 每测试独立队列：子前缀隔离，方法顺序无关 */
    private ReliableListQueue queueFor(String testName) {
        return new ReliableListQueue(redis, CLEANUP.keyPrefix() + testName + ":");
    }

    /**
     * 【文章 27-3】FIFO 基线：LPUSH 左进 + BRPOP 右出。
     * 业务：通知任务先投递先处理（图录顺序 fairness）。
     * 语法点：LPUSH t1 再 LPUSH t2 后 List 形态 [t2, t1]，
     * BRPOP 从右弹最老的 t1——左进右出即 FIFO；
     * enqueue 返回投递后长度（监控积压指标）。
     */
    @Test
    void enqueueAndBrpopFormFifo() {
        ReliableListQueue queue = queueFor("fifo");
        assertThat(queue.enqueue("task-1")).isEqualTo(1L);
        assertThat(queue.enqueue("task-2")).isEqualTo(2L);
        assertThat(queue.pendingSize()).isEqualTo(2L);

        assertThat(queue.brpop(Duration.ofSeconds(2))).isEqualTo("task-1");
        assertThat(queue.brpop(Duration.ofSeconds(2))).isEqualTo("task-2");
        assertThat(queue.pendingSize()).isZero();
        assertThat(queue.processingSize()).isZero();
        assertThat(queue.doneSize()).isZero();
    }

    /**
     * 【文章 27-3】BRPOP 空队列真阻塞：超时回 null 且耗时接近超时值。
     * 业务：消费者无任务时挂起连接等服务端唤醒（不空转轮询烧 CPU）。
     * 语法点：BRPOP key timeout——源空时服务端挂起该连接，
     * 超时回 nil。断言耗时 ≥900ms（1s 超时留调度余量）钉死
     * "真的阻塞了"而不是立即返回 null 的假阻塞。
     * 注意：阻塞命令独占一条连接直到返回——连接池必须够用
     * （RedisConfig 已配 lettuce.pool 正是为此）。
     */
    @Test
    void brpopOnEmptyQueueBlocksUntilTimeout() {
        ReliableListQueue queue = queueFor("brpop-empty");
        long start = System.nanoTime();
        String payload = queue.brpop(Duration.ofSeconds(1));
        long elapsedMillis = (System.nanoTime() - start) / 1_000_000;

        assertThat(payload).isNull();
        assertThat(elapsedMillis).isGreaterThanOrEqualTo(900L);
    }

    /**
     * 【文章 27-3】LMOVE 三段生命周期（≥6.2）。
     * 业务：任务取走即留痕 processing——消费者此刻崩溃任务不丢，
     * 巡检 recoverAll 搬回 pending 重新投递；处理成功 ackToDone 归档。
     * 语法点：LMOVE src RIGHT dst LEFT 一条原子命令完成"弹出+压入"，
     * 两步之间不存在"弹出了但没压入"的中间态（单线程服务端保证）。
     * 断言每一步三段长度同步变化——状态机全轨迹钉死。
     */
    @Test
    @RequiresRedisVersion("6.2")
    void lmoveLifecycleKeepsTaskAlwaysInSomeSegment() {
        ReliableListQueue queue = queueFor("lmove");
        queue.enqueue("task-1");
        queue.enqueue("task-2");

        // 取走最老的 task-1：pending 减一、processing 加一（留痕）
        assertThat(queue.takeToProcessing()).isEqualTo("task-1");
        assertThat(queue.pendingSize()).isEqualTo(1L);
        assertThat(queue.processingSize()).isEqualTo(1L);

        // 确认归档：processing 清空、done 加一
        assertThat(queue.ackToDone()).isEqualTo("task-1");
        assertThat(queue.processingSize()).isZero();
        assertThat(queue.doneSize()).isEqualTo(1L);

        // 取走 task-2 后模拟消费者崩溃：不 ack，巡检 recoverAll 救回
        assertThat(queue.takeToProcessing()).isEqualTo("task-2");
        assertThat(queue.recoverAll()).isEqualTo(1L);
        assertThat(queue.processingSize()).isZero();
        assertThat(queue.pendingSize()).isEqualTo(1L);

        // 救回的任务可再次取走并正常归档；recoverAll 幂等（空时 0）
        assertThat(queue.takeToProcessing()).isEqualTo("task-2");
        assertThat(queue.ackToDone()).isEqualTo("task-2");
        assertThat(queue.recoverAll()).isZero();
        assertThat(queue.doneItems()).containsExactly("task-2", "task-1");
    }

    /**
     * 【文章 27-3】BLMOVE 阻塞取任务（≥6.2）。
     * 业务：与 BRPOP 相同的阻塞语义，但弹出即留痕 processing
     * ——阻塞版可靠队列，消费者挂起等任务而非轮询。
     * 语法点：原生 execute 直发 BLMOVE src dst RIGHT LEFT timeout，
     * 超时单位秒支持小数（6.0+）；空队列超时回 nil，
     * 有任务立即唤醒返回任务体。
     */
    @Test
    @RequiresRedisVersion("6.2")
    void blmoveBlocksOnEmptyAndWakesOnData() {
        ReliableListQueue queue = queueFor("blmove");
        // 空队列：阻塞到超时回 null
        assertThat(queue.takeToProcessingBlocking(Duration.ofSeconds(1))).isNull();

        // 有任务：立即返回并留痕 processing
        queue.enqueue("task-block");
        assertThat(queue.takeToProcessingBlocking(Duration.ofSeconds(2))).isEqualTo("task-block");
        assertThat(queue.processingSize()).isEqualTo(1L);
        assertThat(queue.pendingSize()).isZero();
    }

    /**
     * 【文章 27-3】空队列各操作的回 null/0 分支（≥6.2）。
     * 业务：队列空闲是常态不是异常——调用方据 null 决定轮询间隔。
     * 语法点：LMOVE 源不存在回 nil（不报错）；recoverAll 循环
     * 首轮即 null 退出返回 0。
     */
    @Test
    @RequiresRedisVersion("6.2")
    void emptyQueueOperationsAreNormalBranches() {
        ReliableListQueue queue = queueFor("empty");
        assertThat(queue.takeToProcessing()).isNull();
        assertThat(queue.ackToDone()).isNull();
        assertThat(queue.recoverAll()).isZero();
        assertThat(queue.doneItems()).isEmpty();
    }

    /** 【文章 27-16】类级清场：SCAN MATCH 本类 runId 前缀 → UNLINK，只删自己 */
    @AfterAll
    static void cleanupKeys() {
        CLEANUP.cleanup();
    }
}