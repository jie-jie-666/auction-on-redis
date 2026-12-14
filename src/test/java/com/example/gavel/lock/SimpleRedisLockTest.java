package com.example.gavel.lock;

import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.TestKeyCleanup;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【文章 27-16】【复杂】SimpleRedisLock 镜像测试：SET NX PX 原子加锁 / 退避自旋 / Lua 比较并删除释放。
 *
 * <p>验证什么（与主代码三条纪律一一对应）：
 * <ol>
 *   <li>tryLock 成功返回 UUID 且值/TTL 落盘正确；他人持锁时返回 null（互斥）；</li>
 *   <li>unlock 只删自己的锁：正确 owner 成功、错误 owner 拒绝、过期后拒绝、
 *       过期被他人抢走后拒绝且不误删新持有者的锁（类注释时间线的测试侧实证）；</li>
 *   <li>TTL 到期自动释放（防死锁兜底）；</li>
 *   <li>lockWithBackoff：持锁者中途释放后能抢到、重试耗尽返回 null、
 *       退避间隔真实存在（不是无间隔自旋）、中断恢复标志后退出。</li>
 * </ol>
 *
 * <p>隔离纪律：全部键走 TestKeyCleanup 前缀（gavel:test:&lt;runId&gt;:*），
 * 每测试独立键名互不踩踏，@AfterAll SCAN+UNLINK 定向清场。
 * 时间断言一律留足调度余量（下界收紧、上界放宽），防 CI 抖动误红。
 *
 * <p>【复杂】复杂点：①Lua 比较并删除时间线——锁 TTL 到期后 B 抢锁，
 * A 迟到的 unlock 必须被拒且绝不删 B 的锁（类注释时间线时刻 3~4
 * 的测试侧实证，裸 DEL 会删掉别人的锁）；②退避自旋测量——3 次
 * 尝试至少睡 25+50=75ms（抖动下界，断言≥70ms）证明退避真实发生
 * 而非无间隔自旋（反例 SpinNoBackoffDemoTest），且&lt;1500ms 退避
 * 封顶；③中断栈帧探针（★云延迟校正，flaky D 类根因）——旧编排
 * 盲断 TIMED_WAITING，云 RTT≈40ms 与首退避睡同量级，约半概率
 * TIMED_WAITING 是 Lettuce 命令 await，interrupt 落在 await 上抛
 * RedisCommandInterruptedException 逃逸、worker 死亡 result 永远
 * "not-finished"；栈帧检查（Thread.sleep 帧且调用方帧恰是
 * lockWithBackoff）精确区分两种 TIMED_WAITING，interrupt 只落退避
 * 睡眠；④绝不能主线程预置中断标志再调——Lettuce await 先检查
 * 中断标志，首次 tryLock 就抛 RedisSystemException 根本走不到目标
 * 分支。读者需注意：getStackTrace 是瞬时快照可能漂移，由调用方
 * 轮询重试（5s 期限）；时间断言下界收紧上界放宽防 CI 抖动。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：SimpleRedisLock 三条纪律全契约——SET NX PX
 *       原子加锁（UUID 落盘+TTL 原子携带+他人互斥）、Lua 比较并
 *       删除释放（正确 owner 成功/错 owner 拒/过期拒/过期被他人
 *       抢走后拒且不误删新锁）、TTL 到期自动释放防死锁兜底、
 *       lockWithBackoff 退避自旋（中途释放能抢到/重试耗尽 null/
 *       退避真实存在/单次不睡/中断恢复标志后退出）。</li>
 *   <li><b>②怎么测</b>：真实 Redis+Spring 上下文注入服务与
 *       StringRedisTemplate（直接观察键值/TTL/存在性，断言 Redis
 *       端事实而非仅返回值）；全部键 TestKeyCleanup runId 前缀
 *       每测试独立；过期时间线用 Thread.sleep 睡过 TTL 再他人抢锁；
 *       退避测量用 elapsed 区间断言（≥70ms/&lt;1500ms/&lt;300ms）；
 *       中断测试用 worker 线程+栈帧探针轮询精确命中退避睡眠再
 *       interrupt，Thread.interrupted() 读取并清除标志断言恢复不
 *       泄漏；@AfterAll SCAN+UNLINK。</li>
 *   <li><b>③为什么可以这样测</b>：互斥/比较删除/自动过期是确定性
 *       契约精确断言；退避 elapsed 是性质断言——下界证明睡眠真实
 *       发生、上界证明封顶纪律，留调度余量非精确计时；栈帧探针
 *       是云延迟下唯一精确的中断点位识别手法（盲断状态会误命中
 *       Lettuce await——纯延迟 flaky 非生产缺陷，修编排不碰绿）；
 *       中断标志恢复断言防吞中断让线程池 shutdownNow 失效。</li>
 * </ul>
 */
class SimpleRedisLockTest extends AbstractEmbeddedRedisTest {

    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    private final SimpleRedisLock simpleRedisLock;

    /** 字符串模板：直接观察锁键的值/TTL/存在性（断言 Redis 端事实而非仅返回值） */
    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 27-16】构造器注入：测试构造器必须显式 @Autowired（见 RedissonLockSmokeTest 踩坑注释） */
    @Autowired
    SimpleRedisLockTest(SimpleRedisLock simpleRedisLock, StringRedisTemplate stringRedisTemplate) {
        this.simpleRedisLock = simpleRedisLock;
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 27-16】加锁成功：UUID 落盘 + TTL 随命令原子写入 + 他人互斥 + 正确释放。
     * 语法点：getExpire 毫秒粒度断言 (0, 5000]——证明 SET NX PX 一条命令带过期，
     * 不是 SETNX+EXPIRE 两步（反例对照见 SetThenExpireDemoTest）。
     */
    @Test
    void tryLockWritesOwnerWithTtlAndExcludesOthers() {
        String key = CLEANUP.keyPrefix() + "lock:try";
        String owner = simpleRedisLock.tryLock(key, Duration.ofSeconds(5));

        assertThat(owner).as("首次加锁必须成功并返回持有者 UUID").isNotNull();
        assertThat(stringRedisTemplate.opsForValue().get(key)).isEqualTo(owner);
        Long ttlMillis = stringRedisTemplate.getExpire(key, TimeUnit.MILLISECONDS);
        assertThat(ttlMillis).isNotNull().isBetween(1L, 5000L);

        assertThat(simpleRedisLock.tryLock(key, Duration.ofSeconds(5)))
                .as("他人持锁期间再加锁必须失败（单线程 SET NX 互斥）").isNull();

        assertThat(simpleRedisLock.unlock(key, owner)).isTrue();
        assertThat(stringRedisTemplate.hasKey(key)).isFalse();
    }

    /**
     * 【文章 27-16】释放防线：错误 owner 被 Lua 拒绝且键原样保留。
     * 这是"比较并删除"的核心语义——拿错身份证的人删不掉锁。
     */
    @Test
    void unlockRejectsWrongOwnerAndKeepsLock() {
        String key = CLEANUP.keyPrefix() + "lock:wrong-owner";
        String owner = simpleRedisLock.tryLock(key, Duration.ofSeconds(5));
        assertThat(owner).isNotNull();

        assertThat(simpleRedisLock.unlock(key, "not-my-uuid")).isFalse();
        assertThat(stringRedisTemplate.opsForValue().get(key))
                .as("拒绝释放后锁值必须原样保留").isEqualTo(owner);

        assertThat(simpleRedisLock.unlock(key, owner)).isTrue();
    }

    /**
     * 【文章 27-16】过期后被他人抢走：原持有者释放必须被拒，且绝不删新持有者的锁。
     * 复现类注释"为什么释放必须走 Lua"时间线的时刻 3~4：
     * 锁 TTL 到期→B 抢锁成功→A 迟到的 unlock 被脚本拒绝（值已不是 A 的 UUID）。
     */
    @Test
    void unlockAfterExpiryDoesNotDeleteNewHolder() throws InterruptedException {
        String key = CLEANUP.keyPrefix() + "lock:expired";
        String ownerA = simpleRedisLock.tryLock(key, Duration.ofMillis(200));
        assertThat(ownerA).isNotNull();

        // 睡过 TTL：锁自动过期（防死锁兜底性质）
        Thread.sleep(350);
        assertThat(stringRedisTemplate.hasKey(key)).isFalse();

        String ownerB = simpleRedisLock.tryLock(key, Duration.ofSeconds(5));
        assertThat(ownerB).isNotNull().isNotEqualTo(ownerA);

        assertThat(simpleRedisLock.unlock(key, ownerA))
                .as("A 的迟到释放必须被拒（值已是 B 的 UUID）").isFalse();
        assertThat(stringRedisTemplate.opsForValue().get(key))
                .as("B 的锁绝不能被 A 误删").isEqualTo(ownerB);

        assertThat(simpleRedisLock.unlock(key, ownerB)).isTrue();
    }

    /**
     * 【文章 27-16】TTL 到期自动释放：持锁者"崩溃"（不再 unlock）后锁不永久残留。
     * 到期后任何人都能重新加锁——死锁兜底性质的直接实证。
     */
    @Test
    void lockExpiresAutomaticallyWithoutUnlock() throws InterruptedException {
        String key = CLEANUP.keyPrefix() + "lock:auto-expire";
        assertThat(simpleRedisLock.tryLock(key, Duration.ofMillis(300))).isNotNull();

        Thread.sleep(450);
        assertThat(stringRedisTemplate.hasKey(key)).isFalse();
        assertThat(simpleRedisLock.tryLock(key, Duration.ofSeconds(5)))
                .as("过期后新请求必须能加锁").isNotNull();
    }

    /**
     * 【文章 27-16】退避自旋抢锁：持锁者 200ms 后释放，等待方在重试预算内抢到。
     * 编排：主线程先持锁→后台线程睡 200ms 释放→主线程 lockWithBackoff(5 次)。
     * 退避序列 50→100→200→400ms（含抖动），第 4/5 次尝试必然落在释放之后。
     */
    @Test
    void lockWithBackoffAcquiresAfterHolderReleases() throws InterruptedException {
        String key = CLEANUP.keyPrefix() + "lock:backoff-acquire";
        String firstOwner = simpleRedisLock.tryLock(key, Duration.ofSeconds(10));
        assertThat(firstOwner).isNotNull();

        AtomicReference<String> secondOwner = new AtomicReference<>();
        Thread releaser = new Thread(() -> {
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            simpleRedisLock.unlock(key, firstOwner);
        }, "lock-releaser");
        releaser.start();

        secondOwner.set(simpleRedisLock.lockWithBackoff(key, Duration.ofSeconds(5), 5));
        releaser.join(5000);

        assertThat(secondOwner.get())
                .as("持锁者中途释放后，退避重试必须能抢到锁").isNotNull();
        assertThat(secondOwner.get()).isNotEqualTo(firstOwner);
        assertThat(simpleRedisLock.unlock(key, secondOwner.get())).isTrue();
    }

    /**
     * 【文章 27-16】重试耗尽快速失败：锁一直被持有，maxAttempts=3 耗尽返回 null。
     * 同时断言退避真实发生：3 次尝试至少睡 25+50=75ms（抖动下界），
     * 绝非无间隔自旋（反例对照见 SpinNoBackoffDemoTest）。
     */
    @Test
    void lockWithBackoffExhaustsAndReturnsNull() {
        String key = CLEANUP.keyPrefix() + "lock:backoff-exhaust";
        String owner = simpleRedisLock.tryLock(key, Duration.ofSeconds(10));
        assertThat(owner).isNotNull();

        long start = System.currentTimeMillis();
        String result = simpleRedisLock.lockWithBackoff(key, Duration.ofSeconds(5), 3);
        long elapsed = System.currentTimeMillis() - start;

        assertThat(result).as("重试耗尽必须返回 null 快速失败").isNull();
        assertThat(elapsed).as("两次退避睡眠（≥25+50ms）必须真实发生").isGreaterThanOrEqualTo(70L);
        assertThat(elapsed).as("3 次尝试不应拖过 1.5s（退避封顶纪律）").isLessThan(1500L);

        assertThat(simpleRedisLock.unlock(key, owner)).isTrue();
    }

    /**
     * 【文章 27-16】maxAttempts=1：纯单次尝试，失败立即返回不睡眠。
     * 与耗尽测试互补——证明"最后一次失败不再睡退避"的分支正确。
     */
    @Test
    void singleAttemptFailsFastWithoutSleep() {
        String key = CLEANUP.keyPrefix() + "lock:single-attempt";
        String owner = simpleRedisLock.tryLock(key, Duration.ofSeconds(10));
        assertThat(owner).isNotNull();

        long start = System.currentTimeMillis();
        assertThat(simpleRedisLock.lockWithBackoff(key, Duration.ofSeconds(5), 1)).isNull();
        assertThat(System.currentTimeMillis() - start)
                .as("单次尝试不含任何退避睡眠").isLessThan(300L);

        assertThat(simpleRedisLock.unlock(key, owner)).isTrue();
    }

    /**
     * 【文章 27-16】中断纪律：退避睡眠被中断时恢复中断标志并返回 null。
     * 编排：工作线程跑 lockWithBackoff，主线程轮询线程栈帧——
     * "Thread.sleep 帧且调用方恰是 SimpleRedisLock.lockWithBackoff"
     * 才 interrupt→InterruptedException→主代码恢复标志后返回 null。
     * ★云延迟校正（云 8.2.13 首跑 result 停留 "not-finished" 的根因）：
     * 旧编排盲断 TIMED_WAITING——本地首次 tryLock 毫秒级完成、退避
     * sleep 25~50ms 占绝对主体，命中睡眠态几乎必然；云 RTT≈40ms 与
     * 首睡同量级，TIMED_WAITING 约半概率是 Lettuce 命令 await——
     * interrupt 落在 await 上抛 RedisCommandInterruptedException 逃逸，
     * worker 死亡，result 永远停在 "not-finished"（纯延迟 flaky，非生产
     * 缺陷）。栈帧检查精确区分两种 TIMED_WAITING，interrupt 只落退避睡眠。
     * 踩坑记录：绝不能"主线程预置中断标志再调 lockWithBackoff"——Lettuce
     * 命令 await 先检查中断标志，第一次 tryLock 就抛 RedisSystemException
     * （Redis command interrupted），根本走不到退避 sleep，测的不是目标分支。
     */
    @Test
    void lockWithBackoffRestoresInterruptFlag() throws InterruptedException {
        String key = CLEANUP.keyPrefix() + "lock:interrupt";
        String owner = simpleRedisLock.tryLock(key, Duration.ofSeconds(10));
        assertThat(owner).isNotNull();

        AtomicReference<String> result = new AtomicReference<>("not-finished");
        AtomicReference<Boolean> interruptFlag = new AtomicReference<>(false);
        Thread worker = new Thread(() -> {
            result.set(simpleRedisLock.lockWithBackoff(key, Duration.ofSeconds(5), 5));
            // 读取并清除工作线程自己的中断标志：断言"确实被恢复"且不泄漏
            interruptFlag.set(Thread.interrupted());
        }, "lock-backoff-interrupt");
        worker.start();

        // 轮询到"恰在退避睡眠"再中断：栈帧检查区分 Lettuce await
        // （也是 TIMED_WAITING）与 Thread.sleep——云 RTT 下两者同量级，
        // 盲断状态会误命中 await 导致 interrupt 逃逸、worker 死亡
        long deadline = System.currentTimeMillis() + 5000;
        while (!isInBackoffSleep(worker) && System.currentTimeMillis() < deadline) {
            Thread.sleep(5);
        }
        assertThat(isInBackoffSleep(worker))
                .as("工作线程必须恰在 lockWithBackoff 的退避睡眠中（栈帧精确命中）").isTrue();
        worker.interrupt();
        worker.join(5000);

        assertThat(result.get()).as("睡眠被中断必须返回 null（快速失败）").isNull();
        assertThat(interruptFlag.get())
                .as("中断标志必须被恢复（吞中断会让线程池 shutdownNow 失效）").isTrue();

        assertThat(simpleRedisLock.unlock(key, owner)).isTrue();
    }

    /**
     * 【文章 27-16】栈帧探针：worker 是否恰停在 lockWithBackoff 内的
     * Thread.sleep 上。TIMED_WAITING 有两种来源——Lettuce 命令 await
     * （等 Redis 回复）与退避 Thread.sleep，只有后者才是本测试的
     * 中断目标。判据：栈中存在 Thread.sleep 帧且其调用方帧（下一帧）
     * 恰是 SimpleRedisLock.lockWithBackoff。getStackTrace 是目标线程
     * 快照，瞬时状态可能漂移，由调用方轮询重试。
     */
    private static boolean isInBackoffSleep(Thread worker) {
        if (worker.getState() != Thread.State.TIMED_WAITING) {
            return false;
        }
        StackTraceElement[] stack = worker.getStackTrace();
        for (int i = 0; i + 1 < stack.length; i++) {
            if ("java.lang.Thread".equals(stack[i].getClassName())
                    && "sleep".equals(stack[i].getMethodName())
                    && SimpleRedisLock.class.getName().equals(stack[i + 1].getClassName())
                    && "lockWithBackoff".equals(stack[i + 1].getMethodName())) {
                return true;
            }
        }
        return false;
    }

    /** 【文章 27-16】类级清场：SCAN 本 runId 前缀 + UNLINK 批删，绝不越界 */
    @AfterAll
    static void cleanupKeys() {
        CLEANUP.cleanup();
    }
}