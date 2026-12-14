package com.example.gavel.bid;

import com.example.gavel.common.BusinessException;
import com.example.gavel.common.RedisKeyConstants;
import com.example.gavel.entity.BidRecord;
import com.example.gavel.lock.SimpleRedisLock;
import com.example.gavel.ratelimit.FixedWindowRateLimiter;
import com.example.gavel.repository.BidRecordRepository;
import com.example.gavel.repository.LotRepository;
import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.RequiresRedisVersion;
import com.example.gavel.support.TestKeyCleanup;
import com.example.gavel.support.TestKeyLedger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.RedisZSetCommands.ZAddArgs;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 【文章 27-16】【复杂】BidService 镜像测试：五道闸 + 锁内读-比-写 + 派生数据全链路。
 *
 * <p>验证什么：
 * <ol>
 *   <li>冒烟成功：回执/DB 价格/流水/防重键 TTL≈24h/排行分数/历史头 JSON/锁释放；</li>
 *   <li>五道闸各业务码：4290 限流、4091 号牌、4031 随机码、4092 防重、
 *       4093 抢锁失败、4001 不存在、4002 低价、400 非法金额；</li>
 *   <li>失败补偿：防重占位后失败必删占位键（用户可立即重试）；</li>
 *   <li>随机码降级/严格双路径（键不存在跳过、存在严格匹配）；</li>
 *   <li>advanceRank 三态直触：新成员入榜/低分拒绝/等分拒绝/高分推进；</li>
 *   <li>8 线程并发出价：锁串行化无丢失更新，最终价=成功出价中的最高金额、
 *       流水数=成功数（云延迟下 4093 快速失败是合法分支，见并发测试 javadoc）；</li>
 *   <li>Pub/Sub 广播：真实订阅容器收到出价 JSON（契约形状）；</li>
 *   <li>原生 ZADD GT 对照（@RequiresRedisVersion("6.2")，本地 5.0.14 自动
 *       skip、云端 8.2.13 采证）：与 Lua 等价路线语义严格一致。</li>
 * </ol>
 *
 * <p>隔离纪律（leader 定向清理裁定）：
 * <ul>
 *   <li>本类<b>不加 @Transactional</b>——并发测试的工作线程不共享测试线程的
 *       事务，包事务会让子线程读不到测试插入的拍品；改用"唯一 id + 显式清理"；</li>
 *   <li>lotId/sessionId/userId 全部用本类独占 1_300_000_000 基址段 +
 *       AtomicLong 递增（步长 16 留出并发用户偏移空间），避开种子 1-8；
 *       旧派生 900000+nanoTime%1e6 模每 1ms 回绕可撞号（与
 *       BidControllerTest 同插 lot 表会主键冲突，与限流测试共用
 *       RATE 键段会跨类累加计数），段基址互异 + 去模递增 = 同 JVM
 *       全量跑绝对唯一（run3 flaky 根因硬化）；</li>
 *   <li>每测试把可能写入的全部业务键登记 TestKeyLedger（含失败路径残留），
 *       @AfterAll 先 DELETE 本类创建的 DB 行再 UNLINK 登记键——绝不 FLUSH/KEYS；</li>
 *   <li>PER_CLASS 生命周期让非静态 @AfterAll 访问实例字段。</li>
 * </ul>
 *
 * <p>【复杂】复杂点：①8 线程并发锁串行化——云 RTT≈40ms 下单次出价
 * 临界区≈8 次往返，排队靠后者退避自旋 5 次耗尽 4093 是契约内合法
 * 快速失败（锁契约「不无限等待」），旧断言钉死终价 2800 隐含
 * 「最高价必抢到锁」只在本地亚毫秒 RTT 下成立；不变量改为与调度
 * 无关：终价=成功出价中最高金额，流水=排行=历史=成功数四者同时
 * 相等即无丢失更新的完整证明（锁失效则低价覆盖高价终价必偏低）；
 * ②失败补偿——防重占位后任何失败必删占位（否则用户被误锁 24h），
 * 限流/号牌拒绝在占位之前不建键；③无事务约束——并发工作线程不
 * 共享测试线程事务，@Transactional 会让子线程读不到测试插入的
 * 拍品；④Pub/Sub 异步订阅——sleep 500ms 等订阅生效防丢帧，
 * CountDownLatch(5s) 有界等待；⑤跨版本 GT 对照——
 * @RequiresRedisVersion("6.2") 本地 5.0.14 自动 skip 云端采证，
 * ZADD 不带 CH 返回值只计新增成员（高分推进须读 zScore，返回
 * false 不代表没更新）。读者需注意：并发测试只容忍 4002/4093
 * 两类合法业务拒绝，其余异常码必须暴露（旧测试全吞掩盖过问题）；
 * idBase=1.3e9 独占段+步长 16 留出 userId 偏移，旧 nanoTime 模每
 * 1ms 回绕可撞号（run3 flaky 根因硬化）。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：BidService 出价全链路——五道闸各业务码
 *       （4290/4091/4031/4092/4093/4001/4002/400）、锁内读-比-写
 *       无丢失更新、失败补偿删占位、随机码降级/严格双路径、
 *       advanceRank GT 三态、回执/DB 价格/流水/防重 TTL≈24h/排行
 *       分数/历史头 JSON/锁释放逐项落位、Pub/Sub 广播契约形状、
 *       Lua vs 原生 ZADD GT 双路线等价。</li>
 *   <li><b>②怎么测</b>：真实 Redis+共享 H2+Spring 全装配（直调服务
 *       不走 MockMvc）；每测试显式插唯一 id 拍品（H2 允许向
 *       AUTO_INCREMENT 列显式插值不扰动种子序列），全部潜在写入
 *       业务键登记 TestKeyLedger（含失败路径残留，UNLINK 对不存在
 *       键幂等）；并发 CyclicBarrier(8)+synchronizedList 记成功金额+
 *       join(20s)；Pub/Sub 同连接工厂建真实订阅容器；GT 对照
 *       RedisCallback 原生 zAdd(ZAddArgs.empty().gt())；@AfterAll 先
 *       DELETE DB 行（流水→拍品）再 UNLINK 登记键+SCAN 前缀键。</li>
 *   <li><b>③为什么可以这样测</b>：业务码值/补偿行为/派生数据形状是
 *       冻结契约精确断言；并发终价用「成功中最高」性质不变量——
 *       云延迟下 4093 快速失败是合法分支，容忍非掩盖（生产审查
 *       确认临界区正确无竞态）；TTL 用 [23h,24h] 区间吸收执行耗时；
 *       唯一 id 段+无事务+显式清理是并发场景下唯一合法的隔离组合；
 *       版本守卫让 GT 对照在低版本内嵌自动 skip、云端高版本采证——
 *       跨版本语义不假红。</li>
 * </ul>
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BidServiceTest extends AbstractEmbeddedRedisTest {

    /** 原生 GT 对照测试专用前缀键（该测试不触 DB，无需业务键登记） */
    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    private final BidService bidService;
    private final JdbcTemplate jdbc;
    private final StringRedisTemplate stringRedisTemplate;
    private final LotRepository lotRepository;
    private final BidRecordRepository bidRecordRepository;
    private final PaddleSemaphoreService paddleSemaphoreService;
    private final SimpleRedisLock simpleRedisLock;
    private final FixedWindowRateLimiter fixedWindowRateLimiter;

    /** Pub/Sub 测试用：与模板同一连接工厂建订阅容器 */
    private final RedisConnectionFactory redisConnectionFactory;

    /** 业务键登记清单：本类全部潜在写入键，@AfterAll 精确 UNLINK */
    private final TestKeyLedger ledger;

    /** 本类创建的拍品 id：@AfterAll 逐个 DELETE 流水与拍品行 */
    private final List<Long> createdLotIds = new ArrayList<>();

    /** 唯一 id 基址：本类独占 1.3e9 段（与 BidControllerTest 1.4e9 段等互不重叠），
     *  去模无回绕——同 JVM 全量跑 DB 主键与 Redis 键均不跨类碰撞 */
    private final long idBase = 1_300_000_000L;

    /** id 序号：步长 16 递增，留出并发测试 userId=lotId+1..8 的偏移空间 */
    private final AtomicLong idSeq = new AtomicLong();

    /** 【文章 27-16】构造器注入：显式 @Autowired（测试构造器默认不自动装配） */
    @Autowired
    BidServiceTest(BidService bidService,
                   JdbcTemplate jdbc,
                   StringRedisTemplate stringRedisTemplate,
                   LotRepository lotRepository,
                   BidRecordRepository bidRecordRepository,
                   PaddleSemaphoreService paddleSemaphoreService,
                   SimpleRedisLock simpleRedisLock,
                   FixedWindowRateLimiter fixedWindowRateLimiter,
                   RedisConnectionFactory redisConnectionFactory) {
        this.bidService = bidService;
        this.jdbc = jdbc;
        this.stringRedisTemplate = stringRedisTemplate;
        this.lotRepository = lotRepository;
        this.bidRecordRepository = bidRecordRepository;
        this.paddleSemaphoreService = paddleSemaphoreService;
        this.simpleRedisLock = simpleRedisLock;
        this.fixedWindowRateLimiter = fixedWindowRateLimiter;
        this.redisConnectionFactory = redisConnectionFactory;
        this.ledger = new TestKeyLedger(stringRedisTemplate);
    }

    /** 下一个唯一 id（步长 16）：lotId/sessionId/userId 共用同一号段 */
    private long nextId() {
        return idBase + idSeq.incrementAndGet() * 16;
    }

    /**
     * 显式插入测试拍品：id/session_id 用唯一号（session_id=lotId 一号两用，
     * 每测试独立场次避开种子场次与号牌键互踩）；status/时间列走 DB 默认值。
     * H2 允许向 AUTO_INCREMENT 列显式插值，不扰动种子自增序列。
     */
    private long freshLot() {
        long lotId = nextId();
        jdbc.update("INSERT INTO lot (id, session_id, category_id, title, start_price, current_price) "
                + "VALUES (?, ?, 1, '出价测试拍品', 1000.00, 1000.00)", lotId, lotId);
        createdLotIds.add(lotId);
        return lotId;
    }

    /**
     * 登记本测试可能写入的全部业务键（含失败路径残留）：
     * 限流/防重/锁/排行/历史/随机码/号牌七类。UNLINK 对不存在键幂等，
     * 降级路径没建的键无需剔除。
     */
    private void registerKeys(long lotId, long userId) {
        ledger.registerAll(List.of(
                RedisKeyConstants.RATE + "bid:" + userId,
                RedisKeyConstants.BID_DEDUP + lotId + ":" + userId,
                RedisKeyConstants.LOCK + "lot:" + lotId,
                RedisKeyConstants.BID_RANK + lotId,
                RedisKeyConstants.BID_HISTORY + lotId,
                RedisKeyConstants.RANDOM_CODE + lotId,
                RedisKeyConstants.SEMAPHORE_PADDLE + lotId));
    }

    /** 业务码断言助手：BusinessException 必须携带精确码值 */
    private void assertBizCode(int expectedCode, ThrowingCallable action) {
        assertThatThrownBy(action)
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getCode()).isEqualTo(expectedCode));
    }

    /**
     * 【文章 27-16】冒烟全链路：出价成功后回执/DB/Redis 派生数据逐一落位。
     * 防重键 value=首笔金额、TTL≈24h；排行 score=金额；历史头是契约 JSON；
     * 锁键已释放（finally + 共享 Lua 比较删除）。
     */
    @Test
    void smokeBidSucceedsAndWritesAllDerivedData() {
        long lotId = freshLot();
        long userId = lotId;
        registerKeys(lotId, userId);

        BidReceipt receipt = bidService.placeBid(lotId, userId, new BigDecimal("2000.00"), null);

        assertThat(receipt.getBidId()).isPositive();
        assertThat(receipt.getLotId()).isEqualTo(lotId);
        assertThat(receipt.getUserId()).isEqualTo(userId);
        assertThat(receipt.getAmount()).isEqualByComparingTo("2000.00");
        assertThat(receipt.getAt()).isPositive();

        assertThat(lotRepository.findById(lotId)).isPresent();
        assertThat(lotRepository.findById(lotId).orElseThrow().getCurrentPrice())
                .isEqualByComparingTo("2000.00");
        List<BidRecord> records = bidRecordRepository.findByLotId(lotId);
        assertThat(records).hasSize(1);
        assertThat(records.get(0).getId()).isEqualTo(receipt.getBidId());
        assertThat(records.get(0).getAmount()).isEqualByComparingTo("2000.00");

        String dedupKey = RedisKeyConstants.BID_DEDUP + lotId + ":" + userId;
        assertThat(stringRedisTemplate.opsForValue().get(dedupKey))
                .as("防重占位 value=首笔金额（审计线索）").isEqualTo("2000.00");
        Long dedupTtl = stringRedisTemplate.getExpire(dedupKey, TimeUnit.MILLISECONDS);
        assertThat(dedupTtl).isNotNull()
                .isBetween(TimeUnit.HOURS.toMillis(23), TimeUnit.HOURS.toMillis(24));

        assertThat(stringRedisTemplate.opsForZSet()
                .score(RedisKeyConstants.BID_RANK + lotId, String.valueOf(userId)))
                .isEqualTo(2000.0);
        String historyHead = stringRedisTemplate.opsForList()
                .index(RedisKeyConstants.BID_HISTORY + lotId, 0);
        assertThat(historyHead)
                .contains("\"userId\":" + userId)
                .contains("\"amount\":\"2000.00\"")
                .contains("\"at\":");
        assertThat(stringRedisTemplate.hasKey(RedisKeyConstants.LOCK + "lot:" + lotId))
                .as("出价结束锁必须释放").isFalse();
    }

    /**
     * 【文章 27-16】防重闸 4092：同用户同拍品 24h 内只认第一次——
     * 即使第二次金额更高也拒绝（键维度无 amount，任务书裁定）。
     * 占位失败分支不碰别人的键：首笔占位原样保留。
     */
    @Test
    void duplicateBidRejectedWith4092EvenAtHigherAmount() {
        long lotId = freshLot();
        long userId = lotId;
        registerKeys(lotId, userId);
        bidService.placeBid(lotId, userId, new BigDecimal("2000.00"), null);

        assertBizCode(4092, () ->
                bidService.placeBid(lotId, userId, new BigDecimal("3000.00"), null));

        assertThat(stringRedisTemplate.opsForValue()
                .get(RedisKeyConstants.BID_DEDUP + lotId + ":" + userId))
                .as("拒绝分支不删首笔占位").isEqualTo("2000.00");
        assertThat(lotRepository.findById(lotId).orElseThrow().getCurrentPrice())
                .isEqualByComparingTo("2000.00");
        assertThat(bidRecordRepository.findByLotId(lotId)).hasSize(1);
    }

    /**
     * 【文章 27-16】低价闸 4002 + 失败补偿：出价不高于当前价被拒，
     * 防重占位必须被补偿删除——否则用户被一次失败误锁 24h。
     * 补偿后立即以合法金额重试必须成功（补偿价值的行为级实证）。
     */
    @Test
    void lowerBidRejected4002AndDedupCompensatedForRetry() {
        long lotId = freshLot();
        long userId = lotId;
        registerKeys(lotId, userId);

        assertBizCode(4002, () ->
                bidService.placeBid(lotId, userId, new BigDecimal("500.00"), null));
        assertThat(stringRedisTemplate.hasKey(RedisKeyConstants.BID_DEDUP + lotId + ":" + userId))
                .as("失败补偿：占位键必须删除").isFalse();

        BidReceipt retry = bidService.placeBid(lotId, userId, new BigDecimal("2000.00"), null);
        assertThat(retry.getBidId()).isPositive();
    }

    /**
     * 【文章 27-16】存在性闸 4001：不存在的拍品 id 直接拒绝，
     * 不消耗号牌/不占防重键（限流计数已耗是设计内——限流在最前代价最小）。
     */
    @Test
    void missingLotRejected4001() {
        long userId = nextId();
        ledger.register(RedisKeyConstants.RATE + "bid:" + userId);

        assertBizCode(4001, () ->
                bidService.placeBid(999_999_999L, userId, new BigDecimal("2000.00"), null));
    }

    /**
     * 【文章 27-16】参数前置校验 400：null/零/负金额在任何 Redis/DB 操作
     * 之前拒绝——限流键都不创建（校验先于限流的编排顺序实证）。
     */
    @Test
    void invalidAmountRejected400BeforeAnyRedisWrite() {
        long lotId = freshLot();
        long userId = lotId;
        registerKeys(lotId, userId);

        assertBizCode(400, () -> bidService.placeBid(lotId, userId, null, null));
        assertBizCode(400, () -> bidService.placeBid(lotId, userId, BigDecimal.ZERO, null));
        assertBizCode(400, () -> bidService.placeBid(lotId, userId, new BigDecimal("-5"), null));

        assertThat(stringRedisTemplate.hasKey(RedisKeyConstants.RATE + "bid:" + userId))
                .as("非法金额不进限流：计数键绝不创建").isFalse();
    }

    /**
     * 【文章 27-16】随机码降级路径：RANDOM_CODE 键不存在（预热未跑）→
     * 跳过校验放行，携带任意码也成功（契约裁定，冒烟依赖此降级）。
     */
    @Test
    void randomCodeDegradedWhenKeyMissing() {
        long lotId = freshLot();
        long userId = lotId;
        registerKeys(lotId, userId);

        BidReceipt receipt = bidService.placeBid(lotId, userId, new BigDecimal("2000.00"), "any-code");
        assertThat(receipt.getBidId()).isPositive();
    }

    /**
     * 【文章 27-16】随机码严格路径：键存在时错码/缺码都 4031 且补偿删占位，
     * 正确码放行。防遍历短码是凭证——拿不到码就出不了价。
     */
    @Test
    void randomCodeStrictWhenKeyPresent() {
        long lotId = freshLot();
        long userId = lotId;
        registerKeys(lotId, userId);
        stringRedisTemplate.opsForValue().set(
                RedisKeyConstants.RANDOM_CODE + lotId, "GV900001", Duration.ofMinutes(5));

        assertBizCode(4031, () ->
                bidService.placeBid(lotId, userId, new BigDecimal("2000.00"), "wrong-code"));
        assertThat(stringRedisTemplate.hasKey(RedisKeyConstants.BID_DEDUP + lotId + ":" + userId))
                .as("4031 失败同样补偿删占位").isFalse();
        assertBizCode(4031, () ->
                bidService.placeBid(lotId, userId, new BigDecimal("2000.00"), null));

        BidReceipt receipt = bidService.placeBid(lotId, userId, new BigDecimal("2000.00"), "GV900001");
        assertThat(receipt.getBidId()).isPositive();
    }

    /**
     * 【文章 27-16】限流闸 4290：预灌满 10 次/10s 额度后出价被拒。
     * 被限流的请求不占防重键/不落流水（限流在最前，代价最小）。
     */
    @Test
    void rateLimitExhaustedRejected4290() {
        long lotId = freshLot();
        long userId = lotId;
        registerKeys(lotId, userId);
        String rateKey = RedisKeyConstants.RATE + "bid:" + userId;
        for (int i = 0; i < 10; i++) {
            assertThat(fixedWindowRateLimiter.tryAcquire(rateKey, 10, Duration.ofSeconds(10))).isTrue();
        }

        assertBizCode(4290, () ->
                bidService.placeBid(lotId, userId, new BigDecimal("2000.00"), null));

        assertThat(stringRedisTemplate.hasKey(RedisKeyConstants.BID_DEDUP + lotId + ":" + userId))
                .as("限流拒绝不占防重键").isFalse();
        assertThat(bidRecordRepository.findByLotId(lotId)).isEmpty();
    }

    /**
     * 【文章 27-16】号牌闸 4091：初始化 1 许可并被占住，出价 REJECTED→4091。
     * 拒绝发生在防重占位之前——不占防重键；事后归还许可余量恢复。
     */
    @Test
    void paddleExhaustedRejected4091() {
        long lotId = freshLot();
        long userId = lotId;
        registerKeys(lotId, userId);
        assertThat(paddleSemaphoreService.initPermits(lotId, 1)).isTrue();
        assertThat(paddleSemaphoreService.tryAcquire(lotId))
                .isEqualTo(PaddleSemaphoreService.AcquireResult.ACQUIRED);

        assertBizCode(4091, () ->
                bidService.placeBid(lotId, userId, new BigDecimal("2000.00"), null));

        assertThat(stringRedisTemplate.hasKey(RedisKeyConstants.BID_DEDUP + lotId + ":" + userId))
                .as("号牌拒绝在占位之前：防重键不创建").isFalse();
        paddleSemaphoreService.release(lotId);
        assertThat(paddleSemaphoreService.availablePermits(lotId)).isEqualTo(1);
    }

    /**
     * 【文章 27-16】抢锁失败 4093：锁被他人预占，退避自旋 5 次耗尽快速失败。
     * 防重占位已发生→必须补偿删除；他人锁原样保留（绝不删别人的锁）。
     */
    @Test
    void lockHeldByOtherRejected4093AndDedupCompensated() {
        long lotId = freshLot();
        long userId = lotId;
        registerKeys(lotId, userId);
        String lockKey = RedisKeyConstants.LOCK + "lot:" + lotId;
        String owner = simpleRedisLock.tryLock(lockKey, Duration.ofSeconds(10));
        assertThat(owner).isNotNull();

        assertBizCode(4093, () ->
                bidService.placeBid(lotId, userId, new BigDecimal("2000.00"), null));

        assertThat(stringRedisTemplate.hasKey(RedisKeyConstants.BID_DEDUP + lotId + ":" + userId))
                .as("抢锁失败补偿删占位").isFalse();
        assertThat(stringRedisTemplate.opsForValue().get(lockKey))
                .as("他人的锁原样保留").isEqualTo(owner);
        assertThat(simpleRedisLock.unlock(lockKey, owner)).isTrue();
    }

    /**
     * 【文章 27-16】advanceRank 三态直触（包级可见的设计意图）：
     * 新成员入榜 true→低分 false→等分 false（GT 语义严格大于）→
     * 高分 true→另一成员入榜 true。主链路防重键挡住同用户二次出价，
     * 低分/等分分支只能由测试直接触达。
     */
    @Test
    void advanceRankOnlyMovesUp() {
        long lotId = freshLot();
        long userId = lotId;
        registerKeys(lotId, userId);
        String rankKey = RedisKeyConstants.BID_RANK + lotId;

        assertThat(bidService.advanceRank(lotId, userId, new BigDecimal("2000.00"))).isTrue();
        assertThat(bidService.advanceRank(lotId, userId, new BigDecimal("1500.00"))).isFalse();
        assertThat(stringRedisTemplate.opsForZSet().score(rankKey, String.valueOf(userId)))
                .as("低分绝不拉低排行").isEqualTo(2000.0);
        assertThat(bidService.advanceRank(lotId, userId, new BigDecimal("2000.00")))
                .as("等分也拒绝（严格大于才更新）").isFalse();
        assertThat(bidService.advanceRank(lotId, userId, new BigDecimal("3000.00"))).isTrue();
        assertThat(stringRedisTemplate.opsForZSet().score(rankKey, String.valueOf(userId)))
                .isEqualTo(3000.0);
        assertThat(bidService.advanceRank(lotId, userId + 1, new BigDecimal("2500.00"))).isTrue();
        assertThat(stringRedisTemplate.opsForZSet().zCard(rankKey)).isEqualTo(2L);
    }

    /**
     * 【文章 27-16】并发串行化无丢失更新：8 线程不同用户不同金额同拍品出价。
     * 锁把读-比-写串行化：低价者可能 4002（预期业务拒绝）。
     * ★云延迟判定（云 8.2.13 首跑终价 2800→2600，生产审查确认无竞态）：
     * 生产是锁内重读→compareTo→DB 提交→派生，finally Lua 放锁，
     * 临界区正确；云 RTT≈40ms 下单次出价临界区≈8 次往返（数百 ms），
     * 8 线程串行化后排队靠后者退避自旋 5 次（≈1s）耗尽→4093 合法
     * 快速失败（锁契约就是"不无限等待"，4093 走防重补偿无残留）。
     * 旧断言钉死终价 2800 隐含"最高价必抢到锁"——只在本地亚毫秒
     * RTT 下成立。不变量改为不依赖调度形态：终价=成功出价中的
     * 最高金额，流水数=排行数=历史数=成功数——若锁失效（丢失
     * 更新），低价会覆盖高价，终价必低于成功最高价，四者同时
     * 相等即无丢失更新的完整证明。
     */
    @Test
    void concurrentBidsSerializeWithoutLostUpdate() throws Exception {
        long lotId = freshLot();
        int n = 8;
        long[] userIds = new long[n];
        BigDecimal[] amounts = new BigDecimal[n];
        for (int i = 0; i < n; i++) {
            userIds[i] = lotId + 1 + i;
            amounts[i] = new BigDecimal(2000 + (i + 1) * 100 + ".00");
            registerKeys(lotId, userIds[i]);
        }
        CyclicBarrier barrier = new CyclicBarrier(n);
        // 记录每笔成功出价的金额：终价必须等于其中最大值（无丢失更新）
        List<BigDecimal> succeededAmounts = Collections.synchronizedList(new ArrayList<>());
        List<Throwable> unexpected = Collections.synchronizedList(new ArrayList<>());

        Runnable bidder = () -> {
            int idx = Integer.parseInt(Thread.currentThread().getName().substring("bidder-".length()));
            try {
                barrier.await(5, TimeUnit.SECONDS);
                bidService.placeBid(lotId, userIds[idx], amounts[idx], null);
                succeededAmounts.add(amounts[idx]);
            } catch (BusinessException biz) {
                // 只容忍两类合法业务拒绝：4002 低价（锁内已有更高价提交）、
                // 4093 抢锁失败（云延迟下排队靠后者退避耗尽快速失败，
                // 防重已补偿）。其余业务码（4290/4091/4092…）在本场景
                // 都是意外失败，必须暴露而非吞掉（旧测试全吞掩盖过问题）
                if (biz.getCode() != 4002 && biz.getCode() != 4093) {
                    unexpected.add(biz);
                }
            } catch (Throwable t) {
                unexpected.add(t);
            }
        };
        Thread[] threads = new Thread[n];
        for (int i = 0; i < n; i++) {
            threads[i] = new Thread(bidder, "bidder-" + i);
            threads[i].start();
        }
        for (Thread thread : threads) {
            thread.join(20_000);
        }

        assertThat(unexpected).as("除 4002/4093 业务拒绝外不得有任何异常").isEmpty();
        assertThat(succeededAmounts).as("至少一线程必须出价成功").isNotEmpty();
        BigDecimal highestSucceeded = succeededAmounts.stream()
                .max(BigDecimal::compareTo).orElseThrow();
        assertThat(lotRepository.findById(lotId).orElseThrow().getCurrentPrice())
                .as("最终价必须等于成功出价中的最高金额（无丢失更新）")
                .isEqualByComparingTo(highestSucceeded);
        assertThat(bidRecordRepository.findByLotId(lotId)).hasSize(succeededAmounts.size());
        assertThat(stringRedisTemplate.opsForZSet().zCard(RedisKeyConstants.BID_RANK + lotId))
                .isEqualTo((long) succeededAmounts.size());
        assertThat(stringRedisTemplate.opsForList().size(RedisKeyConstants.BID_HISTORY + lotId))
                .isEqualTo((long) succeededAmounts.size());
    }

    /**
     * 【文章 27-16】Pub/Sub 广播：真实订阅容器收到出价 JSON（契约形状）。
     * addMessageListener 异步建订阅，睡 500ms 等订阅生效再出价防丢帧；
     * finally 停容器销毁资源。fire-and-forget 语义下本测试验证"在线订阅者
     * 必收到"，离线丢帧是语义内行为不在此断言。
     */
    @Test
    void pubsubBroadcastCarriesBidJson() throws Exception {
        long lotId = freshLot();
        long userId = lotId;
        registerKeys(lotId, userId);
        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(redisConnectionFactory);
        container.afterPropertiesSet();
        container.start();
        try {
            CountDownLatch received = new CountDownLatch(1);
            AtomicReference<String> payload = new AtomicReference<>();
            container.addMessageListener((message, pattern) -> {
                payload.set(new String(message.getBody(), StandardCharsets.UTF_8));
                received.countDown();
            }, new ChannelTopic(RedisKeyConstants.PUBSUB_BID));
            Thread.sleep(500);

            bidService.placeBid(lotId, userId, new BigDecimal("2000.00"), null);

            assertThat(received.await(5, TimeUnit.SECONDS))
                    .as("在线订阅者必须收到广播").isTrue();
            assertThat(payload.get())
                    .contains("\"lotId\":" + lotId)
                    .contains("\"userId\":" + userId)
                    .contains("\"amount\":\"2000.00\"")
                    .contains("\"at\":");
        } finally {
            container.stop();
            container.destroy();
        }
    }

    /**
     * 【文章 27-16】原生 ZADD GT 对照（leader 批准的双路线采证）：
     * 同一"只升不降"语义，Lua 等价路线与 ≥6.2 原生 GT 选项结果严格一致。
     * 本地内嵌 5.0.14 无 GT 选项自动 skip；云端 8.2.13 正常执行采证。
     *
     * <p>语法点：ZAddArgs.empty().gt()（gt 是实例方法非静态工厂）；
     * ZADD 不带 CH 时返回值只计"新增成员数"——更新已有成员分数返回 0，
     * 故高分推进断言必须读 zScore 而非返回值（返回 false 不代表没更新）。
     */
    @Test
    @RequiresRedisVersion("6.2")
    void nativeZaddGtEquivalentToLuaRoute() {
        long lotId = freshLot();
        long userId = lotId;
        registerKeys(lotId, userId);
        String nativeKey = CLEANUP.keyPrefix() + "rank:native-gt";
        byte[] keyBytes = nativeKey.getBytes(StandardCharsets.UTF_8);
        byte[] memberBytes = String.valueOf(userId).getBytes(StandardCharsets.UTF_8);

        // Lua 路线：入榜→低分拒→高分升
        assertThat(bidService.advanceRank(lotId, userId, new BigDecimal("2000.00"))).isTrue();
        assertThat(bidService.advanceRank(lotId, userId, new BigDecimal("1500.00"))).isFalse();
        assertThat(bidService.advanceRank(lotId, userId, new BigDecimal("3000.00"))).isTrue();
        assertThat(stringRedisTemplate.opsForZSet()
                .score(RedisKeyConstants.BID_RANK + lotId, String.valueOf(userId)))
                .isEqualTo(3000.0);

        // 原生 GT 路线：同序列同结果
        Boolean added = stringRedisTemplate.execute((RedisCallback<Boolean>) connection ->
                connection.zSetCommands().zAdd(keyBytes, 2000.0, memberBytes, ZAddArgs.empty().gt()));
        assertThat(added).as("member 不存在时 GT 也新增").isTrue();
        Boolean lowered = stringRedisTemplate.execute((RedisCallback<Boolean>) connection ->
                connection.zSetCommands().zAdd(keyBytes, 1500.0, memberBytes, ZAddArgs.empty().gt()));
        assertThat(lowered).as("低分被 GT 拒绝").isFalse();
        Double scoreAfterLow = stringRedisTemplate.execute((RedisCallback<Double>) connection ->
                connection.zSetCommands().zScore(keyBytes, memberBytes));
        assertThat(scoreAfterLow).isEqualTo(2000.0);
        stringRedisTemplate.execute((RedisCallback<Boolean>) connection ->
                connection.zSetCommands().zAdd(keyBytes, 3000.0, memberBytes, ZAddArgs.empty().gt()));
        Double scoreAfterHigh = stringRedisTemplate.execute((RedisCallback<Double>) connection ->
                connection.zSetCommands().zScore(keyBytes, memberBytes));
        assertThat(scoreAfterHigh).as("高分推进（ZADD 无 CH 返回 0，须读分数断言）").isEqualTo(3000.0);
    }

    /**
     * 【文章 27-16】类级清场：先 DELETE 本类创建的 DB 行（流水→拍品顺序），
     * 再 UNLINK 登记清单全部业务键，最后 SCAN 前缀键（原生 GT 对照键）。
     * 绝不 FLUSH/KEYS，绝不触碰种子数据。
     */
    @AfterAll
    void cleanup() {
        for (Long lotId : createdLotIds) {
            jdbc.update("DELETE FROM bid_record WHERE lot_id = ?", lotId);
            jdbc.update("DELETE FROM lot WHERE id = ?", lotId);
        }
        ledger.unlinkRegistered();
        CLEANUP.cleanup();
    }
}