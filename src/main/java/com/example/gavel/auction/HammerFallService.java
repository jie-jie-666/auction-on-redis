package com.example.gavel.auction;

import com.example.gavel.common.BusinessException;
import com.example.gavel.common.RedisKeyConstants;
import com.example.gavel.entity.AuctionSession;
import com.example.gavel.entity.BidRecord;
import com.example.gavel.entity.DealOrder;
import com.example.gavel.entity.Lot;
import com.example.gavel.repository.AuctionSessionRepository;
import com.example.gavel.repository.BidRecordRepository;
import com.example.gavel.repository.DealOrderRepository;
import com.example.gavel.repository.LotRepository;
import com.example.gavel.scenario.IdService;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * 【文章 27-16】落槌服务：拍卖行"一槌定音"的事务编排核心。
 *
 * <p>四问框架：
 * <ol>
 *   <li><b>解决什么问题</b>：落槌瞬间要把三件事绑成一个原子事实——
 *       ①拍品置 DEAL、②生成成交订单（最高出价者竞得）、③对外发出
 *       成交事件（Stream）并投递 30 分钟支付倒计时（延时 ZSet）。
 *       任何一步单独成功而其他步失败，都会出现"半成交态"：
 *       拍品成交了却没订单（用户付不了款）、订单建了却没倒计时
 *       （超时单永远挂着）。无出价则走流拍分支：只置 PASSED 不建单。</li>
 *   <li><b>不用会怎样</b>：不做事务编排——置 DEAL 后建单失败，
 *       拍品卡在"成交但无凭证"；不做分布式锁——两个实例同时对
 *       同一拍品落槌（定时任务与人工触发撞车），可能生成两张订单
 *       （orderNo 唯一约束只防重号不防重单）；不做状态门禁——
 *       重复落槌把已 DEAL 的拍品再建一单。</li>
 *   <li><b>替代方案（只列同等或更优）</b>：RocketMQ 事务消息在
 *       "DB 与消息的最终一致"上更优——half 消息 + 本地事务 + 回查，
 *       引擎级保证"订单落库则消息必达"；本地消息表（Outbox 模式）
 *       同样更优——事件与订单同库同事务写入，中继轮询补发，
 *       彻底消除"DB 回滚但 Redis 已写入"的窗口。本服务按任务书
 *       在 @Transactional 内联 XADD/ZADD（演示口径：展示事务边界
 *       与消息产出的编排位置），并在方法注释标明 afterCommit
 *       升级接缝——生产化第一步就是把 Redis 写入挪到事务提交后。</li>
 *   <li><b>利用 Redis 什么性质 / 适用边界</b>：三处各用一种性质——
 *       ①RLock（SET NX PX + Lua 校验释放）：单线程原子抢锁保证
 *       同一拍品同一时刻只有一个落槌者，锁键 LOCK+"lot:"+lotId
 *       粒度到单件（不同拍品并行落槌互不阻塞）；②Stream（rax 树
 *       + listpack + PEL）：XADD 产出成交事件，消费组 at-least-once
 *       语义保证下游结算不漏单；③ZSet（skiplist 按 score 有序）：
 *       ZADD score=payDeadline epochMillis，到点由 DelayQueueService
 *       ZREM==1 抢占消费触发关单。边界：Redis 写入不参与 DB 事务
 *       回滚（见替代方案的 Outbox 升级路径）；锁 leaseTime=30s
 *       显式给定不依赖看门狗——落槌事务毫秒级完成，30s 是崩溃兜底。</li>
 * </ol>
 *
 * <p>锁与事务的层次纪律（★锁包事务，不是事务包锁）：
 * hammerLot 先抢分布式锁，再经 self 代理调 hammerLotInTransaction
 * 开事务，事务提交后才释放锁——若反过来（事务内抢锁、事务提交前
 * 放锁），放锁到提交之间的窗口里另一实例抢到锁读到旧状态，
 * 门禁失效重复建单。self 用 ObjectProvider&lt;HammerFallService&gt;
 * 延迟取代理：this.hammerLotInTransaction() 是自调用，绕过 Spring
 * AOP 代理，@Transactional 静默失效（经典坑）；ObjectProvider 取到
 * 的是容器里的代理对象，调用走代理事务才生效，且延迟解析避免
 * 构造期自引用循环依赖。
 *
 * <p>键契约（冻结）：锁 = LOCK + "lot:" + lotId；成交事件 =
 * STREAM_DEAL（常量带尾冒号但按冻结契约字面直接作完整键使用，
 * 与 DealStreamService 的 streamKey 口径一致）；延时队列 =
 * DELAY_QUEUE + "order"（与 DelayQueueService.queueKey() 一致）。
 * ORDER_CLOSE 消息体：{"type":"ORDER_CLOSE","orderId":&lt;long&gt;,
 * "orderNo":"..."}——orderId 是 JSON 数值，与 DelayTaskDispatcher
 * 的 asLong 解析口径严格一致。
 */
@Service
public class HammerFallService {

    /** 日志：落槌是资金相关关键动作，每个分支（成交/流拍/跳过）必留痕 */
    private static final Logger log = LoggerFactory.getLogger(HammerFallService.class);

    /** 支付窗口：落槌后 30 分钟内须支付，到点未付由延时队列关单 */
    private static final int PAY_WINDOW_MINUTES = 30;

    /** 抢锁等待上限：3s 内抢不到说明另一实例正在落槌，快速失败不排队 */
    private static final long LOCK_WAIT_SECONDS = 3;

    /** 锁租期：30s 显式给定（不启用看门狗续期），持锁实例崩溃后自动释放 */
    private static final long LOCK_LEASE_SECONDS = 30;

    /** 拍品仓储：状态门禁回查 + 单列置 DEAL/PASSED（int 必查） */
    private final LotRepository lotRepository;

    /** 出价流水仓储：findTopByLotId 取最高出价（金额 DESC + id ASC 双键，同额先出价者优先） */
    private final BidRecordRepository bidRecordRepository;

    /** 订单仓储：insert 返回生成主键（status 走 DB 默认 UNPAID，不写入） */
    private final DealOrderRepository dealOrderRepository;

    /** 场次仓储：整场落槌的拍品清单来源 + 场次终态推进 */
    private final AuctionSessionRepository auctionSessionRepository;

    /** 号段发号器：orderNo = "GV" + 号段 id（冻结契约：订单号归 IdService） */
    private final IdService idService;

    /** 字符串模板：XADD 成交事件 / ZADD 延时任务（事务内联产出） */
    private final StringRedisTemplate redis;

    /** Redisson 客户端：落槌互斥锁（粒度到单件拍品） */
    private final RedissonClient redisson;

    /** 自代理提供者：经代理调 @Transactional 方法，堵死自调用事务失效坑 */
    private final ObjectProvider<HammerFallService> selfProvider;

    /** 成交事件键：生产 = RedisKeyConstants.STREAM_DEAL（按冻结契约字面作完整键） */
    private final String streamKey;

    /** 延时队列键前缀：生产 = RedisKeyConstants.DELAY_QUEUE（拼 "order" 成队列键） */
    private final String delayPrefix;

    /** 锁键前缀：生产 = RedisKeyConstants.LOCK（拼 "lot:" + lotId 成锁键） */
    private final String lockPrefix;

    /**
     * 【文章 27-16】生产构造器：键前缀全部委托冻结常量，八依赖构造器注入。
     * ObjectProvider 注入的是"延迟解析句柄"而非实例本身——构造期不触发
     * 自引用解析，getObject() 时才从容器取代理，循环依赖天然化解。
     */
    @Autowired
    public HammerFallService(LotRepository lotRepository,
                             BidRecordRepository bidRecordRepository,
                             DealOrderRepository dealOrderRepository,
                             AuctionSessionRepository auctionSessionRepository,
                             IdService idService,
                             StringRedisTemplate redis,
                             RedissonClient redisson,
                             ObjectProvider<HammerFallService> selfProvider) {
        this(lotRepository, bidRecordRepository, dealOrderRepository, auctionSessionRepository,
                idService, redis, redisson, selfProvider,
                RedisKeyConstants.STREAM_DEAL, RedisKeyConstants.DELAY_QUEUE, RedisKeyConstants.LOCK);
    }

    /**
     * 【文章 27-16】全参构造器：测试注入 TEST_PREFIX 命名空间三前缀。
     * 测试里 selfProvider 用匿名 ObjectProvider 返回"绕过锁的直调壳"
     * 或直接返回被测实例（单测无代理时事务注解本就不生效，
     * 事务语义由 @SpringBootTest 集成路径覆盖）。
     */
    public HammerFallService(LotRepository lotRepository,
                             BidRecordRepository bidRecordRepository,
                             DealOrderRepository dealOrderRepository,
                             AuctionSessionRepository auctionSessionRepository,
                             IdService idService,
                             StringRedisTemplate redis,
                             RedissonClient redisson,
                             ObjectProvider<HammerFallService> selfProvider,
                             String streamKey, String delayPrefix, String lockPrefix) {
        this.lotRepository = lotRepository;
        this.bidRecordRepository = bidRecordRepository;
        this.dealOrderRepository = dealOrderRepository;
        this.auctionSessionRepository = auctionSessionRepository;
        this.idService = idService;
        this.redis = redis;
        this.redisson = redisson;
        this.selfProvider = selfProvider;
        this.streamKey = streamKey;
        this.delayPrefix = delayPrefix;
        this.lockPrefix = lockPrefix;
    }

    /**
     * 【文章 27-16】整场落槌：SESSION_END 延时消息的消费终点。
     * 逐件拍品独立事务落槌（hammerLot 各自抢锁开事务），★刻意不给
     * 整场包一个大事务——一件失败不应回滚其他件的成交（拍卖现场
     * 逐件落槌本就是独立事件），大事务还会长时间占用 DB 连接与锁。
     * 只统计 BIDDING/ON_VIEW 状态的拍品：已 DEAL/PASSED 的跳过
     * （hammerLot 内还有第二道状态门禁，双保险幂等）。
     * 场次终态置 ENDED（int 必查）；重复消费 SESSION_END 时全部
     * 拍品命中门禁返回 SKIPPED，成交数 0，幂等空跑不重复建单。
     * 返回本场成交件数（DelayTaskDispatcher 据此日志留痕）。
     */
    public int hammerFall(long sessionId) {
        AuctionSession session = auctionSessionRepository.findById(sessionId)
                .orElseThrow(() -> new BusinessException(404, "场次不存在：" + sessionId));
        List<Lot> lots = lotRepository.findBySessionId(sessionId);
        int dealt = 0;
        for (Lot lot : lots) {
            String status = lot.getStatus();
            if (!"BIDDING".equals(status) && !"ON_VIEW".equals(status)) {
                continue; // 已终态（DEAL/PASSED）拍品不再落槌——幂等第一道闸
            }
            HammerResult result = hammerLot(lot.getId());
            if ("DEAL".equals(result.getOutcome())) {
                dealt++;
            }
        }
        int rows = auctionSessionRepository.updateStatus(sessionId, "ENDED");
        if (rows != 1) {
            // int 必查：场次刚查到却更新 0 行 = 并发删除，必须暴露而非静默
            throw new BusinessException(500, "场次终态更新未生效：" + sessionId);
        }
        log.info("场次 {}（{}）落槌完成：拍品 {} 件，成交 {} 件",
                sessionId, session.getTitle(), lots.size(), dealt);
        return dealt;
    }

    /**
     * 【文章 27-16】单件落槌（锁包装层）：抢锁 → 经代理开事务 → 放锁。
     * 语法逐行：getLock(LOCK+"lot:"+lotId) 取可重入锁对象（此时尚未
     * 发命令）；tryLock(3, 30, SECONDS) = SET NX PX 抢锁 + 最多等 3s
     * （Redisson 内部订阅解锁通道唤醒等待者，非自旋轮询）；leaseTime
     * 显式 30s 关闭看门狗——落槌事务毫秒级，不需要无限续期，
     * 持锁实例崩溃 30s 后锁自动过期，其他实例可接管。
     * ★selfProvider.getObject() 取容器代理再调 hammerLotInTransaction：
     * 直接 this 调用是自调用，@Transactional 静默失效（AOP 代理只拦截
     * 外部经代理的调用）。finally 里 isHeldByCurrentThread 校验后才
     * unlock——防 leaseTime 到期锁已被他人抢走时误删他人锁
     * （与 RedisScripts.COMPARE_AND_DEL_SCRIPT 同一纪律的对象 API 形态）。
     * 层次：锁在事务外层——事务提交后才放锁，杜绝"放锁早于提交"窗口。
     */
    public HammerResult hammerLot(long lotId) {
        RLock lock = redisson.getLock(lockPrefix + "lot:" + lotId);
        boolean acquired = false;
        try {
            acquired = lock.tryLock(LOCK_WAIT_SECONDS, LOCK_LEASE_SECONDS, TimeUnit.SECONDS);
            if (!acquired) {
                throw new BusinessException(409, "拍品正在落槌，请稍后重试：" + lotId);
            }
            return selfProvider.getObject().hammerLotInTransaction(lotId);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt(); // 恢复中断标志，不吞中断信号
            throw new BusinessException(500, "落槌锁等待被中断：" + lotId);
        } finally {
            if (acquired && lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }

    /**
     * 【文章 27-16】单件落槌（事务核心）：状态门禁 → 建单/流拍 → 事件产出。
     * @Transactional：置 DEAL 与 insert 订单同事务——任一失败整体回滚，
     * 绝不出现"拍品成交但无订单"的半成交态（rollbackFor 默认覆盖
     * RuntimeException，BusinessException 是 RuntimeException 子类）。
     *
     * <p>分支逐行：
     * ① findById 查空抛 404（Optional 空是正常分支，显式翻译不 NPE）；
     * ② 状态门禁：已 DEAL/PASSED 返回 SKIPPED——幂等第二道闸，
     *    重复落槌（延时消息重投/人工误触发）不重复建单；
     * ③ findTopByLotId 取最高出价（ORDER BY amount DESC, id ASC
     *    LIMIT 1：同额先出价者优先，拍卖惯例）；
     * ④ 有出价：updateStatus("DEAL") int 必查（!=1 抛异常回滚）→
     *    装配订单（orderNo=IdService 号段短号、amount=最高价 BigDecimal
     *    直达不经 double、payDeadline=now+30min、★status 不写入——
     *    INSERT 列清单里没有 status，DB 默认 'UNPAID' 生效）→
     *    insert 返回生成主键 orderId；
     * ⑤ XADD STREAM_DEAL：fields 全字符串（orderNo/lotId/userId/
     *    amount.toPlainString()），MapRecord.create + opsForStream().add
     *    即 XADD key * field value...（RecordId.autoGenerate 服务端
     *    生成 毫秒时间戳-序号 id）；
     * ⑥ ZADD DELAY_QUEUE+"order"：member=ORDER_CLOSE 消息 JSON
     *    （orderId 数值字面量，与 DelayTaskDispatcher.asLong 口径一致；
     *    orderNo 来自 IdService "GV"+纯数字，无引号转义风险，
     *    String.format 拼装确定性且零依赖），score=payDeadline 的
     *    epochMillis（LocalDateTime 无时区，atZone(systemDefault)
     *    转 Instant 取毫秒——全平台统一服务端时区纪律）；
     * ⑦ 无出价：updateStatus("PASSED") int 必查，流拍不建单不发事件。
     *
     * <p>★事务与 Redis 的边界（升级接缝）：XADD/ZADD 在事务内联执行
     * （任务书口径），但 Redis 写入不参与 DB 回滚——若 ⑥ 之后事务
     * 提交失败，Stream/延时队列里会留下"孤儿事件"。生产化升级路径：
     * TransactionSynchronizationManager.registerSynchronization 的
     * afterCommit 回调里再写 Redis（DB 提交成功才产出事件），或
     * Outbox 本地消息表（事件与订单同库同事务，中继补发）。下游消费
     * 侧按 orderNo 幂等（订单不存在即跳过）可消化孤儿事件，
     * DelayTaskDispatcher.closeOrder 的 findById 空分支正是这道防线。
     */
    @Transactional
    public HammerResult hammerLotInTransaction(long lotId) {
        Lot lot = lotRepository.findById(lotId)
                .orElseThrow(() -> new BusinessException(404, "拍品不存在：" + lotId));
        if ("DEAL".equals(lot.getStatus()) || "PASSED".equals(lot.getStatus())) {
            log.info("拍品 {} 已终态 {}，落槌幂等跳过", lotId, lot.getStatus());
            return new HammerResult(lotId, "SKIPPED", null, null, null, null);
        }
        Optional<BidRecord> top = bidRecordRepository.findTopByLotId(lotId);
        if (top.isEmpty()) {
            // 流拍分支：无人出价，只置 PASSED，不建单不发事件不投延时
            int rows = lotRepository.updateStatus(lotId, "PASSED");
            if (rows != 1) {
                throw new BusinessException(500, "拍品流拍状态更新未生效：" + lotId);
            }
            log.info("拍品 {}（{}）无人出价，流拍", lotId, lot.getTitle());
            return new HammerResult(lotId, "PASSED", null, null, null, null);
        }
        BidRecord highest = top.get();
        int rows = lotRepository.updateStatus(lotId, "DEAL");
        if (rows != 1) {
            // int 必查：置 DEAL 未生效必须抛异常回滚，绝不带着旧状态建单
            throw new BusinessException(500, "拍品成交状态更新未生效：" + lotId);
        }
        BigDecimal amount = highest.getAmount();
        LocalDateTime payDeadline = LocalDateTime.now().plusMinutes(PAY_WINDOW_MINUTES);
        DealOrder order = new DealOrder();
        order.setOrderNo(idService.nextOrderNo());
        order.setLotId(lotId);
        order.setUserId(highest.getUserId());
        order.setAmount(amount);
        order.setPayDeadline(payDeadline);
        // status 刻意不 set：INSERT 列清单不含 status，DB 默认 UNPAID 生效
        long orderId = dealOrderRepository.insert(order);

        // XADD 成交事件：fields 全字符串（冻结契约），BigDecimal 用
        // toPlainString 防科学计数法（金额 1E+4 这类形态下游解析会炸）
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("orderNo", order.getOrderNo());
        fields.put("lotId", String.valueOf(lotId));
        fields.put("userId", String.valueOf(highest.getUserId()));
        fields.put("amount", amount.toPlainString());
        RecordId recordId = redis.opsForStream().add(MapRecord.create(streamKey, fields));

        // ZADD 支付倒计时：score=payDeadline epochMillis，到点由
        // DelayQueueService.pollDue 抢占消费 → ORDER_CLOSE 关单
        String payload = String.format(
                "{\"type\":\"ORDER_CLOSE\",\"orderId\":%d,\"orderNo\":\"%s\"}",
                orderId, order.getOrderNo());
        long dueMillis = payDeadline.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
        redis.opsForZSet().add(delayPrefix + "order", payload, dueMillis);

        log.info("拍品 {} 落槌成交：订单 {}（{}），竞得人 {}，成交价 {}，事件 {}，支付截止 {}",
                lotId, orderId, order.getOrderNo(), highest.getUserId(), amount, recordId, payDeadline);
        return new HammerResult(lotId, "DEAL", orderId, order.getOrderNo(), amount, highest.getUserId());
    }
}