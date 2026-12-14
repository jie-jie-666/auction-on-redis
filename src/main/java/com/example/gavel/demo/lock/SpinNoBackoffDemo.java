package com.example.gavel.demo.lock;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * 【文章 27-16】反例 Demo：递归自旋无退避——锁没抢到先把 Redis 打挂。
 * （演进对照：SimpleRedisLock.lockWithBackoff 的指数退避+抖动+上限次数）
 *
 * <p>═══ 类头四问 ═══
 *
 * <p><b>① 为什么用它（不用会怎样）</b>：本类是<b>刻意保留的反例</b>，
 * 不是生产组件。抢锁失败最直觉的写法是"立刻再试"——循环/递归调用
 * SETNX 直到成功。无间隔自旋每秒向 Redis 打出上万次命令：锁还没抢到，
 * Redis 的命令带宽先被耗尽，其他业务（缓存读/限流/会话）全部被拖慢，
 * 抢锁者自己也被服务端反压拖慢——损人不利己。反例实测把 QPS 风暴
 * 量化出来，与退避版同窗口对比，读者一眼看懂退避的价值。
 *
 * <p><b>② 利用 Redis 的什么性质</b>：SET NX 单线程原子互斥（与正例相同）；
 * 反例额外暴露的性质是<b>单线程的带宽共享</b>——Redis 逐条执行命令，
 * 自旋风暴的每条 SETNX 都在挤占其他客户端的命令排队时间。
 *
 * <p><b>③ 怎么实现</b>：spinRecursive 递归调用 setIfAbsent，失败立即
 * 递归重试（无 sleep）。生产级反例是无限递归→StackOverflowError；
 * 本演示加时间预算兜底保证可测试性，但预算内的尝试次数照样是风暴级。
 *
 * <p><b>④ 同等或更优替代（只列同等或更好，附边界）</b>：
 * <ul>
 *   <li><b>指数退避+抖动+上限（更优，正例）</b>：SimpleRedisLock.lockWithBackoff
 *       ——间隔 50→400ms 封顶、随机抖动防惊群、次数耗尽快速失败；</li>
 *   <li><b>Redisson tryLock 订阅等待（更优）</b>：解锁 Pub/Sub 通知唤醒，
 *       零轮询零 QPS 浪费，等待延迟还更低——RedissonLockService.tryWithLock。</li>
 * </ul>
 *
 * <p>语法机制：递归而非 while 循环是任务书指定的反例形态——每层递归
 * 压一个栈帧，无退避时栈深度=尝试次数，生产无限递归直接栈溢出；
 * deadline 用 System.currentTimeMillis 绝对时刻判断（相对累计 sleep
 * 会漂移）。本类只在 demo 包与测试中出现，主链路绝不引用。
 */
@Component
public class SpinNoBackoffDemo {

    /** 唯一依赖：字符串模板（反例直接裸调 setIfAbsent，不走正例封装） */
    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 27-16】构造器注入：final 不可变 */
    public SpinNoBackoffDemo(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 27-16】反例主方法：递归自旋抢锁，无任何退避间隔。
     *
     * <p>业务作用（反例演示）：锁被他人持有期间，统计 budgetMillis 内
     * 裸 SETNX 的尝试次数——与退避版同预算对比，量化 QPS 风暴。
     *
     * <p>语法机制：每层递归=一次 SETNX+一次栈帧。本地内嵌 Redis 单次
     * 往返约 0.1ms，100ms 预算可压上千层栈帧——生产 JVM 默认栈深有限，
     * 无限递归必然 StackOverflowError；这里用时间预算截断保证演示可跑完，
     * 截断的是栈深，不是风暴本身。deadline 绝对时刻判断防相对计时漂移。
     *
     * @param key          锁键（测试用 TestKeyCleanup 前缀键）
     * @param ttl          锁 TTL（抢到才设置；本演示锁被持有，永远抢不到）
     * @param budgetMillis 时间预算（毫秒），耗尽即停止递归
     * @return 预算内的尝试次数（风暴级数字，与退避版对比用）
     */
    public long spinRecursive(String key, Duration ttl, long budgetMillis) {
        long deadline = System.currentTimeMillis() + budgetMillis;
        return spin(key, ttl, deadline, 0);
    }

    /**
     * 【文章 27-16】递归体：失败立即递归，无 sleep——反例的核心病灶。
     * 正例在这一步会 Thread.sleep(退避间隔)，把 QPS 压到个位数/秒。
     */
    private long spin(String key, Duration ttl, long deadline, long attempts) {
        attempts++;
        // SET NX PX：与正例同一条原子命令，问题不在命令而在重试纪律
        Boolean acquired = stringRedisTemplate.opsForValue()
                .setIfAbsent(key, "spin-demo-owner", ttl);
        if (Boolean.TRUE.equals(acquired)) {
            return attempts;
        }
        if (System.currentTimeMillis() >= deadline) {
            // 时间预算耗尽：截断递归（生产反例无此兜底→栈溢出）
            return attempts;
        }
        // 病灶：立即递归重试，零间隔。每递归一层压一个栈帧，
        // 同时向 Redis 打一条 SETNX——CPU/栈/Redis 带宽三重浪费
        return spin(key, ttl, deadline, attempts);
    }
}