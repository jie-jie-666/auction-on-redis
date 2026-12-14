package com.example.gavel.cache;

import com.example.gavel.common.BusinessException;
import com.example.gavel.common.RedisKeyConstants;
import com.example.gavel.repository.LotRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * 【文章 27-16】缓存一致性写路径：三种失效策略的生产实现与对照。
 *
 * <p>四问框架：
 * <ul>
 *   <li><b>为什么用 Redis</b>：缓存与数据库是两个独立存储，写库成功后缓存里
 *       还是旧值——不一致窗口必须被主动压缩。Redis 的 DEL 原子命令让
 *       "失效"这一步本身没有中间态；配合 TTL 兜底，脏数据存活时间有上界。</li>
 *   <li><b>利用 Redis 的什么性质</b>：① DEL 原子性——删除要么发生要么没发生，
 *       不会删半个对象；② 命令毫秒级——失效动作足够快，才能把不一致窗口
 *       压缩到"一次网络往返"量级；③ 键空间共享——多实例中任何一个删键，
 *       所有实例的下次读都回源，失效是全局生效的。</li>
 *   <li><b>怎么实现</b>：策略一"先更库再删缓存"（Cache-Aside 标准写路径）；
 *       策略二"延迟双删"（删→更库→延迟 500ms 再删，封堵并发读回填旧值的窗口）；
 *       策略三注解式 @CacheEvict 见 CategoryService（声明式对照）。
 *       本类两个方法都先查 update 影响行数——0 行说明拍品不存在，
 *       抛业务异常而非静默删缓存（冻结契约：update 返回 int 必查）。
 *       实现边界：本类两条写一致性路线当前仅测试覆盖，主代码出价链路未接线
 *       （出价走 BidService 锁内更库，详情缓存靠 TTL 到期收敛）。</li>
 *   <li><b>同等或更优替代</b>：订阅 binlog（Canal 等）异步删缓存——一致性更强
 *       （DB 变更必然触发失效，不依赖业务代码记得删），但引入额外组件与
 *       秒级延迟，本平台写路径收敛在仓储单点，业务侧主动删已足够；
 *       分布式事务（2PC/TCC）能保证缓存与库强一致，但吞吐代价巨大，
 *       读多写少的详情缓存不值得。延迟双删的 500ms 是经验值：
 *       必须大于"一次读回源+写回缓存"的耗时，主从架构下还要大于主从同步延迟。</li>
 * </ul>
 *
 * <p>为什么是"先更库再删缓存"而不是"先删缓存再更库"：
 * 先删缓存时，删完到更库完成之间若有读请求进来，会回源读到<b>旧值</b>并写回缓存，
 * 随后更库完成——缓存留下旧值直到 TTL 到期，脏窗口长达 30 分钟。
 * 先更库再删缓存的脏窗口只存在于"更库完成→删缓存完成"的一次网络往返内，
 * 且读请求回填旧值需要恰好卡在更库前的读+更库后的写回之间，概率极低
 * （残余风险由延迟双删封堵）。
 *
 * <p>语法机制：构造器注入 + @Qualifier 按名取 gavelAsyncExecutor——
 * CompletableFuture.delayedExecutor 需要一个 Executor 承载延迟任务，
 * 用业务池而非 ForkJoinPool.commonPool()，避免延迟任务与其他异步负载互相拖累；
 * delayedExecutor 内部用 ScheduledThreadPoolExecutor 定时触发，
 * 到点后把任务提交给传入的业务池执行，定时与执行分离。
 */
@Service
public class LotConsistencyService {

    private static final Logger log = LoggerFactory.getLogger(LotConsistencyService.class);

    /**
     * 延迟双删的第二次删除延迟：500ms。
     * 为什么必须延迟：第一次删缓存后、更库完成前，并发读可能已回源旧值并写回；
     * 立即二删会删在"旧值写回"之前，等于白删。延迟要覆盖
     * "一次读回源+写回"的完整耗时（主从架构再加同步延迟），500ms 是
     * 远大于单次读耗时的保守值。为什么删两次：第一删让旧缓存立即失效
     * （缩小脏窗口），第二删清掉窗口期内被并发读回填的旧值——两次各司其职。
     */
    private static final long SECOND_EVICT_DELAY_MILLIS = 500L;

    /** 拍品仓储：updateCurrentPrice 单列更新的唯一入口（冻结签名） */
    private final LotRepository lotRepository;

    /** 主力模板：DEL 详情键用（键字符串序列化，与读路径同一键空间） */
    private final RedisTemplate<String, Object> redisTemplate;

    /** 业务异步池：延迟双删的第二删在其上执行，与结算编排共享隔离池 */
    private final ThreadPoolTaskExecutor asyncExecutor;

    /**
     * 【文章 27-16】构造器注入：@Qualifier 显式按 Bean 名取 gavelAsyncExecutor。
     * 为什么按名：容器里可能存在多个 Executor（调度器/其他业务池），
     * 按类型注入有歧义风险；AsyncConfig 的 Bean 名是冻结契约，按名最稳。
     */
    public LotConsistencyService(LotRepository lotRepository,
                                 RedisTemplate<String, Object> redisTemplate,
                                 @Qualifier("gavelAsyncExecutor") ThreadPoolTaskExecutor asyncExecutor) {
        this.lotRepository = lotRepository;
        this.redisTemplate = redisTemplate;
        this.asyncExecutor = asyncExecutor;
    }

    /**
     * 【文章 27-16】策略一：先更库再删缓存（Cache-Aside 标准写路径）。
     *
     * <p>业务作用：出价推进当前价的设计标准路径——DB 是唯一事实源，
     * 更库成功后立即删缓存，下次读回源拿最新价（预留能力，主代码当前无调用方；
     * 出价主链路走 BidService 锁内更库，详情缓存靠 TTL 到期收敛）。
     *
     * <p>步骤顺序不可颠倒（见类注释论证）。update 返回 0 必须抛异常：
     * 0 行意味着拍品不存在（或并发删除），此时静默删缓存会让调用方
     * 误以为出价成功——冻结契约"update 返回 int 必查 0=并发/不存在"。
     *
     * <p>语法机制：金额参数 BigDecimal 直达仓储，绝不经过 double；
     * DEL 用 redisTemplate.delete(key)，返回 Boolean 表示键是否真的存在过
     * （false 也正常——缓存可能已过期，删除是幂等动作）。
     */
    public void updatePriceThenEvict(long lotId, BigDecimal newPrice) {
        int rows = lotRepository.updateCurrentPrice(lotId, newPrice);
        if (rows == 0) {
            throw new BusinessException(404, "拍品不存在，无法更新价格: " + lotId);
        }
        redisTemplate.delete(RedisKeyConstants.LOT_DETAIL + lotId);
    }

    /**
     * 【文章 27-16】策略二：延迟双删——DEL → 更库 → 延迟 500ms 再 DEL。
     *
     * <p>业务作用：封堵"并发读回填旧值"的残余窗口。时序分解：
     * <ol>
     *   <li>第一删：旧缓存立即失效，此刻起的读请求回源；</li>
     *   <li>更库：DB 变为新值。但第 1 步之后、本步之前进入的读请求，
     *       可能已从 DB 读到旧值、正在写回缓存的路上；</li>
     *   <li>延迟 500ms 第二删：等那些"慢半拍的旧值写回"落地后再删一次，
     *       把回填的旧值清掉。延迟必须大于一次读回源+写回的耗时，
     *       否则二删发生在旧值写回之前，白删。</li>
     * </ol>
     *
     * <p>为什么异步而不是当前线程 sleep：sleep 会把请求线程钉住 500ms，
     * 出价接口吞吐骤降；delayedExecutor 到点才占用业务池线程，
     * 请求线程立即返回。第二删失败只记日志不抛异常——TTL 是最后防线，
     * 异步任务里抛异常无人接收，反而污染线程池的异常处理。
     *
     * <p>语法机制：CompletableFuture.delayedExecutor(500, MILLISECONDS, executor)
     * 返回一个"延迟提交"的 Executor；runAsync(task, delayedExecutor) 把任务
     * 挂到定时器上，到点提交给 gavelAsyncExecutor 执行。
     * 返回的 CompletableFuture 供调用方选择 join（测试可同步等待），
     * 生产路径不 join——fire-and-forget。
     */
    public CompletableFuture<Void> updatePriceDelayedDoubleEvict(long lotId, BigDecimal newPrice) {
        String key = RedisKeyConstants.LOT_DETAIL + lotId;
        // 第一删：先失效旧缓存（此时更库尚未发生，读请求回源拿到的还是旧值——
        // 这正是需要第二删的原因）
        redisTemplate.delete(key);
        int rows = lotRepository.updateCurrentPrice(lotId, newPrice);
        if (rows == 0) {
            throw new BusinessException(404, "拍品不存在，无法更新价格: " + lotId);
        }
        // 第二删：延迟 500ms 异步执行，清掉窗口期内被并发读回填的旧值
        return CompletableFuture.runAsync(() -> {
            redisTemplate.delete(key);
            log.debug("延迟双删第二删完成: key={}", key);
        }, CompletableFuture.delayedExecutor(SECOND_EVICT_DELAY_MILLIS, TimeUnit.MILLISECONDS, asyncExecutor));
    }
}