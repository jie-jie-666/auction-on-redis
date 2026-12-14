package com.example.gavel.cache;

import com.example.gavel.common.RedisKeyConstants;
import com.example.gavel.common.TtlConstants;
import com.example.gavel.entity.Lot;
import com.example.gavel.repository.LotRepository;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;

import java.util.Comparator;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * 【文章 27-16】热点拍品服务：逻辑过期 + L1 本地缓存 + Redisson 互斥重建。
 *
 * <p>四问框架：
 * <ul>
 *   <li><b>为什么用 Redis</b>：热点拍品（镇场重器）读洪峰瞬时可达数万 QPS。
 *       物理 TTL 方案到期瞬间键消失 → 全员回源 = 缓存击穿；
 *       逻辑过期让 HOT_LOT 键<b>永不物理过期</b>，过期判定写在值内部
 *       （HotLotEntry.logicalExpireAt），到期后所有读仍返回旧数据不阻塞，
 *       仅一个抢到锁的线程异步重建。Redis 承担"永远有值"的共享兜底，
 *       L1 本地缓存再把最热键的读挡在 JVM 内存里，连网络往返都省掉。</li>
 *   <li><b>利用 Redis 的什么性质</b>：① 内存速度 + 键可常驻（不设 TTL）；
 *       ② 分布式共享——多实例看同一份旧数据，重建锁跨实例互斥，
 *       DB 只被重建一次而非每实例一次；③ Redisson 锁的原子 Lua——
 *       tryLock/unlock 的加锁解锁都是服务端原子脚本，无竞态窗口。</li>
 *   <li><b>怎么实现</b>：读路径 L1（ConcurrentHashMap，5 秒短 TTL + 1024 上限）
 *       → Redis HOT_LOT → 未命中走互斥重建（首次加载）；
 *       逻辑过期 → tryLock(0 等待) 成功者提交 gavelAsyncExecutor 异步重建，
 *       全员立即返回旧值。重建前拿锁后<b>二次查缓存</b>（double-check）——
 *       等锁期间别人可能已重建完，不二查会重复回源（反例见 RedissonRebuildDemo）。</li>
 *   <li><b>同等或更优替代</b>：Caffeine 的 refreshAfterWrite 异步刷新更优雅
 *       （统计/淘汰策略完备），但 pom 冻结不引新依赖，本类手写有界 Map +
 *       定时清理达到同等效果（边界：无访问频率统计，淘汰按插入序而非热度）；
 *       纯互斥重建（同步回源）一致性更强但未拿锁线程阻塞，热点可用性优先
 *       场景逻辑过期更优。L1 的边界：多实例各自持有，失效不联动，
 *       故 TTL 只有 5 秒——陈旧度上界可控，价格精确路径不走本服务。</li>
 * </ul>
 *
 * <p>语法机制：volatile 无需——L1 用 ConcurrentHashMap（分段 CAS + synchronized
 * 桶锁，读无锁）；时间戳随值存（L1Entry record 仅作内部不可变载体，
 * 不进 Redis 序列化，record 的 final 形态无碍）；@Scheduled 清理依赖
 * SchedulingConfig 已开启的调度基础设施。
 */
@Service
public class HotLotService {

    private static final Logger log = LoggerFactory.getLogger(HotLotService.class);

    /** L1 条目存活时长：5 秒。多实例 L1 失效不联动，短 TTL 把跨实例陈旧度压到秒级 */
    private static final long L1_TTL_MILLIS = 5_000L;

    /** L1 容量上限：1024 条。无界 Map 会让热点键无限堆积吃光堆内存（OOM） */
    private static final int L1_MAX_SIZE = 1024;

    /** 重建锁租期：10 秒。显式租期不依赖看门狗——重建是秒级 DB 查询，崩溃后 10s 自动释放 */
    private static final long REBUILD_LOCK_LEASE_SECONDS = 10L;

    /** 首次加载未拿锁时的重试读缓存期限：2 秒。超过则兜底直接重建，绝不无限自旋 */
    private static final long INITIAL_LOAD_RETRY_DEADLINE_MILLIS = 2_000L;

    /** 主力模板：HOT_LOT 键读写（JSON 值带 @class 指纹还原 HotLotEntry） */
    private final RedisTemplate<String, Object> redisTemplate;

    /** 拍品仓储：重建回源唯一入口 */
    private final LotRepository lotRepository;

    /** Redisson 客户端：重建互斥锁（LOCK + "hot-rebuild:" + lotId） */
    private final RedissonClient redisson;

    /** 业务异步池：逻辑过期后的异步重建在其上执行，读线程零阻塞 */
    private final ThreadPoolTaskExecutor asyncExecutor;

    /**
     * L1 本地缓存：键 = lotId，值 = 条目 + 插入时刻。
     * ConcurrentHashMap 而非 HashMap：读路径多线程并发，HashMap 并发写
     * 会丢数据（JDK8 后不再死循环但仍丢）；也不直接用 Caffeine——
     * pom 冻结不引新依赖，手写有界 + 定时清理达到同等效果（见类注释边界）。
     */
    private final ConcurrentHashMap<Long, L1Entry> l1Cache = new ConcurrentHashMap<>();

    /**
     * 异步重建在途标志：键 = lotId。putIfAbsent 原子占位——逻辑过期后
     * 只有第一个读线程提交重建任务，后续读线程见标志在途直接返回旧值，
     * 避免洪峰下向业务池重复提交成千上万个重建任务（队列堆积）。
     * 任务结束（成败均）在 finally 移除标志，下一轮过期可再触发。
     */
    private final ConcurrentHashMap<Long, Boolean> rebuildInFlight = new ConcurrentHashMap<>();

    /**
     * L1 内部载体：条目 + 插入时刻。record 仅在此处合法——它是 JVM 内部
     * 不可变值载体，不进 Redis 序列化（进 Redis 的是 HotLotEntry POJO），
     * 不受 NON_FINAL 类型指纹约束。
     */
    private record L1Entry(HotLotEntry entry, long storedAt) {
    }

    /** 【文章 27-16】构造器注入：四个 final 依赖，@Qualifier 按名取业务异步池 */
    public HotLotService(RedisTemplate<String, Object> redisTemplate,
                         LotRepository lotRepository,
                         RedissonClient redisson,
                         @Qualifier("gavelAsyncExecutor") ThreadPoolTaskExecutor asyncExecutor) {
        this.redisTemplate = redisTemplate;
        this.lotRepository = lotRepository;
        this.redisson = redisson;
        this.asyncExecutor = asyncExecutor;
    }

    /**
     * 【文章 27-16】读热点拍品：L1 → Redis → 逻辑过期异步重建 / 首次互斥加载。
     *
     * <p>业务作用：热点详情读路径的可用性优先实现——任何时刻调用方
     * 都能立即拿到数据（新值或秒级旧值），绝不因缓存重建而阻塞或回源洪峰。
     *
     * <p>分支逐条讲：
     * <ol>
     *   <li>L1 命中且未到期 → 直接返回，零网络开销（最热键的极致路径）；</li>
     *   <li>Redis 命中且逻辑未过期 → 回填 L1 后返回；</li>
     *   <li>Redis 命中但逻辑已过期 → tryLock(0 等待)：成功者提交异步重建，
     *       失败者什么也不做——<b>所有分支都返回旧数据</b>，读线程零阻塞；</li>
     *   <li>Redis 未命中（首次加载/被运维清理）→ 互斥重建：拿锁者同步重建，
     *       未拿锁者短 sleep 重试读缓存，2 秒兜底直接重建（防锁持有者崩溃后无限等）。</li>
     * </ol>
     *
     * <p>哨兵合流：拍品不存在时重建写入 data=null 的 HotLotEntry——
     * 逻辑过期与防穿透共用一套键，读侧 getData()==null 返回空 Optional。
     */
    public Optional<Lot> getHotLot(long lotId) {
        // L1 命中：JVM 内存直读，连 Redis 网络往返都省掉
        L1Entry local = l1Cache.get(lotId);
        if (local != null && System.currentTimeMillis() - local.storedAt() < L1_TTL_MILLIS) {
            return Optional.ofNullable(local.entry().getData());
        }
        String key = RedisKeyConstants.HOT_LOT + lotId;
        Object cached = redisTemplate.opsForValue().get(key);
        if (cached instanceof HotLotEntry entry) {
            putL1(lotId, entry);
            if (System.currentTimeMillis() > entry.getLogicalExpireAt()) {
                // 逻辑过期：触发异步重建（在途标志保证只提交一次），
                // 本线程与后续所有读线程都立即返回旧数据——零阻塞
                triggerAsyncRebuild(lotId);
            }
            return Optional.ofNullable(entry.getData());
        }
        // 首次加载：键不存在，走互斥重建（同步），防击穿
        return initialLoad(lotId, key);
    }

    /**
     * 【文章 27-16】触发异步重建：在途标志原子占位 + 提交业务池。
     *
     * <p>为什么读线程不直接 tryLock：Redisson 锁绑定加锁线程 id，
     * 读线程拿锁后交给异步线程重建，异步线程 unlock 会抛
     * IllegalMonitorStateException（非持有者）。正确分工：读线程只负责
     * "触发"，加锁/二查/重建/解锁全部在异步线程内闭环（rebuildAsync），
     * 锁的持有者与释放者始终是同一线程。
     *
     * <p>putIfAbsent 的原子性：ConcurrentHashMap 的 CAS 语义保证
     * 并发读线程中只有一个占位成功（返回 null），其余拿到旧值直接返回——
     * 无需 synchronized，洪峰下零锁竞争。提交失败（池关闭等）必须移除标志，
     * 否则标志永久在途，后续过期再也无法触发重建（静默失效）。
     */
    private void triggerAsyncRebuild(long lotId) {
        if (rebuildInFlight.putIfAbsent(lotId, Boolean.TRUE) != null) {
            return;
        }
        try {
            asyncExecutor.execute(() -> {
                try {
                    rebuildAsync(lotId);
                } finally {
                    rebuildInFlight.remove(lotId);
                }
            });
        } catch (RuntimeException e) {
            rebuildInFlight.remove(lotId);
            log.warn("异步重建提交失败，本轮继续服务旧数据: lotId={}", lotId, e);
        }
    }

    /**
     * 【文章 27-16】异步重建体：同一线程内完成"tryLock → 二查 → 回源写回 → unlock"。
     *
     * <p>double-check 为什么必不可少：tryLock 成功不代表缓存仍旧过期——
     * 从"判定过期"到"拿到锁"之间，上一个持锁线程可能已重建完毕。
     * 不二次查缓存就回源，等于每个拿锁线程都重建一次，DB 被重复查询，
     * 互斥锁只保证了"串行重建"却没保证"只重建一次"（反例实测见 RedissonRebuildDemo）。
     *
     * <p>tryLock(0 等待)：拿不到锁说明别的实例/线程正在重建，本任务直接退出——
     * 旧数据继续服务，不阻塞业务池线程。租期 10s 显式给定：
     * 重建是秒级 DB 查询，进程崩溃后锁 10s 自动释放，不会死锁。
     */
    private void rebuildAsync(long lotId) {
        RLock lock = rebuildLock(lotId);
        boolean locked = false;
        try {
            locked = lock.tryLock(0, REBUILD_LOCK_LEASE_SECONDS, TimeUnit.SECONDS);
            if (!locked) {
                // 别的实例/线程已抢到重建权，本任务直接退出——旧数据继续服务
                return;
            }
            rebuildIfStale(lotId);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            if (locked) {
                lock.unlock();
            }
        }
    }

    /**
     * 【文章 27-16】锁内重建：double-check 后回源写回（逻辑过期时刻 = now + 基准）。
     *
     * <p>二查命中新鲜数据直接返回——这就是"拿锁后必须二次查缓存"的生产实现。
     * 查库为空写 data=null 哨兵条目：不存在的热点 id 同样只回源一次，
     * 逻辑过期 + 防穿透在热点路径合流。
     *
     * <p>HOT_LOT 键刻意不设物理 TTL（set 不带过期参数）：
     * 物理过期会让键消失退回"首次加载"路径，逻辑过期的"永远有值"承诺即被破坏。
     * 键的清理责任在运维（拍品下架时 evictHotLot），注释讲透边界。
     */
    private void rebuildIfStale(long lotId) {
        String key = RedisKeyConstants.HOT_LOT + lotId;
        Object cached = redisTemplate.opsForValue().get(key);
        if (cached instanceof HotLotEntry entry
                && System.currentTimeMillis() <= entry.getLogicalExpireAt()) {
            // double-check 命中：等锁期间别人已重建，无需重复回源
            return;
        }
        Lot lot = lotRepository.findById(lotId).orElse(null);
        long expireAt = System.currentTimeMillis() + TtlConstants.HOT_LOGICAL_BASE.toMillis();
        redisTemplate.opsForValue().set(key, new HotLotEntry(lot, expireAt));
        log.debug("热点拍品重建完成: lotId={}, 存在={}", lotId, lot != null);
    }

    /**
     * 【文章 27-16】首次加载（互斥重建同步版）：键不存在时的防击穿路径。
     *
     * <p>与逻辑过期分支的区别：此时<b>没有旧值可返回</b>，调用方必须等到数据——
     * 拿锁者同步重建；未拿锁者短 sleep(50ms) 重试读缓存（重建通常毫秒级完成），
     * 2 秒期限兜底直接重建（防持锁进程崩溃后全员无限等）。
     * 这正是"互斥重建防击穿"演进链的生产形态（demo.cache 有 synchronized/SETNX 对照）。
     */
    private Optional<Lot> initialLoad(long lotId, String key) {
        long deadline = System.currentTimeMillis() + INITIAL_LOAD_RETRY_DEADLINE_MILLIS;
        while (System.currentTimeMillis() < deadline) {
            RLock lock = rebuildLock(lotId);
            boolean locked = false;
            try {
                locked = lock.tryLock(0, REBUILD_LOCK_LEASE_SECONDS, TimeUnit.SECONDS);
                if (locked) {
                    rebuildIfStale(lotId);
                    Object cached = redisTemplate.opsForValue().get(key);
                    if (cached instanceof HotLotEntry entry) {
                        putL1(lotId, entry);
                        return Optional.ofNullable(entry.getData());
                    }
                    return Optional.empty();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return Optional.empty();
            } finally {
                if (locked) {
                    lock.unlock();
                }
            }
            // 未拿锁：短 sleep 后重试读缓存——重建者大概率已写回
            try {
                Thread.sleep(50L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return Optional.empty();
            }
            Object cached = redisTemplate.opsForValue().get(key);
            if (cached instanceof HotLotEntry entry) {
                putL1(lotId, entry);
                return Optional.ofNullable(entry.getData());
            }
        }
        // 期限兜底：直接重建（不拿锁）——宁可偶发重复回源，不可让请求无限挂起
        rebuildIfStale(lotId);
        Object cached = redisTemplate.opsForValue().get(key);
        if (cached instanceof HotLotEntry entry) {
            putL1(lotId, entry);
            return Optional.ofNullable(entry.getData());
        }
        return Optional.empty();
    }

    /**
     * 【文章 27-16】主动失效热点缓存：Redis 键 + 本机 L1 双删。
     *
     * <p>业务作用：拍品下架/重大信息修正时调用。边界必须讲清：
     * L1 是 JVM 本地缓存，本方法只能清<b>本实例</b>的 L1，
     * 其他实例的 L1 要等 5 秒 TTL 自然到期——这是 L1 换极致读速度的代价，
     * 秒级陈旧在热点展示场景可接受（价格精确路径不走热点缓存）。
     */
    public void evictHotLot(long lotId) {
        redisTemplate.delete(RedisKeyConstants.HOT_LOT + lotId);
        l1Cache.remove(lotId);
    }

    /**
     * 【文章 27-16】L1 写入（有界）：超过上限先淘汰最旧条目再放入。
     *
     * <p>为什么按插入序淘汰而不是 LRU：手写 LRU 需要双向链表 + 哈希联动，
     * 复杂度与出错面陡增；热点键集合相对稳定，插入序淘汰（FIFO）
     * 效果接近且实现简单。生产引 Caffeine 后换 W-TinyLFU 更优（pom 冻结不引）。
     * min(comparingLong(storedAt)) 找最旧：O(n) 扫描只在超限时发生，
     * 1024 上限下成本可忽略。
     */
    private void putL1(long lotId, HotLotEntry entry) {
        if (l1Cache.size() >= L1_MAX_SIZE) {
            l1Cache.entrySet().stream()
                    .min(Comparator.comparingLong(e -> e.getValue().storedAt()))
                    .ifPresent(oldest -> l1Cache.remove(oldest.getKey()));
        }
        l1Cache.put(lotId, new L1Entry(entry, System.currentTimeMillis()));
    }

    /**
     * 【文章 27-16】L1 定时清理：每 30 秒扫除过期条目，防冷键长期占位。
     *
     * <p>为什么读路径判过期还不够：读时判定只保证"不返回过期值"，
     * 过期条目本身仍占内存——永不复访的冷键会一直滞留。
     * 定时主动清理把内存占用钉在"活跃热点集"规模。
     * fixedDelay 而非 fixedRate：上一轮清理完成后隔 30s 再开始下一轮，
     * 清理耗时波动不会造成任务堆叠。initialDelay 30s：启动初期 L1 为空，
     * 无需立即清理。SchedulingConfig 已开 @EnableScheduling，本注解才生效。
     */
    @Scheduled(fixedDelay = 30_000L, initialDelay = 30_000L)
    public void purgeExpiredL1() {
        long now = System.currentTimeMillis();
        l1Cache.entrySet().removeIf(e -> now - e.getValue().storedAt() >= L1_TTL_MILLIS);
    }

    /**
     * 【文章 27-16】重建锁句柄：LOCK 前缀 + 业务名 + lotId（键名单一来源纪律）。
     * 与 M2 落槌锁（LOCK+"lot:"+id）业务名不同，互不干扰。
     */
    private RLock rebuildLock(long lotId) {
        return redisson.getLock(RedisKeyConstants.LOCK + "hot-rebuild:" + lotId);
    }

    /**
     * 【文章 27-16】L1 视图（包级可见，仅供同包测试断言容量/清理行为）。
     * 生产代码不暴露内部缓存结构——测试需要白盒观察时才开此最小口子。
     */
    ConcurrentHashMap<Long, L1Entry> l1View() {
        return l1Cache;
    }
}