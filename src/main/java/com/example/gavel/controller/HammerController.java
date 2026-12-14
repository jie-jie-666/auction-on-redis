package com.example.gavel.controller;

import com.example.gavel.auction.HammerFallService;
import com.example.gavel.auction.HammerResult;
import com.example.gavel.common.Result;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 【文章 27-16】落槌控制器：拍卖成交编排的 HTTP 入口。
 *
 * <p>四问框架：
 * <ol>
 *   <li><b>解决什么问题</b>：拍卖师"落槌"动作——单件拍品定槌
 *       （成交建单/流拍），或整场收官（逐件落槌+场次置 ENDED）。
 *       正常生产链路是 SESSION_END 延时任务到期由
 *       DelayTaskDispatcher 自动触发 hammerFall；本控制器是
 *       拍卖师手动落槌/提前收官的运营入口，两条路复用同一
 *       服务，幂等语义保证"延时触发+手动触发"不重复建单。</li>
 *   <li><b>不用会怎样</b>：把"查出价最高→改状态→建单→发消息"
 *       散落在 controller 里——无事务边界（状态改了单没建）、
 *       无锁（双击/双端并发落槌重复建单）、无幂等（延时任务
 *       重放二次成交）。落槌是资金链路起点，必须收敛到一个
 *       带锁+事务+幂等门禁的服务方法。</li>
 *   <li><b>替代方案（只列同等或更优）</b>：DB 悲观锁
 *       （SELECT ... FOR UPDATE）在"纯 DB 事务内串行化"上更简
 *       ——但锁持有期跨整个事务且占 DB 连接；Redisson 分布式锁
 *       在应用层排队（tryLock 3s 快速失败 409），事务体只包
 *       DB 写，锁与事务解耦（锁包事务：先拿锁→开事务→提交→
 *       放锁，避免"事务未提交锁已释放"的脏读窗口）。消息可靠
 *       投递的更优解是事务 Outbox/RocketMQ 事务消息——本项目
 *       用"DB 事务 + 事务后 Redis 写入 + 下游按 orderNo 幂等"
 *       的演示简化，升级接缝已在服务注释标明。</li>
 *   <li><b>利用 Redis 什么性质 / 适用边界</b>：本控制器自身
 *       不碰 Redis，编排语义全部下沉 HammerFallService——
 *       RLock（Lua 原子抢锁+看门狗续期）串行化同件拍品；
 *       号段 IdService（INCRBY 批量取号）生成 orderNo；
 *       XADD 成交事件进 STREAM_DEAL（消费者组可靠投递）；
 *       ZADD 延时关单任务（score=支付截止 epochMillis）。
 *       边界：★出价写入归 M2（BID_RANK/BID_HISTORY），落槌
 *       只读最高价；建单归 M3，M4 只做结算/支付状态流转。</li>
 * </ol>
 */
@RestController
@RequestMapping("/api/hammer")
public class HammerController {

    /** 落槌服务：锁包事务 + 幂等门禁 + 建单 + Stream/延时双写 */
    private final HammerFallService hammerFallService;

    /** 【文章 27-16】构造器注入 */
    public HammerController(HammerFallService hammerFallService) {
        this.hammerFallService = hammerFallService;
    }

    /**
     * 【文章 27-16】整场落槌：POST /api/hammer/sessions/{sessionId}。
     * 逐件对 BIDDING/ON_VIEW 拍品独立落槌（单件失败不影响其余），
     * 全部处理完后场次置 ENDED，返回成交（DEAL）件数。
     * 幂等：重复调用时已 DEAL/PASSED 的拍品全部 SKIPPED，
     * 成交数计 0，不重复建单——SESSION_END 延时重放安全。
     * 场次不存在 → BusinessException 404（全局异常处理器转
     * Result 错误响应，控制器不 try-catch 业务异常）。
     */
    @PostMapping("/sessions/{sessionId}")
    public Result<Integer> hammerSession(@PathVariable long sessionId) {
        return Result.success(hammerFallService.hammerFall(sessionId));
    }

    /**
     * 【文章 27-16】单件落槌：POST /api/hammer/lots/{lotId}。
     * 返回 HammerResult：outcome=DEAL（成交，带 orderId/orderNo/
     * amount/userId）/ PASSED（无出价流拍）/ SKIPPED（已终态，
     * 幂等跳过）。抢锁失败（3s 内他人持锁）→ 409，前端提示
     * "落槌处理中"稍后重试；拍品不存在 → 404。
     */
    @PostMapping("/lots/{lotId}")
    public Result<HammerResult> hammerLot(@PathVariable long lotId) {
        return Result.success(hammerFallService.hammerLot(lotId));
    }
}