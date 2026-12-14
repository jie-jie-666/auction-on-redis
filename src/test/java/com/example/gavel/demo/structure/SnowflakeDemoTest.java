package com.example.gavel.demo.structure;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 【文章 27-2】【复杂】SnowflakeDemo 镜像测试：位布局/单调性/时钟回拨治理实证。
 *
 * <p>验证什么（纯 JVM 位运算，★不用 Redis——对照项展示"离开 Redis
 * 也能发号"的路线边界，故不继承 Spring 基类、无键清场需求）：
 * <ol>
 *   <li>位布局 1+41+10+12：parseTimestamp/parseWorkerId 反解还原
 *       发号时刻与机器位（id 自带审计信息）；</li>
 *   <li>同毫秒序列续增、id 严格单调递增（B+ 树尾插友好）；
 *       不同 workerId 同时刻发号互不重号；</li>
 *   <li>小幅回拨（≤5ms）借上次时间戳续发（不信任回拨中的时钟）；
 *       大幅回拨（>5ms）抛 IllegalStateException 拒绝发号
 *       （宁可失败不可重号），校时恢复后可继续；</li>
 *   <li>同毫秒 4096 号耗尽 → tilNextMillis 自旋等下一毫秒
 *       （★计数假时钟确定性推进，绝不用静态假时钟——会死循环）；</li>
 *   <li>机器位边界校验：-1/1024 拒绝，0/1023 合法。</li>
 * </ol>
 *
 * <p>可测性设计：时钟经 LongSupplier 注入，假时钟精确制造
 * "同毫秒""回拨 3ms""回拨 100ms""序列溢出"场景，
 * 不依赖真实时间流逝（确定性断言，零 flaky）。
 *
 * <p>【复杂】复杂点：①计数假时钟确定性推进——★静态假时钟
 * 会死循环（tilNextMillis 自旋读时钟，静态时钟永不前进）；
 * 计数时钟前 4100 次回 T、之后回 T+1，自旋恰好转 4 圈即拿到
 * 新毫秒，无线程无 sleep 完全确定；②时钟回拨治理状态机——
 * ≤5ms 借 lastTimestamp 续发（不信任回拨中的时钟），>5ms 抛
 * IllegalStateException 拒绝（宁可失败不可重号），校时恢复后
 * 可继续（假时钟精确制造回拨 3ms/100ms 场景，等效模拟 NTP
 * 校时/虚拟机快照恢复）；③序列溢出边界——同毫秒 4096 号
 * 耗尽触发自旋，序列归 0 新毫秒从头计数。读者需注意：计数
 * 假时钟依赖"nextId 每次读时钟 1 次"的实现契约，改 demo 的
 * 读时钟次数会破坏测试；纯 JVM 不用 Redis 是路线边界对照
 * （离开 Redis 也能发号）；机器位全局不重复是唯一性前提
 * （容器化环境要治理分配）。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：雪花发号的位布局/单调性/时钟回拨治理
 *       （纯 JVM 位运算，不用 Redis），对应分布式 ID 发号路线
 *       边界：1+41+10+12 位布局反解；同毫秒序列续增严格单调
 *       （B+ 树尾插友好）；机器位隔离不重号；小幅回拨借时间戳/
 *       大幅回拨拒绝+恢复；序列溢出自旋；机器位边界校验。</li>
 *   <li><b>②怎么测</b>：纯 JVM + LongSupplier 注入假时钟（不继承
 *       Spring 基类、无键清场）；静态假时钟钉同毫秒（100 ≪ 4096
 *       不触发溢出安全）；AtomicLong 可推进假时钟制造回拨场景；
 *       计数假时钟确定性推进避开死循环；确定性精确断言（反解
 *       时间戳/机器位/序列位、严格大于、异常类型与文案、边界值
 *       0/1023 合法 -1/1024 拒绝）。</li>
 *   <li><b>③为什么可以这样测</b>：假时钟精确制造时间场景不依赖
 *       真实时间流逝——确定性断言零 flaky（时间语义由受控时钟
 *       验证而非等待真实时间，测量学合法）；计数假时钟把自旋
 *       行为确定性编排（读次数契约使自旋圈数可预测）；宁可
 *       失败不可重号是发号安全底线（大幅回拨借时间戳会让序列段
 *       提前耗尽且时间语义失真）。</li>
 * </ul>
 */
class SnowflakeDemoTest {

    /** 测试基准时刻：纪元后 10 秒（41 位时间戳段内任意合法值） */
    private static final long T = SnowflakeDemo.EPOCH + 10_000L;

    /**
     * 【文章 27-2】位布局反解：时间戳段 + 机器位段 + 序列段。
     * 业务：客服凭 id 定位下单时间、审计 id 出自哪个实例——
     * 雪花 id 自带时间/机器信息，无需查库。
     * 语法点：id = (now-EPOCH)<<22 | workerId<<12 | sequence；
     * 反解 parseTimestamp=(id>>22)+EPOCH、parseWorkerId=(id>>12)&1023；
     * 首号序列位=0（低 12 位全零）。
     */
    @Test
    void bitLayoutEncodesTimestampWorkerAndSequence() {
        SnowflakeDemo demo = new SnowflakeDemo(7, () -> T);
        long id = demo.nextId();
        assertThat(id).isPositive();
        assertThat(SnowflakeDemo.parseTimestamp(id)).isEqualTo(T);
        assertThat(SnowflakeDemo.parseWorkerId(id)).isEqualTo(7L);
        assertThat(id & 4095L).isZero(); // 首号序列 0
    }

    /**
     * 【文章 27-2】同毫秒序列续增 + 严格单调。
     * 业务：趋势递增是 B+ 树尾插友好的前提（对照 UUID 无序页分裂）。
     * 手法：静态假时钟钉死同一毫秒，连发 100 号——低 12 位依次
     * 0..99，id 严格递增（时间/机器位不变，序列位驱动）。
     * 静态假时钟在本场景安全：不触发序列溢出（100 ≪ 4096）。
     */
    @Test
    void sameMillisecondSequenceIncrementsMonotonically() {
        SnowflakeDemo demo = new SnowflakeDemo(3, () -> T);
        long previous = -1L;
        for (int i = 0; i < 100; i++) {
            long id = demo.nextId();
            assertThat(id).isGreaterThan(previous);
            assertThat(id & 4095L).isEqualTo(i);
            previous = id;
        }
    }

    /**
     * 【文章 27-2】机器位隔离：不同实例同时刻发号不重号。
     * 业务：1024 个实例各自发号，唯一性由机器位段保证——
     * 前提是机器位全局不重复（容器化环境要治理分配，注释留痕）。
     * 手法：两个实例同毫秒各发一号，时间戳相同、机器位段不同、
     * id 必不相等。
     */
    @Test
    void workerIdIsolationAcrossInstances() {
        SnowflakeDemo a = new SnowflakeDemo(1, () -> T);
        SnowflakeDemo b = new SnowflakeDemo(2, () -> T);
        long idA = a.nextId();
        long idB = b.nextId();
        assertThat(idA).isNotEqualTo(idB);
        assertThat(SnowflakeDemo.parseWorkerId(idA)).isEqualTo(1L);
        assertThat(SnowflakeDemo.parseWorkerId(idB)).isEqualTo(2L);
        assertThat(SnowflakeDemo.parseTimestamp(idA)).isEqualTo(SnowflakeDemo.parseTimestamp(idB));
    }

    /**
     * 【文章 27-2】小幅回拨（≤5ms）：借上次时间戳续发。
     * 业务：NTP 微调把时钟拨回 3ms——直接发号会重号，阻塞等待
     * 又伤可用性；借 lastTimestamp 续增序列是折中（不信任回拨中
     * 的时钟，也不中断业务）。
     * 手法：可推进假时钟（AtomicLong）先发一号，拨回 3ms 再发——
     * 反解时间戳仍是上次值（借用实证），序列续增 id 更大。
     */
    @Test
    void smallBackwardBorrowsLastTimestamp() {
        AtomicLong clock = new AtomicLong(T);
        SnowflakeDemo demo = new SnowflakeDemo(5, clock::get);
        long first = demo.nextId();

        clock.set(T - 3); // 回拨 3ms ≤ MAX_BACKWARD_MS
        long second = demo.nextId();
        assertThat(SnowflakeDemo.parseTimestamp(second)).isEqualTo(T); // 借上次时间戳
        assertThat(second).isGreaterThan(first); // 序列续增不重置
        assertThat(second & 4095L).isEqualTo(1L);
    }

    /**
     * 【文章 27-2】大幅回拨（>5ms）：拒绝发号 + 校时后恢复。
     * 业务：NTP 大步校时/虚拟机快照恢复把时钟拨回 100ms——
     * 借时间戳会让序列段提前耗尽且时间语义失真，宁可失败不可重号
     * （抛异常人工介入）。生产更完备方案：回拨等待追平/备用位
     * 扩展（Leaf 做法），演示注释已留升级接缝。
     * 手法：拨回 100ms 断言 IllegalStateException；把时钟拨到
     * 上次之后（校时完成）发号恢复正常——异常不是永久损坏。
     */
    @Test
    void largeBackwardRejectsAndRecoversAfterClockFix() {
        AtomicLong clock = new AtomicLong(T);
        SnowflakeDemo demo = new SnowflakeDemo(5, clock::get);
        demo.nextId();

        clock.set(T - 100); // 回拨 100ms > MAX_BACKWARD_MS
        assertThatThrownBy(demo::nextId)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("时钟大幅回拨");

        clock.set(T + 1); // 校时恢复：越过上次时间戳
        long recovered = demo.nextId();
        assertThat(SnowflakeDemo.parseTimestamp(recovered)).isEqualTo(T + 1);
    }

    /**
     * 【文章 27-2】★序列溢出：同毫秒 4096 号耗尽等下一毫秒。
     * 手法（确定性计数假时钟，避开静态假时钟死循环坑）：
     * nextId 每次读时钟 1 次；前 4096 号耗尽序列 0..4095；
     * 第 4097 次调用序列归 0 触发 tilNextMillis 自旋——计数时钟
     * 前 4100 次回 T、之后回 T+1，自旋恰好转 4 圈即拿到新毫秒，
     * 无线程无 sleep 完全确定。断言第 4097 号时间戳前进 1ms、
     * 序列归 0（新毫秒从头计数）。
     */
    @Test
    void sequenceOverflowSpinsUntilClockAdvances() {
        AtomicLong reads = new AtomicLong();
        LongSupplier countingClock = () -> reads.incrementAndGet() <= 4100 ? T : T + 1;
        SnowflakeDemo demo = new SnowflakeDemo(9, countingClock);

        for (int i = 0; i < 4096; i++) {
            long id = demo.nextId();
            assertThat(id & 4095L).isEqualTo(i);
            assertThat(SnowflakeDemo.parseTimestamp(id)).isEqualTo(T);
        }
        long overflowId = demo.nextId(); // 第 4097 号：自旋等到 T+1
        assertThat(SnowflakeDemo.parseTimestamp(overflowId)).isEqualTo(T + 1);
        assertThat(overflowId & 4095L).isZero();
    }

    /**
     * 【文章 27-2】机器位边界校验：0~1023 合法，越界构造即拒绝。
     * 业务：机器位分配治理的第一道闸——配置错误在启动时暴露，
     * 绝不带病发号（越界位会侵占时间戳段造成重号）。
     */
    @Test
    void workerIdBoundsAreValidated() {
        assertThatThrownBy(() -> new SnowflakeDemo(-1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SnowflakeDemo(1024))
                .isInstanceOf(IllegalArgumentException.class);
        // 边界值合法且反解还原
        assertThat(SnowflakeDemo.parseWorkerId(new SnowflakeDemo(0, () -> T).nextId())).isZero();
        assertThat(SnowflakeDemo.parseWorkerId(new SnowflakeDemo(1023, () -> T).nextId()))
                .isEqualTo(SnowflakeDemo.MAX_WORKER_ID);
    }
}