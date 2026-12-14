package com.example.gavel.bid;

import com.example.gavel.common.RedisKeyConstants;
import org.redisson.api.RSemaphore;
import org.redisson.api.RedissonClient;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;

/**
 * 【文章 27-16】号牌信号量服务：RSemaphore 控制场次并发出价容量，100ms 快速失败。
 *
 * <p>═══ 类头四问 ═══
 *
 * <p><b>① 为什么用它（不用会怎样）</b>：拍卖厅的号牌（竞买资格凭证）数量有限，
 * 线上场次同理——同一场次允许同时进行的出价流程必须有容量上限，否则开拍瞬间
 * 万人齐价，锁竞争与 DB 连接池被瞬时洪峰打穿。信号量把"容量"物化成可原子
 * 扣减/归还的许可数：拿到号牌才出价，出完归还，后来者快速失败去排队/重试。
 * 单机 Semaphore 只限得住本 JVM，多实例下总并发=单机许可×实例数，容量失控。
 *
 * <p><b>② 利用 Redis 的什么性质</b>：
 * <ul>
 *   <li><b>String 计数 + 内部 Lua 原子性</b>：RSemaphore 在 Redis 里是一个
 *       整数键（剩余许可数），tryAcquire 的"读余量→判断&gt;0→减 1"由内置
 *       Lua 脚本原子完成——两个实例同时抢最后一张号牌，只有一个成功；</li>
 *   <li><b>Pub/Sub 归还通知</b>：release 归还许可时向内部频道发消息，
 *       等待者被唤醒再抢，替代轮询；</li>
 *   <li><b>trySetPermits 只设一次</b>：初始化脚本判断键不存在才写入许可数，
 *       多实例同时初始化不会把许可数覆盖叠加（幂等初始化）。</li>
 * </ul>
 *
 * <p><b>③ 怎么实现</b>：initPermits 用 trySetPermits(SEMAPHORE_PADDLE+sessionId, n)
 * 幂等初始化；tryAcquire 先查 isExists——不存在按契约裁定降级放行（见下），
 * 存在则 tryAcquire(100ms) 限时等待快速失败；release 归还（仅真实扣减过才调）。
 *
 * <p><b>④ 同等或更优替代（只列同等或更好，附边界）</b>：
 * <ul>
 *   <li><b>DB CAS 扣减（持久正确性更优）</b>：UPDATE paddle SET stock=stock-1
 *       WHERE session_id=? AND stock&gt;=1，影响行数 1=扣减成功——号牌余量
 *       随业务数据落盘，Redis 故障/重启不丢状态，绝不会超发。代价是每次扣减
 *       走 DB 行锁，高并发下吞吐低于内存信号量。号牌是"资格"不是"钱"，
 *       丢状态可从 DB 重建，Redis 信号量+DB 兜底是吞吐与正确性的平衡点；
 *       若号牌发放本身涉及收费，必须 DB CAS 为准（对照 demo.rate.DbCasStockDemo）；</li>
 *   <li><b>Redis 原生 DECR+判断 Lua（同等，原理等价）</b>：AtomicStockService
 *       的 check-and-decr 即手写版，无 Redisson 依赖；本类胜在等待通知与
 *       生态统一。</li>
 * </ul>
 *
 * <p>═══ 未初始化降级边界（契约裁定，生产语义讲清） ═══
 * 信号量键不存在（场次创建流程未跑/预热未执行）时 tryAcquire 降级放行：
 * 保证冒烟与测试可跑，不因基础设施未就绪阻断核心链路。<b>生产建议</b>：
 * 场次创建时必须同步 initPermits（与场次落库同事务编排），监控对
 * "降级放行"打点告警——长期降级意味着容量控制形同虚设，必须修复初始化链路。
 * 降级放行不创建键、不扣许可，因此 release 绝不能在降级路径调用
 * （对不存在的键 release 会凭空建出 1 许可的信号量，容量语义被污染）——
 * 用 AcquireResult 三态区分"真实扣减/降级放行/拒绝"，调用方只对 ACQUIRED 归还。
 *
 * <p>语法机制：tryAcquire(100, MILLISECONDS) 是 Redisson 的限时等待重载，
 * 内部订阅归还通知，超时返回 false；InterruptedException 恢复中断标志后
 * 按拒绝处理（请求路径不吞中断）。isExists 走 EXISTS 命令，O(1)。
 */
@Component
public class PaddleSemaphoreService {

    /** 抢号牌最长等待：100ms。请求路径延迟预算纪律——抢不到快速失败，不拖死线程池 */
    private static final long ACQUIRE_WAIT_MILLIS = 100;

    /** 唯一依赖：Redisson 客户端（信号量分布式对象来源） */
    private final RedissonClient redisson;

    /** 【文章 27-16】构造器注入：final 不可变，显式可测试 */
    public PaddleSemaphoreService(RedissonClient redisson) {
        this.redisson = redisson;
    }

    /**
     * 【文章 27-16】抢号牌结果三态：调用方据此决定是否归还、是否拒绝。
     * ACQUIRED=真实扣减了一个许可（finally 必须 release）；
     * DEGRADED=键不存在降级放行（未扣减，绝不 release）；
     * REJECTED=许可耗尽或等待超时（业务拒绝）。
     */
    public enum AcquireResult {
        /** 真实扣减成功：持有许可，用完必须归还 */
        ACQUIRED,
        /** 降级放行：信号量未初始化，未扣减任何许可 */
        DEGRADED,
        /** 拒绝：许可耗尽/超时/线程中断 */
        REJECTED
    }

    /**
     * 【文章 27-16】幂等初始化场次号牌许可数：trySetPermits 只在不存在的时设置。
     *
     * <p>业务作用：场次创建时调用，n=该场次发放的号牌总数。多实例同时
     * 初始化只有一个成功（内部 Lua 判断+写入原子），其余返回 false 不覆盖——
     * 严禁 setPermits 直接覆盖：运行中覆盖会把已扣减的余量重置，凭空超发号牌。
     *
     * @param sessionId 场次 id（键后缀）
     * @param permits   号牌总数（≥1）
     * @return true=本次初始化成功；false=已初始化过（幂等跳过）
     */
    public boolean initPermits(long sessionId, int permits) {
        RSemaphore semaphore = redisson.getSemaphore(RedisKeyConstants.SEMAPHORE_PADDLE + sessionId);
        return semaphore.trySetPermits(permits);
    }

    /**
     * 【文章 27-16】抢一张号牌：存在则 100ms 限时扣减，不存在降级放行。
     *
     * <p>业务作用：出价主链路第二道闸（限流之后）。容量耗尽时快速失败，
     * 前端转"当前出价人数已满，请稍后重试"。
     *
     * <p>语法机制：isExists→tryAcquire 两步之间键可能被并发初始化/删除——
     * 降级判断是"尽力而为"的契约裁定路径，不是强一致断言；真实扣减的
     * 原子性由 tryAcquire 内部 Lua 保证，与 isExists 的窗口无关。
     *
     * @param sessionId 场次 id
     * @return 三态结果（见 AcquireResult）
     */
    public AcquireResult tryAcquire(long sessionId) {
        RSemaphore semaphore = redisson.getSemaphore(RedisKeyConstants.SEMAPHORE_PADDLE + sessionId);
        if (!semaphore.isExists()) {
            // 契约裁定：未初始化降级放行（生产应强制初始化+告警，见类注释边界）
            return AcquireResult.DEGRADED;
        }
        try {
            // 限时等待 100ms：内部订阅归还通知，超时 false（非自旋轮询）
            boolean acquired = semaphore.tryAcquire(ACQUIRE_WAIT_MILLIS, TimeUnit.MILLISECONDS);
            return acquired ? AcquireResult.ACQUIRED : AcquireResult.REJECTED;
        } catch (InterruptedException e) {
            // 恢复中断标志：线程池 shutdownNow 依赖它感知中断，吞掉会阻碍关停
            Thread.currentThread().interrupt();
            return AcquireResult.REJECTED;
        }
    }

    /**
     * 【文章 27-16】归还号牌：许可数 +1 并通知等待者。仅 ACQUIRED 路径可调用。
     *
     * <p>业务作用：出价流程结束（无论成败）归还容量，让下一个竞买人进场。
     * 借还纪律与 JDK Semaphore 一致：谁扣减谁归还、扣多少还多少。
     *
     * <p>语法机制：release 内部 Lua 原子 +1 并发布归还通知。防御性 isExists
     * 检查：键已不存在（被运维清理/过期）时跳过——对不存在的键 release 会
     * 凭空创建 1 许可的信号量，污染容量语义。
     *
     * @param sessionId 场次 id
     */
    public void release(long sessionId) {
        RSemaphore semaphore = redisson.getSemaphore(RedisKeyConstants.SEMAPHORE_PADDLE + sessionId);
        if (semaphore.isExists()) {
            semaphore.release();
        }
    }

    /**
     * 【文章 27-16】查剩余号牌数：监控/展示用，非扣减依据。
     *
     * <p>语法机制：availablePermits 走 GET 读整数键；键不存在返回 0
     * （Redisson 语义）——监控侧须区分"耗尽"与"未初始化"，配合 isExists 判断。
     *
     * @param sessionId 场次 id
     * @return 剩余许可数（未初始化时为 0）
     */
    public int availablePermits(long sessionId) {
        return redisson.getSemaphore(RedisKeyConstants.SEMAPHORE_PADDLE + sessionId).availablePermits();
    }
}