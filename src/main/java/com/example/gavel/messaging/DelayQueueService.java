package com.example.gavel.messaging;

import com.example.gavel.common.RedisKeyConstants;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * 【文章 27-6】延时队列·ZSet 路线（score=到期时间戳）：到点抢占消费。
 *
 * <p>四问框架：
 * <ol>
 *   <li><b>解决什么问题</b>：订单 30 分钟未支付自动关闭、场次到点
 *       自动落槌——"未来某时刻执行某动作"。核心诉求是到期触发 +
 *       多实例不重复执行 + 任务可审计（在途任务随时可查可撤）。</li>
 *   <li><b>不用会怎样</b>：数据库轮询 deal_order 全表扫"到期未付"——
 *       每秒一次全表扫描压库，且扫描间隔决定触发精度；JDK
 *       DelayQueue/ScheduledExecutor 纯内存——进程重启任务全丢，
 *       多实例各跑各的重复执行。ZSet 把"到期时间"做进 score，
 *       任务持久在 Redis，任何实例都能消费。</li>
 *   <li><b>替代方案（只列同等或更优）</b>：RocketMQ/Kafka 延时消息在
 *       持久可靠性上更优——引擎级不丢承诺 + 死信队列 + 消费重试，
 *       核心交易延时（支付关单）生产上应上专业 MQ；Redis ZSet 路线
 *       的优势是零额外组件、任务可 ZRANGE 审计可 ZREM 撤销，
 *       适合平台内轻量延时。Redisson RDelayedQueue 是另一条路线
 *       （见 RedissonDelayQueueService 的对照注释：客户端转移任务
 *       的单点风险），本路线数据全在服务端，无客户端单点。</li>
 *   <li><b>利用 Redis 什么性质 / 适用边界</b>：ZSet skiplist 按
 *       score 有序——ZRANGEBYSCORE key 0 now LIMIT 0 50 一次取出
 *       "已到期"的最多 50 条（O(logN+M)），LIMIT 截断防大批量阻塞。
 *       抢占核心：ZREM key member 返回 1 才是抢到——单线程原子保证
 *       多实例同时 ZREM 同一成员只有一个回 1，天然去重无需额外锁。
 *       边界：ZREM 成功后处理失败任务即丢（at-most-once 抢占），
 *       故业务必须幂等 + 兜底扫描双保险（findByStatusAndPayDeadlineBefore，
 *       预留能力：主代码当前无驻留定时调用方）；
 *       轮询间隔决定触发精度（秒级），毫秒级精度场景不适用。</li>
 * </ol>
 *
 * <p>键契约：队列键 = DELAY_QUEUE + "order"（冻结契约，落槌产出
 * ORDER_CLOSE 投递于此）；轮询锁键 = 前缀 + "poll:lock"（派生自
 * 同一命名空间，测试注入前缀后锁键一并隔离）。
 * 消息体：{"type":"ORDER_CLOSE","orderId":...,"orderNo":"..."} /
 * {"type":"SESSION_END","sessionId":...}，score=到期 epochMillis。
 *
 * <p>★服务器配置（任务23）——appendonly/appendfsync/save（ZSet 队列键不可再生）：
 * ZADD/ZRANGEBYSCORE/ZREM 命令本身开箱即用无需额外配置；需要服务器侧配置的是
 * 持久化——任务全在内存，默认 appendonly no 时重启即空库：未执行的关单/落槌
 * 任务全丢（DB 兜底扫描 findByStatusAndPayDeadlineBefore 只覆盖订单关单，
 * 且为预留能力、当前无驻留调用方；SESSION_END 落槌任务没有兜底）。
 * <ul>
 *   <li><b>appendonly yes</b>：默认 no——开 AOF 每条写命令追加进日志，重启回放
 *       恢复。运行时 CONFIG SET appendonly yes 亦可（触发 AOF 重写，未 CONFIG
 *       REWRITE 则重启丢失）；生产姿势 conf 持久化＋重启（模板已在位）。</li>
 *   <li><b>appendfsync everysec</b>：默认 everysec——每秒刷盘宕机最多丢 1 秒；
 *       always 每写 fsync 吞吐掉数量级；no 交 OS（Linux 约 30 秒）丢失窗口
 *       不可控。conf/CONFIG SET 两态皆可。</li>
 *   <li><b>save 三档（900 1/300 10/60 10000）</b>：RDB 冷备第二保险，紧凑二进制
 *       适合定时拷走异地；7.0+ 出厂默认 3600 1/300 100/60 10000，模板显式旧三档
 *       防漂移。conf＋重启。</li>
 *   <li><b>淘汰保护</b>：队列键无 TTL，volatile-lru 天然免淘汰——allkeys-lru 会把
 *       队列键一并淘汰（任务丢失），权衡见 conf 的 maxmemory-policy 段；轮询锁键
 *       带短租约可再生（丢了下一轮重新抢），与队列键性质不同。</li>
 * </ul>
 * 互引：deploy/redis-production.conf（AOF/RDB 段）与文章 27 ch18。
 */
@Service
public class DelayQueueService {

    /** 日志：抢占/消费轨迹留痕，延时队列排查第一现场 */
    private static final Logger log = LoggerFactory.getLogger(DelayQueueService.class);

    /** 单轮批量上限：ZRANGEBYSCORE LIMIT 0 50，防到期洪峰一次拉爆 */
    private static final int BATCH_LIMIT = 50;

    /** 字符串模板：ZSet 命令族挂在 opsForZSet */
    private final StringRedisTemplate redis;

    /** 任务分派器：到点后的业务动作单点收敛（双路线共用） */
    private final DelayTaskDispatcher dispatcher;

    /** Redisson 客户端：轮询分布式锁（多实例只放一个进轮询，可选优化） */
    private final RedissonClient redisson;

    /** 延时队列键前缀：生产 = RedisKeyConstants.DELAY_QUEUE（gavel:delay:） */
    private final String delayPrefix;

    /** 【文章 27-6】生产构造器：前缀委托冻结常量，三依赖构造器注入 */
    @Autowired
    public DelayQueueService(StringRedisTemplate redis, DelayTaskDispatcher dispatcher,
                             RedissonClient redisson) {
        this(redis, dispatcher, redisson, RedisKeyConstants.DELAY_QUEUE);
    }

    /** 【文章 27-6】全参构造器：测试注入 TEST_PREFIX 命名空间 */
    public DelayQueueService(StringRedisTemplate redis, DelayTaskDispatcher dispatcher,
                             RedissonClient redisson, String delayPrefix) {
        this.redis = redis;
        this.dispatcher = dispatcher;
        this.redisson = redisson;
        this.delayPrefix = delayPrefix;
    }

    /**
     * 【文章 27-6】投递延时任务（ZADD queue score member）。
     * 语法：opsForZSet().add(key, member, score)——member=任务 JSON，
     * score=到期时刻 epochMillis。同一任务体重复投递会覆盖 score
     * （ZSet member 唯一），改期场景天然支持。
     * 业务：落槌建单后投 ORDER_CLOSE（score=payDeadline）；
     * 场次排期投 SESSION_END（score=endTime）。
     * 返回是否新增（false=同成员已存在，仅更新了到期时间）。
     */
    public boolean schedule(String payloadJson, long dueEpochMillis) {
        Boolean added = redis.opsForZSet().add(queueKey(), payloadJson, dueEpochMillis);
        return Boolean.TRUE.equals(added);
    }

    /**
     * 【文章 27-6】撤销延时任务（ZREM）。
     * 业务：订单提前支付后撤销关单任务（不撤也行——消费时状态门禁
     * 会跳过已支付订单，撤销只是省一次空跑）。返回是否真的删掉。
     */
    public boolean cancel(String payloadJson) {
        Long removed = redis.opsForZSet().remove(queueKey(), payloadJson);
        return removed != null && removed > 0;
    }

    /**
     * 【文章 27-6】到点消费一轮（核心抢占逻辑）。
     * 三步逐行讲：
     * ① ZRANGEBYSCORE queue 0 now LIMIT 0 50——score ≤ now 即已到期，
     *    按 score 升序取最先到期的 50 条（rangeByScore 带 offset/count
     *    重载即 LIMIT 子句）；
     * ② 逐条 ZREM queue member——返回 1 才是本实例抢到（单线程原子，
     *    多实例并发只有一个回 1），回 0 说明被别的实例抢走，跳过；
     * ③ 抢到后 dispatcher.dispatch(member) 执行业务动作。
     * 抢占后处理失败任务即丢——幂等 + 兜底扫描是配套纪律（见类注释）。
     * 参数 now 显式传入：测试用固定时钟确定性断言，生产传系统时间。
     * 返回本轮实际处理（抢到）的任务数。
     */
    public int pollDue(long nowEpochMillis) {
        Set<String> due = redis.opsForZSet().rangeByScore(queueKey(), 0, nowEpochMillis, 0, BATCH_LIMIT);
        if (due == null || due.isEmpty()) {
            return 0;
        }
        int processed = 0;
        for (String member : due) {
            Long removed = redis.opsForZSet().remove(queueKey(), member);
            if (removed == null || removed != 1) {
                continue; // 被其他实例抢走——ZREM 原子去重，无需额外锁
            }
            dispatcher.dispatch(member);
            processed++;
        }
        return processed;
    }

    /**
     * 【文章 27-6】定时轮询（@Scheduled fixedDelay=1s）+ 分布式锁可选。
     * 语法：fixedDelay 上一轮结束后再等 1s，轮次不重叠；
     * SchedulingConfig 已 @EnableScheduling（骨架期堵死静默失效坑）。
     * 锁优化：tryLock(0, 10s) 非阻塞抢——抢不到立即跳过本轮
     * （别的实例在轮询），抢到才 pollDue。锁是性能优化不是正确性
     * 必需：正确性由 ZREM==1 抢占保证，无锁多实例同轮也只是空跑。
     * leaseTime=10s 显式给定：轮询秒级完成，不依赖看门狗续期；
     * finally 里 isHeldByCurrentThread 校验后才 unlock——防误删他人锁
     * （与 RedisScripts.COMPARE_AND_DEL_SCRIPT 同一纪律的对象 API 形态）。
     */
    @Scheduled(fixedDelay = 1000)
    public void pollScheduled() {
        RLock lock = redisson.getLock(delayPrefix + "poll:lock");
        boolean acquired = false;
        try {
            acquired = lock.tryLock(0, 10, TimeUnit.SECONDS);
            if (acquired) {
                pollDue(System.currentTimeMillis());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("延时轮询锁等待被中断，本轮跳过");
        } finally {
            if (acquired && lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }

    /**
     * 【文章 27-6】在途任务审计（ZRANGE 0 -1 WITHSCORES 的简化形态）。
     * 返回全部未到期任务数（ZCARD）——运维看板"延时队列积压"指标；
     * 需要明细时 ZRANGE 带分数可逐条看到期时刻（本方法只给计数）。
     */
    public long pendingCount() {
        Long size = redis.opsForZSet().zCard(queueKey());
        return size == null ? 0 : size;
    }

    /** 【文章 27-6】队列键拼装：DELAY_QUEUE + "order"（冻结契约键形） */
    private String queueKey() {
        return delayPrefix + "order";
    }
}