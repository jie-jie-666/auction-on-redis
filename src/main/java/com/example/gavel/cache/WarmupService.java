package com.example.gavel.cache;

import com.example.gavel.common.RedisKeyConstants;
import com.example.gavel.common.TtlConstants;
import com.example.gavel.entity.AuctionSession;
import com.example.gavel.entity.Lot;
import com.example.gavel.repository.AuctionSessionRepository;
import com.example.gavel.repository.LotRepository;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * 【文章 27-16】缓存预热服务：开场前把回源成本从用户洪峰挪到低峰时段。
 *
 * <p>四问框架：
 * <ul>
 *   <li><b>为什么用 Redis</b>：开拍瞬间读洪峰若全部回源，DB 连接池秒满。
 *       预热把场次索引、拍品详情、随机码反查、延时队列、布隆位图提前写入
 *       Redis，开拍后读路径全命中。多实例部署时预热只需一个实例做——
 *       Redis 键空间共享，写一次全员受益，这正是分布式缓存相对
 *       本地缓存预热（每实例各做一遍）的本质优势。</li>
 *   <li><b>利用 Redis 的什么性质</b>：① 键空间共享——单实例预热全局生效；
 *       ② TTL——RANDOM_CODE 键与场次时间窗对齐（endTime-now），
 *       场次结束反查键自动消失，不留垃圾；③ List/ZSET 结构——
 *       场次索引用 LPUSH 保序，延时队列用 ZADD score=到期毫秒，
 *       M3 按分值取到期任务；④ Redisson 锁——多实例定时任务同时触发时
 *       tryLock 只放行一个，防重复预热。</li>
 *   <li><b>怎么实现</b>：warmupAll 显式触发（测试/运维手动）+
 *       @Scheduled 每日 03:00 低峰 cron。流程：Redisson 锁 LOCK+"warmup"
 *       tryLock(0 等待) 防多实例重复 → 逐场次 hasKey 幂等检查后
 *       leftPushAll 拍品 id 建 SESSION_INDEX → 逐拍品写 LOT_DETAIL（随机 TTL）
 *       → RANDOM_CODE+lotId 写 DB 现值短码（TTL=endTime-now）
 *       → ZADD DELAY_QUEUE+"session" 落槌延时任务（M3 消费）
 *       → 布隆 add 全量 lotId。</li>
 *   <li><b>同等或更优替代</b>：启动即预热（ApplicationRunner）能让实例
 *       上线即满命中，但多实例滚动发布时每个实例都抢预热、且发布窗口
 *       与开拍洪峰可能重叠——本平台选择低峰 cron + 显式触发，
 *       生产如需启动预热可在 prod profile 注册 ApplicationRunner 调
 *       warmupAll（锁与幂等已保证安全），默认 profile 严禁启动自动预热：
 *       RANDOM_CODE 键一旦存在，无码冒烟出价会被反查校验拒绝，
 *       破坏测试确定性（跨模块契约裁定）。更优的演进是按场次排期
 *       精准预热（开拍前 N 分钟只热本场），全量预热在拍品万件级内足够。</li>
 * </ul>
 *
 * <p>语法机制：@Scheduled(cron) 由 SchedulingConfig 开启的调度器驱动；
 * cron 六段"秒 分 时 日 月 周"，"0 0 3 * * *"=每日 03:00:00。
 * 构造器注入五个 final 依赖；epoch 毫秒换算用系统默认时区
 * （与 DB 的 LocalDateTime 同一时区基准，种子时间窗才可比）。
 *
 * <p>★服务器配置（任务23）——maxmemory/淘汰策略（预热键分两类性质）：
 * LPUSH/ZADD/SET 命令本身开箱即用无需额外配置；预热写入的键分两类——
 * 缓存键（LOT_DETAIL/RANDOM_CODE/SESSION_INDEX 全带 TTL，可淘汰：丢了回源
 * 重建，预热只是把重建成本提前）与不可再生键（DELAY_QUEUE 延时任务无 TTL、
 * 布隆位图无 TTL，被淘汰即任务丢失/拦截失效）。
 * <ul>
 *   <li><b>maxmemory（如 128mb）</b>：默认 0=不限——64 位系统内存耗尽被 OOM
 *       killer 杀进程。conf＋重启（也可 CONFIG SET 运行时）。</li>
 *   <li><b>maxmemory-policy volatile-lru</b>：默认 noeviction——内存满后写命令
 *       报 OOM，预热批量写直接失败。volatile-lru 只淘汰带 TTL 键：缓存键可
 *       再生随便淘，队列/布隆位图无 TTL 天然免淘汰；allkeys-lru 对这种混合
 *       负载不成立（一并淘汰=任务丢失），完整权衡见 conf 的 maxmemory-policy
 *       段。conf/CONFIG SET 两态皆可。</li>
 *   <li><b>lazyfree-lazy-expire yes / lazyfree-lazy-eviction yes</b>：默认 no——
 *       预热批量写入的大 List/大 Hash 到期/被淘时同步释放阻塞主线程；
 *       改 yes 交后台线程异步释放。conf/CONFIG SET 两态皆可。</li>
 * </ul>
 * 互引：deploy/redis-production.conf（内存/淘汰段）与文章 27 ch18。
 */
@Service
public class WarmupService {

    private static final Logger log = LoggerFactory.getLogger(WarmupService.class);

    /** 预热锁租期：60 秒。全量预热是秒级批量写，显式租期崩溃后自动释放 */
    private static final long WARMUP_LOCK_LEASE_SECONDS = 60L;

    /** 场次索引 TTL 余量：endTime 之上再加 1 天——落槌后复盘查询仍可用，次日自然清理 */
    private static final Duration SESSION_INDEX_EXTRA = Duration.ofDays(1);

    /** 场次仓储：加载全部场次（预热以场次为组织单位） */
    private final AuctionSessionRepository sessionRepository;

    /** 拍品仓储：按场次查拍品 + 全量清单（布隆/详情预热数据源） */
    private final LotRepository lotRepository;

    /** 主力模板：LOT_DETAIL 对象缓存写入 */
    private final RedisTemplate<String, Object> redisTemplate;

    /** 字符串模板：SESSION_INDEX 列表 / RANDOM_CODE 反查 / DELAY_QUEUE 有序集 */
    private final StringRedisTemplate stringRedisTemplate;

    /** Redisson 客户端：预热互斥锁（多实例防重复） */
    private final RedissonClient redisson;

    /** 拍品缓存服务：详情写回与布隆预热复用其 TTL 策略/初始化逻辑，防两处漂移 */
    private final LotCacheService lotCacheService;

    /** 【文章 27-16】构造器注入：六个 final 依赖显式不可变，禁字段注入 */
    public WarmupService(AuctionSessionRepository sessionRepository,
                         LotRepository lotRepository,
                         RedisTemplate<String, Object> redisTemplate,
                         StringRedisTemplate stringRedisTemplate,
                         RedissonClient redisson,
                         LotCacheService lotCacheService) {
        this.sessionRepository = sessionRepository;
        this.lotRepository = lotRepository;
        this.redisTemplate = redisTemplate;
        this.stringRedisTemplate = stringRedisTemplate;
        this.redisson = redisson;
        this.lotCacheService = lotCacheService;
    }

    /**
     * 【文章 27-16】预热结果摘要：三个计数供运维报告与测试断言。
     * record 合法场景：纯内部不可变值载体，不进 Redis 序列化，
     * 不受实体 NON_FINAL 指纹纪律约束。
     */
    public record WarmupResult(int sessions, int lots, int randomCodes) {
    }

    /**
     * 【文章 27-16】每日低峰定时预热：cron 03:00 触发，异常只记日志不抛。
     *
     * <p>为什么吞异常：@Scheduled 任务抛出未捕获异常会终止<b>后续所有调度</b>
     * （单线程调度器的任务链断裂），一次 DB 抖动就让预热永久停摆——
     * 定时任务必须自带异常兜底，失败等下一个周期自然重试。
     * 默认 profile 不在启动时预热（见类注释裁定）；生产需启动预热时
     * 在 prod profile 注册 ApplicationRunner 调 warmupAll，锁与幂等保证安全。
     */
    @Scheduled(cron = "0 0 3 * * *")
    public void scheduledWarmup() {
        try {
            WarmupResult result = warmupAll();
            log.info("定时预热完成: {}", result);
        } catch (Exception e) {
            log.error("定时预热失败，等待下一周期重试", e);
        }
    }

    /**
     * 【文章 27-16】全量预热主流程（显式触发入口）：锁内完成五类键的预热。
     *
     * <p>业务作用：测试/运维手动触发的唯一入口。tryLock(0 等待)——
     * 多实例的 cron 同一秒触发时只有一个实例真正执行，其余立即返回
     * （false 表示"别人在做"，不是失败）。锁在 finally 释放，
     * 异常路径也不留锁（另有 60s 租期兜底进程崩溃）。
     *
     * <p>幂等设计：每类键都可重复执行——SESSION_INDEX 先 DEL 再 leftPushAll
     * （重复预热不产生重复成员）；LOT_DETAIL 覆盖写；RANDOM_CODE 覆盖写；
     * ZADD 同 member 天然去重；布隆 add 置位幂等。hasKey 检查是优化不是正确性依赖。
     */
    public WarmupResult warmupAll() {
        RLock lock = redisson.getLock(RedisKeyConstants.LOCK + "warmup");
        boolean locked = false;
        try {
            locked = lock.tryLock(0, WARMUP_LOCK_LEASE_SECONDS, TimeUnit.SECONDS);
            if (!locked) {
                log.info("预热锁被其他实例持有，本实例跳过");
                return new WarmupResult(0, 0, 0);
            }
            List<AuctionSession> sessions = sessionRepository.findAll();
            int randomCodes = 0;
            for (AuctionSession session : sessions) {
                warmSessionIndex(session);
                warmDelayQueue(session);
                randomCodes += warmRandomCodes(session);
            }
            List<Lot> lots = lotRepository.findAll();
            for (Lot lot : lots) {
                lotCacheService.warmLotDetail(lot);
            }
            // 布隆全量预热：拦截不存在 id 的前置防线必须在开拍前就绪
            lotCacheService.bloomAddAll(lots.stream().map(Lot::getId).toList());
            return new WarmupResult(sessions.size(), lots.size(), randomCodes);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new WarmupResult(0, 0, 0);
        } finally {
            if (locked) {
                lock.unlock();
            }
        }
    }

    /**
     * 【文章 27-16】场次索引预热：SESSION_INDEX+sessionId → 拍品 id List。
     *
     * <p>业务作用：场次详情页"本场拍品清单"的数据源。hasKey 幂等检查——
     * 键已存在说明预热过，跳过 DB 查询（优化）；即使跳过判断直接重建，
     * 先 DEL 再 leftPushAll 也保证内容不重复（正确性不依赖 hasKey）。
     *
     * <p>为什么 leftPushAll 后顺序是 id 升序：仓储 findBySessionId 按 id 升序返回，
     * LPUSH 逐个左插会把顺序反转——所以这里先反转列表再左插，
     * 最终 List 从左到右恰为 id 升序（LRANGE 0 -1 直接可用）。
     * 用 RPUSH 也能保序，但任务契约指定 leftPushAll，反转输入是等价实现。
     *
     * <p>TTL = endTime-now+1 天：场次结束后索引仍供复盘查询，次日自然清理；
     * endTime 缺失/已过的场次退化为详情基准 TTL（防御分支，种子时间窗恒未来）。
     */
    private void warmSessionIndex(AuctionSession session) {
        String key = RedisKeyConstants.SESSION_INDEX + session.getId();
        if (Boolean.TRUE.equals(stringRedisTemplate.hasKey(key))) {
            return;
        }
        List<String> lotIds = lotRepository.findBySessionId(session.getId()).stream()
                .map(lot -> String.valueOf(lot.getId()))
                .toList();
        if (lotIds.isEmpty()) {
            return;
        }
        stringRedisTemplate.delete(key);
        // 反转后左插 = 最终左起 id 升序（LPUSH 逐个左插天然反转输入序）
        List<String> reversed = lotIds.reversed();
        stringRedisTemplate.opsForList().leftPushAll(key, reversed);
        stringRedisTemplate.expire(key, sessionIndexTtl(session));
    }

    /**
     * 【文章 27-16】随机码反查预热：RANDOM_CODE+lotId → 短码，TTL=endTime-now。
     *
     * <p>★码同源裁定：优先用 DB lot.random_code 现值（种子 GV270001 等）写 Redis，
     * DB 为 null 才生成 UUID 去横线并 updateRandomCode 持久化回 DB——
     * 保证 DB 与 Redis 永远同一套码，不产生两套短码。
     * 若 Redis 写生成的新码而 DB 不更新，出价校验读 DB 码与反查键对不上，
     * 合法出价被拒（跨模块事故）。
     *
     * <p>键方向说明：本键以 lotId 为后缀、短码为值（"lotId→码"预热登记），
     * 与常量注释的"码→lotId 反查"方向互补——出价校验拿 URL 短码换内部 id
     * 走 M2 的反查路径，本预热保证每个拍品的码在 Redis 有登记且与 DB 同源。
     *
     * <p>TTL=endTime-now：场次结束反查登记自动消失。endTime 缺失/已过
     * （TTL 非正）时跳过 Redis 写入——SET EX 非正数会报错，防御分支必须前置。
     * 返回本场写入的码数。
     */
    private int warmRandomCodes(AuctionSession session) {
        Duration ttl = remainingSessionWindow(session);
        int count = 0;
        for (Lot lot : lotRepository.findBySessionId(session.getId())) {
            String code = lot.getRandomCode();
            if (code == null || code.isBlank()) {
                // DB 无码：生成 UUID 去横线（32 位十六进制，不可枚举）并持久化回 DB
                code = UUID.randomUUID().toString().replace("-", "");
                int rows = lotRepository.updateRandomCode(lot.getId(), code);
                if (rows == 0) {
                    // 并发删除/不存在：跳过该拍品，不写无主反查键
                    continue;
                }
            }
            if (ttl.isZero() || ttl.isNegative()) {
                continue;
            }
            stringRedisTemplate.opsForValue().set(RedisKeyConstants.RANDOM_CODE + lot.getId(), code, ttl);
            count++;
        }
        return count;
    }

    /**
     * 【文章 27-16】落槌延时任务预热：ZADD DELAY_QUEUE+"session" score=endTime 毫秒。
     *
     * <p>业务作用：M3 落槌消费者按分值取到期任务（ZRANGEBYSCORE 0 now），
     * 到点触发落槌/流拍判定。member 是 JSON 载荷
     * {"type":"SESSION_END","sessionId":&lt;long&gt;}——消费方按 type 路由，
     * 同一队列未来可混装其他延时事件类型（跨模块 Redis 数据契约，禁 Java 互依）。
     *
     * <p>利用 ZSET 性质：score 排序让"取最近到期任务"是 O(logN+M) 的范围查询；
     * 同 member 重复 ZADD 只更新 score 不产生重复成员——预热天然幂等。
     * sessionId 用 long 字面量拼 JSON（数值不加引号），消费方按数值解析。
     * endTime 缺失的场次跳过（无到期时刻的任务没有意义）。
     */
    private void warmDelayQueue(AuctionSession session) {
        if (session.getEndTime() == null) {
            return;
        }
        long score = session.getEndTime().atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
        String member = "{\"type\":\"SESSION_END\",\"sessionId\":" + session.getId() + "}";
        stringRedisTemplate.opsForZSet().add(RedisKeyConstants.DELAY_QUEUE + "session", member, score);
    }

    /**
     * 【文章 27-16】场次剩余时间窗：endTime-now，缺失/已过返回 ZERO。
     * Duration.between 对"过去时刻"返回负值，调用方按 isNegative 防御——
     * 不返回负 Duration 给 SET EX（Redis 拒绝非正过期参数）。
     */
    private Duration remainingSessionWindow(AuctionSession session) {
        if (session.getEndTime() == null) {
            return Duration.ZERO;
        }
        Duration remaining = Duration.between(LocalDateTime.now(), session.getEndTime());
        return remaining.isNegative() ? Duration.ZERO : remaining;
    }

    /**
     * 【文章 27-16】场次索引 TTL：剩余时间窗+1 天复盘余量；窗口缺失退化详情基准。
     * 为什么不用固定 TTL：索引的生命周期应与场次绑定——
     * 固定 30 分钟会让长场次中途索引消失，固定 7 天又让短场次垃圾滞留。
     */
    private Duration sessionIndexTtl(AuctionSession session) {
        Duration remaining = remainingSessionWindow(session);
        if (remaining.isZero()) {
            return TtlConstants.LOT_DETAIL;
        }
        return remaining.plus(SESSION_INDEX_EXTRA);
    }
}