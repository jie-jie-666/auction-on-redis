package com.example.gavel.bid;

import com.example.gavel.common.BusinessException;
import com.example.gavel.common.RedisKeyConstants;
import com.example.gavel.common.TtlConstants;
import com.example.gavel.entity.BidRecord;
import com.example.gavel.entity.Lot;
import com.example.gavel.lock.SimpleRedisLock;
import com.example.gavel.ratelimit.FixedWindowRateLimiter;
import com.example.gavel.repository.BidRecordRepository;
import com.example.gavel.repository.LotRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;

/**
 * 【文章 27-12】【文章 27-16】【文章 29-8】出价主链路：限流→号牌→随机码→防重→分布式锁内读-比-写→派生数据。
 * （本类排行推进执行自写 Lua 脚本 RANK_ADVANCE_SCRIPT，故类/方法双标注三篇）
 *
 * <p>═══ 类头四问 ═══
 *
 * <p><b>① 为什么用它（不用会怎样）</b>：出价是拍卖行最核心的写路径——
 * 推进当前价、落流水、更新排行、广播实时价。没有这道编排：脚本刷价打穿 DB、
 * 并发出价互相覆盖（丢失更新）、双击重复出价、未预热拍品被遍历爬取。
 * 五道闸（限流/号牌/随机码/防重/锁）各挡一类事故，缺一不可。
 *
 * <p><b>② 利用 Redis 的什么性质</b>：
 * <ul>
 *   <li><b>INCR+TTL 原子计数</b>（限流，FixedWindowRateLimiter）：每用户
 *       每窗口出价次数全局精确；</li>
 *   <li><b>信号量原子扣减</b>（号牌，PaddleSemaphoreService）：场次并发容量；</li>
 *   <li><b>GET 读校验</b>（随机码）：RANDOM_CODE+lotId→码，防遍历短码凭证；</li>
 *   <li><b>SET NX+TTL 互斥占位</b>（防重）：24h 内同用户同拍品只认第一次；</li>
 *   <li><b>SET NX PX 分布式锁</b>（SimpleRedisLock）：读-比-写临界区互斥，
 *       释放走共享 Lua COMPARE_AND_DEL（值是自己的 UUID 才删）；</li>
 *   <li><b>EVAL 脚本原子性</b>（排行推进）：ZSCORE 比较+条件 ZADD 只升不降；</li>
 *   <li><b>List 有序+Pub/Sub 广播</b>：LPUSH+LTRIM 定长历史、convertAndSend
 *       实时推送——发布订阅的" fire-and-forget"语义正适合实时价签。</li>
 * </ul>
 *
 * <p><b>③ 怎么实现</b>：placeBid 按五道闸顺序编排；锁内用 TransactionTemplate
 * 把"推进当前价+落流水"包成 DB 事务（int 影响行数必查）；事务提交后再写
 * Redis 派生数据（排行/历史/广播）；finally 释放锁与号牌；失败路径补偿删除
 * 防重占位（否则用户被误锁 24h）。
 *
 * <p><b>④ 同等或更优替代（只列同等或更好，附边界）</b>：
 * <ul>
 *   <li><b>DB 条件更新 CAS（持久正确性更优）</b>：UPDATE lot SET current_price=?
 *       WHERE id=? AND current_price&lt;?——一条 SQL 原子完成比较+推进，
 *       不依赖分布式锁也不会丢失更新，且随事务持久。本链路仍加锁的原因：
 *       临界区不止 DB 写，还有"读 Lot→校验→落流水→派生数据"的复合编排，
 *       锁把整段编排串行化，语义更直观；DB CAS 是锁失效（Redis 故障）时的
 *       最后防线，生产建议两者叠加（本类 updateCurrentPrice 的影响行数检查
 *       即防线的一半，完整 CAS 变体见 demo.rate.DbCasStockDemo 的四问）；</li>
 *   <li><b>Redisson RLock 看门狗（工程完备性更优）</b>：业务耗时不可预估时
 *       自动续期防提前过期；本链路临界区毫秒级且 TTL 10s 余量充足，
 *       手写锁+退避自旋更轻、原理可审计（RedissonLockService 提供看门狗路线）；</li>
 *   <li><b>etcd lease / ZooKeeper 临时顺序节点（正确性更优）</b>：CP 共识
 *       落盘多数派，主从切换不丢锁；Redis 主从异步复制有丢锁窗口。
 *       资金级强一致选 etcd/ZK，出价场景 Redis 锁+DB 兜底已足够。</li>
 * </ul>
 *
 * <p>═══ 事务边界（锁与事务的嵌套顺序，讲透） ═══
 * 正确顺序：<b>先拿锁 → 锁内开事务 → 事务提交 → 再放锁</b>。
 * 若反过来把锁包在事务里（@Transactional 方法内加锁/放锁），放锁发生在
 * 事务提交<b>之前</b>：下一个线程拿到锁读 DB，读到的还是未提交的旧价——
 * 互斥形同虚设，丢失更新回归。本类用 TransactionTemplate 在锁内显式划定
 * 事务边界（不用 @Transactional 注解整个 placeBid：那会把 Redis 调用也包进
 * 事务、且放锁早于提交）。读-比-写三步全部在锁内：锁外只读"存在性/场次归属"
 * 这类不可变属性，当前价必须以锁内读回为准。
 *
 * <p>═══ 防重键维度裁定（与冻结注释的差异说明） ═══
 * 任务书裁定键=BID_DEDUP+lotId+":"+userId（无 amount 维度）：同用户同拍品
 * 24h 内只认第一次出价——防双击/防误操作/防托儿反复抬价。RedisKeyConstants
 * 冻结注释里"lotId:userId:amount"是注释级描述，键前缀常量本身未变；
 * 若业务允许竞买人自我加价（正常拍卖惯例），应放宽为 amount 维度或缩短
 * 窗口——本实现按任务书与冒烟契约执行，差异在此明示供审计。
 *
 * <p>═══ 随机码校验降级边界（契约裁定） ═══
 * RANDOM_CODE+lotId 键不存在（M1 预热未跑）→跳过校验放行；键存在→请求
 * randomCode 必须精确匹配否则拒绝。生产建议：强制预热+强制校验，降级路径
 * 打点告警——长期降级意味着防遍历失效。任何响应不返回 randomCode（BidReceipt
 * 白名单字段，反例讲解见其类注释）。
 *
 * <p>═══ 业务码清单（前端按码差异化交互） ═══
 * 4001 拍品不存在；4002 出价必须高于当前价；4031 随机码校验失败；
 * 4091 号牌不足；4092 重复出价；4093 系统繁忙（抢锁失败）；
 * 4094 价格推进冲突（影响行数≠1）；4290 出价过于频繁（限流）。
 *
 * <p>语法机制：构造器注入七个 final 依赖；TransactionTemplate 由 Boot
 * 自动装配（单事务管理器时提供），execute 回调内抛运行时异常即回滚；
 * JSON 手工拼接固定字段（金额转字符串防 JS 精度问题，契约形状冻结）。
 */
@Component
public class BidService {

    private static final Logger log = LoggerFactory.getLogger(BidService.class);

    /** 每用户出价限流：10 次/10 秒。正常竞买人远低于此，脚本刷价被压住 */
    private static final long RATE_LIMIT = 10;

    /** 限流窗口：10 秒。窗口从该用户本窗口首次出价起算，TTL 到期自动开新窗 */
    private static final Duration RATE_WINDOW = Duration.ofSeconds(10);

    /** 出价锁 TTL：10 秒。临界区（DB 事务+Redis 派生写）毫秒级，10s 余量充足 */
    private static final Duration LOCK_TTL = Duration.ofSeconds(10);

    /** 抢锁最大尝试次数（含首次）：退避自旋 50→100→200→400ms 封顶，耗尽快速失败 */
    private static final int LOCK_MAX_ATTEMPTS = 5;

    /** 出价历史定长：最近 100 条。LTRIM 0 99 截断，防 List 无限膨胀 */
    private static final long HISTORY_MAX = 100;

    /**
     * 【文章 27-12】【文章 27-16】【文章 29-8】排行推进脚本：Lua 等价 ZADD GT，只升不降。
     * （返回 Long：1=推进成功 / 0=不高于已有分数被拒）。
     * KEYS[1]=BID_RANK+lotId；ARGV[1]=新分数（金额字符串）；ARGV[2]=member（userId 字符串）。
     *
     * <p><b>路线裁定（四问替代规则）</b>：Redis ≥6.2 原生 ZADD GT 是更简单
     * 优先路线——一条命令自带"只在新分数更高时更新"语义，无需维护脚本；
     * 本 Lua 是 &lt;6.2 的兼容路线（内嵌测试实例 5.0.14 无 GT 选项），
     * 两路线语义严格等价：member 不存在→新增；存在且新分数&gt;旧分数→更新；
     * 否则不动。云端 8.2.13 上原生 GT 对照测试见 BidServiceTest
     * （@RequiresRedisVersion("6.2")，本地 skip、T3 采证）。升级基线后应迁移原生 GT。
     */
    private static final DefaultRedisScript<Long> RANK_ADVANCE_SCRIPT;

    static {
        RANK_ADVANCE_SCRIPT = new DefaultRedisScript<>();
        RANK_ADVANCE_SCRIPT.setScriptText(
                // ZSCORE 读该 member 当前分数：不存在返回 false（Lua 布尔），
                // 存在返回 bulk string（Lua string）。
                // 不这么写（ZADD 无条件覆盖）：低分出价会把排行榜高分拉低，
                // "当前最高价"展示倒退，竞买人看到价格回落直接投诉
                "local current = redis.call('ZSCORE', KEYS[1], ARGV[2])\n"
                // not current：member 不存在（false）→ 必须新增；
                // tonumber 双方转数值再比——ARGV/score 都是字符串，
                // 直接比大小走字典序（"9000">"10000"），金额判断彻底错乱。
                // Lua number 是 double：DECIMAL(12,2) 至多 12 位有效数字，
                // 远小于 2^53 的整数精确界，解析保序，比较正确
                + "if (not current) or (tonumber(ARGV[1]) > tonumber(current)) then\n"
                // 条件成立才 ZADD：新增或更新为更高分数。
                // 与比较同脚本原子执行：并发两笔出价不会同时读到旧分数
                // 而双双写入——排行推进串行化，最终分数=最高出价
                + "    redis.call('ZADD', KEYS[1], ARGV[1], ARGV[2])\n"
                + "    return 1\n"
                + "end\n"
                // 不高于已有分数：不动排行榜，返回 0（拒绝不留痕）
                + "return 0");
        RANK_ADVANCE_SCRIPT.setResultType(Long.class);
    }

    /** 字符串模板：随机码读/防重占位/历史 List/广播/排行脚本执行 */
    private final StringRedisTemplate stringRedisTemplate;

    /** 手写分布式锁：SET NX PX 加锁 + 退避自旋 + 共享 Lua 比较并删除释放 */
    private final SimpleRedisLock simpleRedisLock;

    /** 固定窗口限流器：出价入口第一道闸（每用户维度） */
    private final FixedWindowRateLimiter fixedWindowRateLimiter;

    /** 号牌信号量：场次并发容量闸（未初始化降级放行） */
    private final PaddleSemaphoreService paddleSemaphoreService;

    /** 拍品仓储：锁外读存在性/场次归属，锁内读当前价+推进价格 */
    private final LotRepository lotRepository;

    /** 出价流水仓储：锁内事务落库（只增不改不删的证据链） */
    private final BidRecordRepository bidRecordRepository;

    /** 事务模板：锁内显式事务边界——提交完成后才放锁（见类注释事务边界） */
    private final TransactionTemplate transactionTemplate;

    /** 【文章 27-16】构造器注入：七依赖 final 不可变，显式可测试 */
    public BidService(StringRedisTemplate stringRedisTemplate,
                      SimpleRedisLock simpleRedisLock,
                      FixedWindowRateLimiter fixedWindowRateLimiter,
                      PaddleSemaphoreService paddleSemaphoreService,
                      LotRepository lotRepository,
                      BidRecordRepository bidRecordRepository,
                      TransactionTemplate transactionTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
        this.simpleRedisLock = simpleRedisLock;
        this.fixedWindowRateLimiter = fixedWindowRateLimiter;
        this.paddleSemaphoreService = paddleSemaphoreService;
        this.lotRepository = lotRepository;
        this.bidRecordRepository = bidRecordRepository;
        this.transactionTemplate = transactionTemplate;
    }

    /**
     * 【文章 27-12】【文章 27-16】【文章 29-8】出价主流程：五道闸+锁内读-比-写+派生数据。
     *
     * <p>业务作用：竞买人对拍品出价。成功返回回执（流水号/金额/时刻），
     * 失败抛 BusinessException 携带业务码（GlobalExceptionHandler 统一翻译）。
     *
     * <p>编排顺序与每步的事故防线：
     * <ol>
     *   <li>限流（每用户 10 次/10s）：挡脚本刷价，保护下游；</li>
     *   <li>锁外首读 Lot：存在性+场次归属（不可变属性，锁外读安全）；</li>
     *   <li>号牌 tryAcquire：场次并发容量，未初始化降级放行；</li>
     *   <li>随机码校验：键存在严格匹配，不存在降级跳过（契约裁定）；</li>
     *   <li>防重占位 SET NX 24h：同用户同拍品只认第一次；</li>
     *   <li>抢锁（退避自旋 5 次）→锁内：重读当前价→compareTo 校验→
     *       事务{推进价格(int 必查)+落流水}→提交；</li>
     *   <li>派生数据（事务提交后）：排行 Lua GT→历史 LPUSH+LTRIM→广播；</li>
     *   <li>finally：放锁（COMPARE_AND_DEL）+归还号牌（仅 ACQUIRED）。</li>
     * </ol>
     *
     * <p>失败补偿：防重占位成功后任何一步失败（金额不足/抢锁失败/事务回滚），
     * catch 里删除占位键——否则用户被一次失败误锁 24h，无法重试。
     * 事务提交后的派生数据失败不回滚主链路（DB 是事实源，派生数据可从
     * bid_record 重建），catch 记 error 日志降级，出价仍算成功。
     *
     * @param lotId      拍品 id（路径变量）
     * @param userId     竞买人 id（服务端登录态解析，绝非客户端自报）
     * @param amount     出价金额（必须高于当前价，compareTo 比较）
     * @param randomCode 请求携带的防遍历短码（可选；RANDOM_CODE 键存在时必填且须匹配）
     * @return 出价回执（不含 randomCode——安全白名单）
     */
    public BidReceipt placeBid(long lotId, long userId, BigDecimal amount, String randomCode) {
        // 参数前置校验：null/非正金额不进任何 Redis/DB 操作
        if (amount == null || amount.signum() <= 0) {
            throw new BusinessException(400, "出价金额必须为正数");
        }

        // ① 限流：每用户维度（RATE+"bid:"+userId），超限立即拒绝。
        // 放在最前：被限流的请求不消耗号牌/不占防重键/不抢锁，代价最小
        String rateKey = RedisKeyConstants.RATE + "bid:" + userId;
        if (!fixedWindowRateLimiter.tryAcquire(rateKey, RATE_LIMIT, RATE_WINDOW)) {
            throw new BusinessException(4290, "出价过于频繁，请稍后再试");
        }

        // ② 锁外首读：只取存在性与场次归属（创建后不变的属性）。
        // 当前价绝不以这次读回为准——锁外读到写回之间别人可能已推进价格
        Lot lot = lotRepository.findById(lotId)
                .orElseThrow(() -> new BusinessException(4001, "拍品不存在"));

        // ③ 号牌：三态结果决定是否需要归还（DEGRADED 未扣减绝不 release）
        PaddleSemaphoreService.AcquireResult paddle =
                paddleSemaphoreService.tryAcquire(lot.getSessionId());
        if (paddle == PaddleSemaphoreService.AcquireResult.REJECTED) {
            throw new BusinessException(4091, "当前出价人数已满，请稍后再试");
        }
        boolean paddleHeld = paddle == PaddleSemaphoreService.AcquireResult.ACQUIRED;

        String dedupKey = RedisKeyConstants.BID_DEDUP + lotId + ":" + userId;
        String lockKey = RedisKeyConstants.LOCK + "lot:" + lotId;
        boolean dedupHeld = false;
        String lockOwner = null;
        try {
            // ④ 随机码：键=RANDOM_CODE+lotId→值=码（lotId→码方向，契约裁定）。
            // 键不存在=预热未跑→降级跳过（生产应强制预热+强制校验并告警）；
            // 键存在→请求码必须精确匹配（equals 字节级比较），防遍历凭证
            String expectedCode = stringRedisTemplate.opsForValue()
                    .get(RedisKeyConstants.RANDOM_CODE + lotId);
            if (expectedCode != null && !expectedCode.equals(randomCode)) {
                throw new BusinessException(4031, "随机码校验失败");
            }

            // ⑤ 防重占位：SET NX PX 24h 一条命令原子完成"不存在才占位+设过期"。
            // value=首笔金额（审计线索：排查时能看到占位时的出价额）。
            // 占位失败=24h 内已出过价→拒绝（双击/重试/托儿反复抬价全被挡）
            dedupHeld = Boolean.TRUE.equals(stringRedisTemplate.opsForValue()
                    .setIfAbsent(dedupKey, amount.toPlainString(), TtlConstants.BID_DEDUP));
            if (!dedupHeld) {
                throw new BusinessException(4092, "请勿重复出价");
            }

            // ⑥ 抢锁：退避自旋（指数退避+抖动+上限 5 次），耗尽快速失败。
            // 锁粒度=单拍品（lot:lotId）：不同拍品互不阻塞，吞吐随拍品数扩展
            lockOwner = simpleRedisLock.lockWithBackoff(lockKey, LOCK_TTL, LOCK_MAX_ATTEMPTS);
            if (lockOwner == null) {
                throw new BusinessException(4093, "系统繁忙，请稍后再试");
            }

            // ⑦ 锁内读-比-写：重读当前价（此刻起价格不会被并发推进）→
            // compareTo 严格大于才放行（equals 连标度都比，金额比较禁用）
            Lot current = lotRepository.findById(lotId)
                    .orElseThrow(() -> new BusinessException(4001, "拍品不存在"));
            if (amount.compareTo(current.getCurrentPrice()) <= 0) {
                throw new BusinessException(4002, "出价必须高于当前价");
            }

            long at = System.currentTimeMillis();
            BidRecord record = new BidRecord();
            record.setLotId(lotId);
            record.setUserId(userId);
            record.setAmount(amount);

            // 锁内事务：推进价格+落流水要么都成要么都不成。
            // TransactionTemplate 而非 @Transactional：事务边界精确圈住两条
            // DB 写，提交完成后才走出锁的 finally——放锁晚于提交，无脏读窗口。
            // 影响行数必查：rows!=1 说明拍品被并发删除/锁失效，立即回滚拒绝
            Long bidId = transactionTemplate.execute(status -> {
                int rows = lotRepository.updateCurrentPrice(lotId, amount);
                if (rows != 1) {
                    throw new BusinessException(4094, "价格推进冲突，请重试");
                }
                return bidRecordRepository.insert(record);
            });

            // ⑧ 派生数据（事务已提交，DB 是事实源）：失败不回滚主链路，
            // 记日志降级——排行/历史可由 M3 读端从 bid_record 重建
            try {
                advanceRank(lotId, userId, amount);
                // 历史 JSON 契约形状：{"userId":<long>,"amount":"<decimal>","at":<epochMillis>}
                // 金额转字符串：跨语言消费方（JS Number 精度 2^53）按字符串解析最稳
                String historyJson = "{\"userId\":" + userId
                        + ",\"amount\":\"" + amount.toPlainString()
                        + "\",\"at\":" + at + "}";
                // LPUSH 新出价插头部 + LTRIM 保留最近 100 条：两步非原子，
                // 但同拍品的写已被分布式锁串行化，无并发写者，等效原子；
                // 若脱离锁使用必须合并为 Lua（否则并发下 LTRIM 可能截掉新元素）
                stringRedisTemplate.opsForList().leftPush(RedisKeyConstants.BID_HISTORY + lotId, historyJson);
                stringRedisTemplate.opsForList().trim(RedisKeyConstants.BID_HISTORY + lotId, 0, HISTORY_MAX - 1);
                // 广播 JSON 契约形状：{"lotId","userId","amount"(字符串),"at"}。
                // Pub/Sub fire-and-forget：离线订阅者收不到是语义内行为，
                // 实时价签丢一帧可由下一帧/历史接口补齐，不保证送达
                String pubsubJson = "{\"lotId\":" + lotId
                        + ",\"userId\":" + userId
                        + ",\"amount\":\"" + amount.toPlainString()
                        + "\",\"at\":" + at + "}";
                stringRedisTemplate.convertAndSend(RedisKeyConstants.PUBSUB_BID, pubsubJson);
            } catch (RuntimeException e) {
                // 派生数据失败降级：出价主链路已成功（DB 已提交），绝不因
                // 缓存/广播故障把成功出价误报为失败（用户会重复出价）
                log.error("出价派生数据写入失败（DB 已提交，可从 bid_record 重建）lotId={} userId={}",
                        lotId, userId, e);
            }

            return new BidReceipt(bidId == null ? 0 : bidId, lotId, userId, amount, at);
        } catch (RuntimeException e) {
            // 失败补偿：占位成功但业务失败→删除占位键，否则用户被误锁 24h。
            // 只删自己占的位（dedupHeld=true 才删）；占位失败分支不碰别人的键
            if (dedupHeld) {
                stringRedisTemplate.delete(dedupKey);
            }
            throw e;
        } finally {
            // 放锁：共享 Lua 比较并删除（值=自己的 UUID 才删）。
            // 锁可能已过期被他人抢走——脚本拒绝删除，绝不删别人的锁
            if (lockOwner != null) {
                simpleRedisLock.unlock(lockKey, lockOwner);
            }
            // 归还号牌：仅真实扣减过（ACQUIRED）才还；DEGRADED 未扣减绝不还
            if (paddleHeld) {
                paddleSemaphoreService.release(lot.getSessionId());
            }
        }
    }

    /**
     * 【文章 27-12】【文章 27-16】【文章 29-8】排行推进：Lua 等价 ZADD GT，只升不降。
     *
     * <p>业务作用：BID_RANK+lotId 的 member=userId（字符串）、score=金额。
     * 同一竞买人的排行分数只升不降；新竞买人直接入榜。M3 读端
     * ZREVRANGE 取领先者。≥6.2 原生 ZADD GT 是更简单优先路线，
     * 本 Lua 为 &lt;6.2 兼容路线，语义等价（脚本逐行注释见常量声明处）。
     *
     * <p>语法机制：包级可见（非 private）供同包测试直接验证"低分被拒/
     * 高分推进/新成员入榜"三态——主链路里防重键保证同用户不会二次出价，
     * 低分分支只能由测试直接触达。execute 返回 null 按拒绝处理（null 安全）。
     *
     * @param lotId  拍品 id（键后缀）
     * @param userId 竞买人 id（ZSet member，字符串化）
     * @param amount 出价金额（ZSet score）
     * @return true=排行已推进（新增或升分）；false=不高于已有分数，未改动
     */
    boolean advanceRank(long lotId, long userId, BigDecimal amount) {
        Long result = stringRedisTemplate.execute(
                RANK_ADVANCE_SCRIPT,
                List.of(RedisKeyConstants.BID_RANK + lotId),
                amount.toPlainString(), String.valueOf(userId));
        return result != null && result == 1L;
    }
}