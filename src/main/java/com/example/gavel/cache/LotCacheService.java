package com.example.gavel.cache;

import com.example.gavel.common.RedisKeyConstants;
import com.example.gavel.common.TtlConstants;
import com.example.gavel.entity.Lot;
import com.example.gavel.repository.LotRepository;
import com.example.gavel.util.RedisCacheUtil;
import org.redisson.api.RBloomFilter;
import org.redisson.api.RedissonClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

/**
 * 【文章 27-16】拍品详情 Cache-Aside 服务：M1 缓存一致性的主战场。
 *
 * <p>四问框架：
 * <ul>
 *   <li><b>为什么用 Redis</b>：拍品详情是全站读 QPS 最高的接口（列表页点进、
 *       出价前查看、围观刷新），每次都查 MySQL 会让磁盘 IO 与连接池成为瓶颈。
 *       把 Lot JSON 放进 Redis，绝大多数读在内存层命中，DB 只承接
 *       首次回源与缓存失效后的少量重建。</li>
 *   <li><b>利用 Redis 的什么性质</b>：① 内存速度——GET 微秒级，比 DB 查询快
 *       两个数量级；② TTL 自动过期——30 分钟兜底 + 随机抖动防雪崩，
 *       即使主动失效遗漏，脏数据也有确定的存活上限；③ 位图（布隆过滤器底层）——
 *       10000 容量 1% 误判率只需约 12KB 内存，就能挡掉海量无效 id。</li>
 *   <li><b>怎么实现</b>：Cache-Aside（旁路缓存）读路径三层防线——
 *       布隆前置拦截（说"没有"一定没有）→ 读缓存（命中真实 Lot 直接返回 /
 *       命中哨兵返回空）→ 未命中查库写回（存在写 Lot + 随机 TTL；
 *       不存在写 CacheNullValue 哨兵 + 5 分钟短 TTL）。
 *       写路径"先更库再删缓存"由 LotConsistencyService 提供（预留能力，主链路当前未接线）。</li>
 *   <li><b>同等或更优替代</b>：Read/Write-Through（缓存层代理读写 DB）一致性
 *       更强但需要缓存中间件支持且写路径变慢，本平台写少读多、
 *       Cache-Aside 足够；Write-Behind（异步批量落库）吞吐更高但有丢数据窗口，
 *       拍卖金额场景不可接受。防穿透层面"布隆+哨兵"已是纯缓存层最优组合
 *       （见 CacheNullValue 类注释论证）。</li>
 * </ul>
 *
 * <p>为什么选"删缓存"而不是"更新缓存"（写路径策略，与一致性服务呼应）：
 * 更新缓存需要把完整新对象写回，若两个写请求并发，后写库的可能先写缓存，
 * 缓存留下旧值；删除则把重建推迟到下一次读，天然以 DB 最新值为准。
 * 且详情对象由多列聚合而来，每次写都全量重建缓存是浪费——懒重建更经济。
 *
 * <p>语法机制：@Service 注册 + 构造器注入四个 final 依赖（禁字段注入——
 * 依赖列表显式不可变，单测可直接 new）；RedisTemplate&lt;String,Object&gt;
 * 的 JSON 值序列化带 @class 指纹，读回 instanceof 区分 Lot 与哨兵；
 * 布隆初始化用 volatile + synchronized 双检锁保证全 JVM 只 tryInit 一次。
 *
 * <p>★服务器配置（任务23）——maxmemory/淘汰策略（三层防线的键性质不同）：
 * GET/SET 命令本身开箱即用无需额外配置；本服务三类键对淘汰的容忍度——
 * 详情键（30 分钟基准+随机抖动 TTL）与哨兵键（5 分钟短 TTL）都可淘汰：
 * 丢了回源重建，Cache-Aside 读路径天然兼容；布隆位图无 TTL 不可再生——
 * 被淘汰后 contains 全假，真实拍品被误拒（拦截层失效比穿透更隐蔽）。
 * <ul>
 *   <li><b>maxmemory（如 128mb）</b>：默认 0=不限——64 位系统内存耗尽被 OOM
 *       killer 杀进程。conf＋重启（也可 CONFIG SET 运行时）。</li>
 *   <li><b>maxmemory-policy volatile-lru</b>：默认 noeviction——内存满后写命令报
 *       OOM，回源写回失败。volatile-lru 只淘汰带 TTL 键：详情/哨兵可再生随便
 *       淘，布隆位图无 TTL 天然免淘汰；allkeys-lru 会把位图一并淘汰（拦截
 *       失效），完整权衡见 conf 的 maxmemory-policy 段。conf/CONFIG SET 两态皆可。</li>
 *   <li><b>lazyfree-lazy-expire yes / lazyfree-lazy-eviction yes</b>：默认 no——
 *       大对象到期/被淘时同步释放阻塞主线程；改 yes 交后台线程异步释放，
 *       详情读路径 P99 不被过期抖动拖尾。conf/CONFIG SET 两态皆可。</li>
 * </ul>
 * 互引：deploy/redis-production.conf（内存/淘汰段）与文章 27 ch18。
 */
@Service
public class LotCacheService {

    private static final Logger log = LoggerFactory.getLogger(LotCacheService.class);

    /** 详情 TTL 抖动窗口：30 分钟基准上叠加 [0,5min] 随机增量，批量键到期时间摊开防雪崩 */
    private static final Duration DETAIL_JITTER = Duration.ofMinutes(5);

    /** 布隆过滤器预期容量：覆盖拍品总量增长余量（当前种子 8 件，按万件规划） */
    private static final long BLOOM_EXPECTED_INSERTIONS = 10_000L;

    /** 布隆误判率 1%：误判只是"多查一次库+写一个哨兵"，代价可控，换更小的位图内存 */
    private static final double BLOOM_FALSE_PROBABILITY = 0.01;

    /** 缓存读写统一入口：经 RedisCacheUtil 封装，受 AOP 总开关管控——
     * gavel.cache.enabled=false 时 get 短路返回 null，本服务自然降级查库 */
    private final RedisCacheUtil cacheUtil;

    /** 拍品仓储：缓存未命中时的唯一回源入口（冻结契约，签名不改） */
    private final LotRepository lotRepository;

    /** Redisson 客户端：取 RBloomFilter 分布式布隆过滤器（多实例共享同一位图） */
    private final RedissonClient redisson;

    /** 布隆就绪标志：volatile 保证多线程可见性，配合双检锁只初始化一次 */
    private volatile boolean bloomReady;

    /**
     * 【文章 27-16】构造器注入：单构造器 Spring 自动装配，三个依赖 final 不可变。
     * 为什么不用 @Autowired 字段注入：字段注入隐藏依赖、无法声明 final、
     * 单测必须起容器或反射塞值；构造器注入让依赖一目了然且可直接 new 出来测。
     */
    public LotCacheService(RedisCacheUtil cacheUtil,
                           LotRepository lotRepository,
                           RedissonClient redisson) {
        this.cacheUtil = cacheUtil;
        this.lotRepository = lotRepository;
        this.redisson = redisson;
    }

    /**
     * 【文章 27-16】读拍品详情：布隆拦截 → 缓存命中/哨兵 → 回源写回，三层防线完整路径。
     *
     * <p>业务作用：详情接口的唯一数据入口。返回 Optional 显式表达
     * "拍品可能不存在"——控制器据此抛 404 业务异常，绝不把 null 裸传出去。
     *
     * <p>逐层讲作用：
     * <ol>
     *   <li>布隆说"不存在"→ 直接空返回，<b>零 Redis GET、零 DB 查询</b>。
     *       布隆的数学性质：不存在误判（说没有一定没有），存在有误判（说有未必有），
     *       所以"拒绝"分支可以无条件信任，"放行"分支仍需后续验证。</li>
     *   <li>缓存命中哨兵 → 空返回。哨兵是上次查库确认不存在后写下的，
     *       5 分钟 TTL 内同样的无效 id 不再回源——这就是防穿透的第二层。</li>
     *   <li>缓存命中 Lot → 直接返回，全程不碰 DB。</li>
     *   <li>未命中 → 查库：存在则写回 Lot + randomTtl(30min, 5min 抖动)；
     *       不存在则写哨兵 + 5min 短 TTL。写回后本次请求即返回 DB 值。</li>
     * </ol>
     *
     * <p>语法机制：instanceof 模式匹配（JDK 16+）{@code cached instanceof Lot lot}
     * 一步完成类型判定+绑定变量，省去强转；哨兵判定必须放在 Lot 判定之前语义才清晰
     * （两者互斥，顺序实际无碍，但先排除异常态更符合阅读直觉）。
     */
    public Optional<Lot> getLotDetail(long lotId) {
        // 懒初始化：首次读路径触发 tryInit+全量灌入（双检锁保证只一次），
        // 之后 volatile 快速路径零开销。不初始化就拦截等于布隆形同虚设
        ensureBloomReady();
        // 第一层：布隆前置拦截。误判放行不要紧——后面查库为空会写哨兵兜底
        if (bloomRejects(lotId)) {
            return Optional.empty();
        }
        String key = RedisKeyConstants.LOT_DETAIL + lotId;
        Object cached = cacheUtil.get(key);
        // 第二层：哨兵命中——"不存在"也是缓存结果，直接空返回不回源
        if (cached instanceof CacheNullValue) {
            return Optional.empty();
        }
        // 第三层：真实数据命中——内存速度返回，DB 零压力
        if (cached instanceof Lot lot) {
            return Optional.of(lot);
        }
        // 未命中回源：Optional 空是正常分支（布隆误判/新删除的拍品），不是错误
        Optional<Lot> fromDb = lotRepository.findById(lotId);
        if (fromDb.isPresent()) {
            // 随机 TTL：同批预热的键不会同一秒集体到期（防雪崩，见 TtlConstants）
            cacheUtil.set(key, fromDb.get(),
                    TtlConstants.randomTtl(TtlConstants.LOT_DETAIL, DETAIL_JITTER));
        } else {
            // 空值哨兵：短 TTL 保证新拍品上架后最多 5 分钟可见
            cacheUtil.set(key, new CacheNullValue(), TtlConstants.NULL_CACHE);
        }
        return fromDb;
    }

    /**
     * 【文章 27-16】按场次查拍品清单：直查仓储（idx_lot_session 索引路径）。
     *
     * <p>业务作用：场次详情页列表数据源。为什么不缓存整份列表：
     * 列表内容随出价/上下架频繁变动，缓存失效面大（任一元素变都要删整键），
     * 命中率低收益小；单件详情才是高频稳定读，缓存粒度落在单件上更经济。
     * 纯 id 列表的高频路径（M3 落槌遍历）走 WarmupService 预热的
     * SESSION_INDEX（List 结构 LRANGE），与本方法分工互补。
     */
    public List<Lot> listBySession(long sessionId) {
        return lotRepository.findBySessionId(sessionId);
    }

    /**
     * 【文章 27-16】主动失效拍品详情缓存：写路径"先更库再删缓存"的删除半步。
     *
     * <p>业务作用：写路径主动失效的删除半步（预留能力，主代码当前无调用方，仅测试覆盖）；
     * 当前出价链路不删详情缓存，失效靠 TTL 到期收敛。
     * 为什么删而不是改：见类注释"删缓存优于更新缓存"论证。
     * 利用 Redis 性质：DEL 是 O(1) 原子命令，删除瞬间完成，
     * 不存在"改了一半"的中间态。
     */
    public void evictLotDetail(long lotId) {
        cacheUtil.delete(RedisKeyConstants.LOT_DETAIL + lotId);
    }

    /**
     * 【文章 27-16】预热写入拍品详情：WarmupService 建拍品/开场前批量调用。
     *
     * <p>业务作用：把回源成本从"用户首次访问"挪到"开场前的低峰预热"，
     * 开拍瞬间的读洪峰全部命中缓存。与 getLotDetail 的懒写回共用同一键与 TTL 策略，
     * 两条写入路径语义一致，不会出现"预热键与懒加载键 TTL 策略漂移"。
     */
    public void warmLotDetail(Lot lot) {
        cacheUtil.set(RedisKeyConstants.LOT_DETAIL + lot.getId(), lot,
                TtlConstants.randomTtl(TtlConstants.LOT_DETAIL, DETAIL_JITTER));
    }

    /**
     * 【文章 27-16】布隆拦截判定：true = 布隆断言"一定不存在"，可直接拒绝。
     *
     * <p>语法机制：RBloomFilter.contains 底层是 GETBIT 若干位（哈希定位），
     * 全 1 才返回 true；任一位为 0 即"一定不存在"。位图在 Redis 服务端，
     * 多实例共享同一份——A 实例预热加入的 id，B 实例同样认得。
     * 未初始化时返回 false（放行）：宁可多查一次库，不可误拒真实拍品。
     *
     * <p>★服务器配置（任务23）：工程布隆走 Redisson 原生位图（SETBIT/GETBIT
     * 命令），开箱即用无需额外配置、无需加载 redisbloom 模块（与 BF.ADD/
     * BF.EXISTS 模块方案对照；位图无 TTL 的淘汰保护见类头★服务器配置段）。
     */
    public boolean bloomRejects(long lotId) {
        if (!bloomReady) {
            return false;
        }
        return !bloomFilter().contains(lotId);
    }

    /**
     * 【文章 27-16】布隆全量预热：tryInit(10000, 0.01) + add 全量 lotId。
     *
     * <p>业务作用：布隆过滤器只有装进全部真实 id 才能正确拦截——
     * 空布隆会把所有真实拍品都判成"不存在"，详情接口全员 404，
     * 所以预热是布隆生效的前置条件，WarmupService 与首次访问都会触发。
     *
     * <p>语法机制：tryInit 是幂等初始化——键已存在返回 false 不覆盖
     * （覆盖会清掉已加入的 id，造成真实拍品被误拒）；首次创建返回 true。
     * add 底层 SETBIT 置 1，多个哈希函数定位多个位。
     * 返回本次加入的 id 数，供预热报告与测试断言。
     */
    public int bloomAddAll(List<Long> lotIds) {
        ensureBloomReady();
        RBloomFilter<Long> bloom = bloomFilter();
        for (Long id : lotIds) {
            bloom.add(id);
        }
        return lotIds.size();
    }

    /**
     * 【文章 27-16】布隆懒初始化（双检锁）：首次使用时 tryInit 并灌入全量 id。
     *
     * <p>为什么懒加载而不是 @PostConstruct：仓储切片测试（@JdbcTest）没有
     * Redis 连接，启动期强初始化会让无关测试容器起不来；懒加载把
     * "需要布隆才碰 Redis"的依赖边界收窄到真实调用路径。
     *
     * <p>双检锁逐行讲：第一次读 volatile 无锁快速路径（已就绪直接返回）；
     * synchronized 保证只有一个线程执行初始化；锁内再查一次——
     * 等锁期间别的线程可能已完成初始化，不二查会重复 tryInit/add。
     * tryInit 返回 false（键已存在，如实例重启后 Redis 位图仍在）时
     * 不重复灌库——位图里的 id 只增不减，重启后依然完整。
     */
    private void ensureBloomReady() {
        if (bloomReady) {
            return;
        }
        synchronized (this) {
            if (bloomReady) {
                return;
            }
            RBloomFilter<Long> bloom = bloomFilter();
            boolean created = bloom.tryInit(BLOOM_EXPECTED_INSERTIONS, BLOOM_FALSE_PROBABILITY);
            if (created) {
                // 首次创建：立即灌入全量真实 id，否则布隆会误拒所有拍品
                lotRepository.findAll().forEach(lot -> bloom.add(lot.getId()));
                log.info("布隆过滤器初始化完成：容量={}，误判率={}", BLOOM_EXPECTED_INSERTIONS, BLOOM_FALSE_PROBABILITY);
            }
            bloomReady = true;
        }
    }

    /**
     * 【文章 27-16】取布隆过滤器句柄：键名引用冻结常量 BLOOM_LOT（完整键，无尾冒号）。
     * getBloomFilter 每次调用返回轻量句柄对象，底层位图在 Redis 服务端共享，
     * 句柄本身无状态，无需缓存。
     */
    private RBloomFilter<Long> bloomFilter() {
        return redisson.getBloomFilter(RedisKeyConstants.BLOOM_LOT);
    }
}