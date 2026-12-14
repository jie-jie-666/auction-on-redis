package com.example.gavel.lock;

import org.redisson.api.RLock;
import org.redisson.api.RReadWriteLock;
import org.redisson.api.RedissonClient;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.function.Supplier;

/**
 * 【文章 27-16】读写锁缓存服务：writeLock 包缓存重建写、readLock 包读，防重建击穿。
 *
 * <p>═══ 类头四问 ═══
 *
 * <p><b>① 为什么用它（不用会怎样）</b>：热点拍品详情缓存失效的瞬间，成百上千
 * 请求同时未命中，若都去回源 DB 重建缓存，数据库被同一查询打穿（缓存击穿）。
 * 互斥锁（如 RLock）能挡住重建，但把"读缓存"也互斥了——读读之间本无冲突，
 * 排队读白白损失吞吐。读写锁精确区分两种操作：读读共享（并发读不排队）、
 * 读写互斥（重建时读等待，保证不读到半截数据）、写写互斥（只有一个线程重建）。
 *
 * <p><b>② 利用 Redis 的什么性质</b>：
 * <ul>
 *   <li><b>Hash 计数结构</b>：Redisson 读写锁在 Redis 里是一个 Hash——
 *       写锁 field=持有者标识/重入次数，读锁 field=各读者标识/计数，
 *       读读共享靠"多个读者 field 并存"实现；</li>
 *   <li><b>内部 Lua 原子性</b>：加读锁前检查"有无写锁持有者"、加写锁前检查
 *       "有无任何读者/写者"，判断+写入在脚本内原子完成，无检查-写入竞态；</li>
 *   <li><b>TTL + 看门狗</b>：读锁/写锁都支持自动续期与崩溃过期，不会死锁；</li>
 *   <li><b>Pub/Sub 通知</b>：写锁释放唤醒等待的读者，反之亦然。</li>
 * </ul>
 *
 * <p><b>③ 怎么实现</b>：get 包 readLock；rebuild 包 writeLock（回源+写缓存）；
 * getOrRebuild 组合两者——先读锁查缓存，未命中释放读锁、拿写锁、<b>双重检查</b>
 * 再查一次（等写锁期间可能别的线程已重建），仍未命中才回源。
 *
 * <p><b>④ 同等或更优替代（只列同等或更好，附边界）</b>：
 * <ul>
 *   <li><b>逻辑过期方案（热点场景更优）</b>：键永不过期、值内嵌过期时间，
 *       发现过期由一个线程异步重建、其他线程先返回旧值——读路径完全无锁，
 *       吞吐更高；代价是短暂读到旧数据。本平台 HOT_LOT 键即此路线（M1），
 *       与本服务互补：强一致读用读写锁，极致吞吐用逻辑过期；</li>
 *   <li><b>互斥锁 RLock + 双重检查（同等偏简）</b>：读也互斥，实现更简单，
 *       读多写少且读耗时极短时吞吐损失可忽略；读耗时可观时读写锁更优；</li>
 *   <li><b>JDK ReentrantReadWriteLock（单机同等）</b>：仅单 JVM 有效，
 *       多实例部署必须用分布式读写锁，否则各实例各自重建，击穿依旧。</li>
 * </ul>
 *
 * <p>═══ 两个必须讲清的边界 ═══
 * <ul>
 *   <li><b>锁键与缓存键必须不同名</b>：Redisson 锁在 Redis 里是 Hash 类型，
 *       缓存值是 String 类型——若锁名==缓存键，加锁时对该键写 Hash 直接
 *       WRONGTYPE 报错。本服务锁名=缓存键+":rwlock"，物理隔离；</li>
 *   <li><b>严禁锁升级</b>：持有读锁时直接申请写锁会死锁——两个读者都想升级，
 *       互相等对方释放读锁，永远等不到。getOrRebuild 的写法是"先释放读锁、
 *       再申请写锁、双重检查补窗口"，这是读写锁使用的铁律。</li>
 * </ul>
 *
 * <p>语法机制：RReadWriteLock.readLock()/writeLock() 各返回一个 RLock，
 * 用法与普通锁一致但共享语义不同；Supplier 回源回调把"数据从哪来"交给调用方，
 * 本服务只管并发纪律；finally + isHeldByCurrentThread 防护释放。
 */
@Component
public class ReadWriteLockCacheService {

    /** 锁名后缀：与缓存键物理隔离，避免 Hash 锁键与 String 缓存键 WRONGTYPE 冲突 */
    private static final String LOCK_SUFFIX = ":rwlock";

    /** Redisson 客户端：读写锁分布式对象来源 */
    private final RedissonClient redisson;

    /** 字符串模板：缓存值读写（本服务缓存载荷为字符串/JSON 文本） */
    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 27-16】构造器注入：双依赖 final 不可变，显式可测试 */
    public ReadWriteLockCacheService(RedissonClient redisson, StringRedisTemplate stringRedisTemplate) {
        this.redisson = redisson;
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 27-16】读缓存（readLock 包裹）：读读共享，多个读者并发读不排队。
     *
     * <p>业务作用：详情页高频读路径。读锁保证"读的时候没有写者在重建"，
     * 不会读到重建一半的数据；读者之间完全并发，吞吐不受互斥锁影响。
     *
     * <p>语法机制：readLock().lock() 阻塞直到没有写锁持有者；多个读者可
     * 同时持有（Hash 里多个读者 field 并存）。finally 防护释放。
     *
     * @param cacheKey 缓存键（如 RedisKeyConstants.LOT_DETAIL + lotId）
     * @return 缓存值；null=未命中（调用方决定是否走 getOrRebuild 回源）
     */
    public String get(String cacheKey) {
        RLock readLock = readLock(cacheKey);
        readLock.lock();
        try {
            return stringRedisTemplate.opsForValue().get(cacheKey);
        } finally {
            if (readLock.isHeldByCurrentThread()) {
                readLock.unlock();
            }
        }
    }

    /**
     * 【文章 27-16】重建缓存（writeLock 包裹）：回源加载+写缓存，读写/写写互斥。
     *
     * <p>业务作用：缓存失效后的唯一重建入口。写锁保证同一时刻只有一个线程
     * 回源 DB——其余线程在锁外等待，醒来直接读新缓存，数据库只挨一次查询。
     *
     * <p>语法机制：writeLock().lock() 阻塞直到没有任何读者/写者；
     * loader.get() 的回源耗时由看门狗续期兜底（lock() 不传租期），
     * 回源再慢锁也不会提前过期。TTL 随写入一次给齐（SET 带过期，非两步）。
     *
     * @param cacheKey 缓存键
     * @param ttl      新缓存的过期时长
     * @param loader   回源加载回调（如查 DB 拼 JSON）
     * @return 重建后的缓存值
     */
    public String rebuild(String cacheKey, Duration ttl, Supplier<String> loader) {
        RLock writeLock = writeLock(cacheKey);
        writeLock.lock();
        try {
            String value = loader.get();
            // 值与 TTL 一条 SET 写入：绝不 SET+EXPIRE 两步（非原子，崩溃留死键）
            stringRedisTemplate.opsForValue().set(cacheKey, value, ttl);
            return value;
        } finally {
            if (writeLock.isHeldByCurrentThread()) {
                writeLock.unlock();
            }
        }
    }

    /**
     * 【文章 27-16】读优先组合：读锁查缓存→未命中释放读锁→写锁双重检查→回源重建。
     *
     * <p>业务作用：缓存未命中的标准处理路径，把"读读共享、重建互斥"串成完整流程。
     * 双重检查是精髓：排队等写锁期间，前一个持锁者可能已完成重建——拿到写锁后
     * 再查一次缓存，命中就直接返回，避免重复回源（N 个并发未命中只回源 1 次）。
     *
     * <p>语法机制：注意读锁在申请写锁<b>之前</b>已释放——严禁持读锁升级写锁
     * （两个读者互相等待对方释放读锁，死锁）。释放读锁到拿到写锁之间的窗口
     * 由双重检查兜住：窗口内别人写入的缓存，第二次检查必然命中。
     *
     * @param cacheKey 缓存键
     * @param ttl      重建缓存的过期时长
     * @param loader   回源加载回调
     * @return 缓存值（命中或重建后）
     */
    public String getOrRebuild(String cacheKey, Duration ttl, Supplier<String> loader) {
        // 第一段：读锁查缓存（读读共享，高并发读不排队）
        String value = get(cacheKey);
        if (value != null) {
            return value;
        }
        // 第二段：写锁重建。get 返回时读锁已释放，此处申请写锁无升级死锁风险
        RLock writeLock = writeLock(cacheKey);
        writeLock.lock();
        try {
            // 双重检查：等写锁期间别的线程可能已重建，命中即返回，不再回源
            String recheck = stringRedisTemplate.opsForValue().get(cacheKey);
            if (recheck != null) {
                return recheck;
            }
            String rebuilt = loader.get();
            stringRedisTemplate.opsForValue().set(cacheKey, rebuilt, ttl);
            return rebuilt;
        } finally {
            if (writeLock.isHeldByCurrentThread()) {
                writeLock.unlock();
            }
        }
    }

    /** 【文章 27-16】取读锁：锁名=缓存键+后缀，与缓存键物理隔离防 WRONGTYPE */
    private RLock readLock(String cacheKey) {
        RReadWriteLock rwLock = redisson.getReadWriteLock(cacheKey + LOCK_SUFFIX);
        return rwLock.readLock();
    }

    /** 【文章 27-16】取写锁：与读锁同属一把读写锁（同一 Hash），互斥语义才成立 */
    private RLock writeLock(String cacheKey) {
        RReadWriteLock rwLock = redisson.getReadWriteLock(cacheKey + LOCK_SUFFIX);
        return rwLock.writeLock();
    }
}