package com.example.gavel.bid;

import com.example.gavel.common.RedisKeyConstants;
import org.redisson.api.RCountDownLatch;
import org.redisson.api.RedissonClient;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

/**
 * 【文章 27-16】开拍闸门服务：RCountDownLatch 让"全部拍品就绪"成为统一开拍信号。
 *
 * <p>═══ 类头四问 ═══
 *
 * <p><b>① 为什么用它（不用会怎样）</b>：场次开拍前，每件拍品都要完成预热
 * （详情缓存/随机码反查键/排行榜初始化）。开拍指令必须等<b>所有</b>拍品
 * 就绪才发出——否则竞买人冲进未预热的拍品，缓存穿透打 DB、随机码校验
 * 大面积降级。JDK CountDownLatch 只在本 JVM 内计数：预热任务分散在多个
 * 实例上执行，单机门闩根本看不到别的实例的完成进度。分布式门闩把计数
 * 放进 Redis，所有实例共享同一个"还差几件"的事实。
 *
 * <p><b>② 利用 Redis 的什么性质</b>：
 * <ul>
 *   <li><b>String 计数 + 内部 Lua 原子性</b>：RCountDownLatch 在 Redis 里
 *       是一个整数键（剩余计数），countDown 的"减 1+判断归零+通知"由内置
 *       Lua 原子完成——多实例并发 countDown 不会丢计数（对比 GET-1-SET 三步
 *       的丢失更新）；</li>
 *   <li><b>Pub/Sub 归零通知</b>：计数归零时向内部频道发布消息，所有实例上
 *       await 的线程同时被唤醒——开拍信号天然广播到全集群；</li>
 *   <li><b>trySetCount 只设一次</b>：初始化判断键不存在才写计数，
 *       重复初始化不会把已经 countDown 过的进度重置回满数。</li>
 * </ul>
 *
 * <p><b>③ 怎么实现</b>：initCount(LATCH_START+sessionId, lotCount) 幂等设计数；
 * 每件拍品预热完成 countDown 一次；开拍编排方 awaitStart 阻塞到归零（带超时）。
 *
 * <p><b>④ 同等或更优替代（只列同等或更好，附边界）</b>：
 * <ul>
 *   <li><b>DB 状态表轮询（持久性更优）</b>：拍品预热状态落库，开拍方轮询
 *       "全部就绪"——进度随业务数据持久，Redis 重启不丢；代价是轮询延迟与
 *       DB 压力。预热进度是瞬态协调信号（丢了可重新预热），门闩更轻更快；
 *       若就绪状态本身是业务事实（如审核通过），必须以 DB 为准；</li>
 *   <li><b>Redis 原生 DECR+Pub/Sub 手写（同等，原理等价）</b>：DECR 原子减 1，
 *       归零方 PUBLISH——手写版把机制摊开，本类胜在 await 的等待/超时/
 *       中断处理已由 Redisson 工程化。</li>
 * </ul>
 *
 * <p>═══ 未初始化降级边界（与号牌信号量同一契约裁定） ═══
 * 门闩键不存在时 getCount 返回 0、await 立即返回 true——闸门默认敞开，
 * 冒烟/测试不因预热未跑而卡死。<b>生产建议</b>：场次创建时同步 initCount，
 * 开拍编排对"键不存在"打点告警；长期敞开意味着开拍不等预热，穿透风险回归。
 *
 * <p>语法机制：await(timeout, unit) 限时等待，超时返回 false（开拍编排据此
 * 走"预热未完成，延迟开拍"分支而非无限等待）；InterruptedException 恢复
 * 中断标志后按未就绪处理。trySetCount 返回 boolean 表达"本次是否真的设置"。
 */
@Component
public class AuctionStartLatchService {

    /** 唯一依赖：Redisson 客户端（门闩分布式对象来源） */
    private final RedissonClient redisson;

    /** 【文章 27-16】构造器注入：final 不可变，显式可测试 */
    public AuctionStartLatchService(RedissonClient redisson) {
        this.redisson = redisson;
    }

    /**
     * 【文章 27-16】幂等设置开拍计数：trySetCount 只在不存在的时写入。
     *
     * <p>业务作用：场次创建时调用，lotCount=该场次拍品总数。每件拍品
     * 预热完成 countDown 一次，归零即全部就绪。重复初始化返回 false
     * 不覆盖——严禁 setCount 运行中重置：会把已完成的进度抹掉，开拍永远等不齐。
     *
     * @param sessionId 场次 id（键后缀）
     * @param lotCount  拍品总数（≥1）
     * @return true=本次设置成功；false=已设置过（幂等跳过）
     */
    public boolean initCount(long sessionId, long lotCount) {
        RCountDownLatch latch = redisson.getCountDownLatch(RedisKeyConstants.LATCH_START + sessionId);
        return latch.trySetCount(lotCount);
    }

    /**
     * 【文章 27-16】一件拍品就绪：计数原子减 1，归零时通知所有等待者。
     *
     * <p>业务作用：预热任务每完成一件拍品调用一次。多实例并发 countDown
     * 由内部 Lua 保证不丢计数。计数已归零后再 countDown 是 no-op（不会减成负数）。
     *
     * @param sessionId 场次 id
     */
    public void countDown(long sessionId) {
        redisson.getCountDownLatch(RedisKeyConstants.LATCH_START + sessionId).countDown();
    }

    /**
     * 【文章 27-16】等待开拍信号：阻塞到计数归零或超时。
     *
     * <p>业务作用：开拍编排方的闸门——await 返回 true 才发出开拍指令。
     * 超时返回 false 走"延迟开拍"分支，绝不无限等待拖死编排线程。
     *
     * <p>语法机制：键不存在时计数视为 0，await 立即 true（降级敞开，
     * 见类注释边界）；InterruptedException 恢复中断标志后返回 false。
     *
     * @param sessionId 场次 id
     * @param timeout   最长等待时长
     * @return true=全部就绪（或门闩未初始化降级敞开）；false=超时/中断
     */
    public boolean awaitStart(long sessionId, Duration timeout) {
        RCountDownLatch latch = redisson.getCountDownLatch(RedisKeyConstants.LATCH_START + sessionId);
        try {
            return latch.await(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            // 恢复中断标志：让上层感知中断，绝不吞掉
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * 【文章 27-16】查剩余未就绪件数：监控/进度展示用。
     *
     * @param sessionId 场次 id
     * @return 剩余计数（键不存在返回 0——须配合业务判断区分"全就绪"与"未初始化"）
     */
    public long remaining(long sessionId) {
        return redisson.getCountDownLatch(RedisKeyConstants.LATCH_START + sessionId).getCount();
    }
}