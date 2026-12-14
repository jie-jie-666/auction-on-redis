package com.example.gavel.auction;

import com.example.gavel.common.BusinessException;
import com.example.gavel.entity.AuctionSession;
import com.example.gavel.entity.BidRecord;
import com.example.gavel.entity.DealOrder;
import com.example.gavel.entity.Lot;
import com.example.gavel.repository.AuctionSessionRepository;
import com.example.gavel.repository.BidRecordRepository;
import com.example.gavel.repository.DealOrderRepository;
import com.example.gavel.repository.LotRepository;
import com.example.gavel.scenario.IdService;
import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.TestKeyCleanup;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 【文章 27-16】【复杂】HammerFallService 镜像测试：事务落槌全分支 + 三处 Redis 产出。
 *
 * <p>验证什么：
 * <ol>
 *   <li>DEAL 正路径：最高出价者竞得（同额先出价者优先）→ 订单落库
 *       （status 走 DB 默认 UNPAID、orderNo="GV"+号段、payDeadline≈now+30min）
 *       → XADD 成交事件（fields 全字符串）→ ZADD 支付倒计时
 *       （member=ORDER_CLOSE JSON、score=payDeadline epochMillis）
 *       → 锁用完即释放；</li>
 *   <li>PASSED 流拍：无出价只置 PASSED，不建单不发事件不投延时；</li>
 *   <li>SKIPPED 幂等：已 DEAL/PASSED 拍品重复落槌不重复建单；</li>
 *   <li>404 拍品不存在 / 409 锁被占（另一线程持锁，tryLock 3s 快速失败）；</li>
 *   <li>整场落槌：逐件独立落槌计数成交、场次置 ENDED；
 *       SESSION_END 重复消费幂等空跑（第二遍 0 成交、订单数不变）；</li>
 *   <li>★int 必查异常分支（Mockito 单测）：updateStatus 回 0 必须抛
 *       BusinessException 且不建单——静默忽略等于状态机空转。</li>
 * </ol>
 *
 * <p>装配手法：集成路径手动 new 全参构造器，三前缀挂 TEST_PREFIX
 * 命名空间（生产 Bean 写冻结生产键，测试绝不能碰）；仓储/IdService/
 * Redisson 全用容器真实 Bean（H2 真插真查、锁真抢真放）。
 * selfProvider 返回被测实例自身——手动实例无 AOP 代理，
 * @Transactional 注解本就不生效（事务回滚语义由 Spring 框架保证，
 * 业务分支与键产出是本测试的验证对象）；"经代理调事务方法"的
 * 装配正确性由生产构造器 + 容器启动覆盖。异常分支用 Mockito mock
 * 仓储精确制造 updateStatus=0 / findById 空（真库造不出这些形态）。
 *
 * <p>隔离纪律：每测试独立子前缀（stream/delay/lock 三键空间）；
 * H2 共享库跨测试类存活——拍品/场次/出价全用本测试新插行，
 * 出价 userId 各测试专属（991/992/993/994），订单数断言按
 * findByUserId 定向查不碰他测试数据；orderNo 唯一性由测试前缀
 * 号段键独立发号保证（GV1 起，与生产号段互不相干）。
 * ★DB 行必须 @AfterAll 清场：共享命名内存库（DB_CLOSE_DELAY=-1）
 * 叠加 Spring 上下文缓存复用，schema.sql 不会重跑——本类残留的
 * 场次/拍品/出价/订单会永久留在库里，污染后续复用同一上下文的
 * 测试类的种子行数断言（实测：WarmupServiceTest 期望 2 场次读到 8）。
 * PER_CLASS 生命周期让非静态 @AfterAll 访问实例字段（同 BidServiceTest）。
 *
 * <p>【复杂】复杂点：①事务落槌三产出原子事实——DEAL 正路径订单落库
 * （status 走 DB 默认 UNPAID、orderNo="GV"+号段、payDeadline∈(29,31)min）
 * + XADD 成交事件（fields 全字符串 amount.toPlainString 防科学计数法）
 * + ZADD 支付倒计时（member=ORDER_CLOSE JSON、score=payDeadline
 * epochMillis）+ 锁 finally 释放键不存在，四件事"一个原子事实"；
 * ②selfProvider 无 AOP 装配——手动 new 全参构造器无代理，@Transactional
 * 本就不生效（事务回滚语义由 Spring 框架保证，业务分支与键产出是验证
 * 对象）；★ObjectProvider 在 Spring 6.2 非函数接口（getObject 有默认实现
 * 抛异常另继承 Iterable）lambda 编译不过必须匿名类；nullSelfProvider
 * 返回 null 钉死"若误调必 NPE 暴露"；③409 跨线程锁竞争——★竞争者
 * 必须另一线程（Redisson 可重入同线程再抢直接成功永远撞不出 409），
 * 主线程 tryLock(0,30s) 显式 leaseTime 不启看门狗，独立线程 tryLock 等满
 * 3s→409，耗时≥2500ms 钉死真等了等待窗口；④int 必查 Mockito 单测——
 * updateStatus 回 0 必须抛 500 且 insert never（真库造不出此形态，静默
 * 忽略="半成交态"事故）；⑤号段键预置 nanoTime 大基数——各测试独立
 * 从 1 起会发同一个 GV1，H2 共享库 order_no UNIQUE 必撞（实测抓出）；
 * ⑥H2 按 FK 序清场——bid_record/deal_order 按登记 lotId 先删→lot→
 * auction_session（种子 2 场次/8 拍品分毫不动）。读者需注意：整场落槌
 * 刻意不包大事务（一件失败不回滚其他件）；SESSION_END 重放幂等
 * （updateStatus 同值更新仍回 1，int 必查不误抛）。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：HammerFallService 事务落槌全分支（DEAL 正路径/
 *       PASSED 流拍/SKIPPED 幂等/404 不存在/409 锁被占/整场落槌/
 *       SESSION_END 重放/int 必查异常分支）+ 三处 Redis 产出（XADD
 *       成交事件 fields 全字符串、ZADD 支付倒计时 member=ORDER_CLOSE
 *       JSON score=payDeadline epochMillis、锁 finally 释放键不存在）。
 *       对应拍卖业务"落槌瞬间成交/建单/发事件/投倒计时一个原子事实"
 *       与 Redis Stream/ZSet/分布式锁特性。</li>
 *   <li><b>②怎么测</b>：真实 Redis + H2 真仓储 + 真 Redisson 锁；集成
 *       路径手动 new 全参构造器，三前缀挂 TEST_PREFIX 命名空间（生产
 *       Bean 写冻结生产键，测试绝不能碰）；selfProvider 返回被测实例
 *       自身（无 AOP 代理），异常分支用 Mockito mock 仓储精确制造
 *       updateStatus=0/findById 空；409 用独立线程锁竞争（主线程
 *       tryLock(0,30s) 持锁，竞争者线程 tryLock 等满 3s）；号段键预置
 *       System.nanoTime 大基数 + INCRBY 1000；@AfterAll 按登记主键 FK 序
 *       DELETE（bid_record/deal_order→lot→auction_session），PER_CLASS
 *       让非静态 @AfterAll 访问实例字段。超时预算继承基类 30s。</li>
 *   <li><b>③为什么可以这样测</b>：手动实例无 AOP 是装配事实——事务
 *       回滚语义归 Spring 框架（生产构造器+容器启动覆盖"经代理调事务
 *       方法"装配正确性），业务分支与键产出归本测试，分工清晰不越界；
 *       跨线程竞争是 Redisson 可重入语义的必然要求（同线程再抢直接
 *       成功永远撞不出 409）；int 必查用 mock 精确制造真库造不出的形态
 *       （updateStatus 回 0），静默忽略等于状态机空转（"半成交态"事故）；
 *       nanoTime 号段基数让每测试订单号天然错开（H2 共享库 order_no
 *       UNIQUE，实测抓出 GV1 撞号）；H2 清场是共享库纪律（DB_CLOSE_DELAY=-1
 *       +上下文缓存复用不重跑 schema.sql，残留行永久污染后续种子行数
 *       断言，WarmupServiceTest 实测见证）；payDeadline∈(29,31)min 窗口
 *       吸收执行耗时非精确计时；整场落槌刻意不包大事务（一件失败不
 *       回滚其他件）是业务设计非缺陷。</li>
 * </ul>
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class HammerFallServiceTest extends AbstractEmbeddedRedisTest {

    /** 本类专属清场器 */
    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    /** 拍品仓储：容器真实 Bean（状态门禁/单列更新对真库验证） */
    private final LotRepository lots;

    /** 出价流水仓储：findTopByLotId 最高价裁决 */
    private final BidRecordRepository bids;

    /** 订单仓储：insert 返回主键 + 落库回查 */
    private final DealOrderRepository orders;

    /** 场次仓储：整场落槌清单 + 终态推进 */
    private final AuctionSessionRepository sessions;

    /** 字符串模板：Stream/延时键终态直读断言 */
    private final StringRedisTemplate redis;

    /** Redisson 客户端：落槌互斥锁（真抢真放） */
    private final RedissonClient redisson;

    /** JDBC 模板：@AfterAll 按登记主键 DELETE 本类 DB 行（仓储无删除方法，冻结签名不动） */
    private final JdbcTemplate jdbc;

    /** 本类创建的场次主键：@AfterAll 逐个 DELETE 恢复冻结种子态（2 场次） */
    private final List<Long> createdSessionIds = new ArrayList<>();

    /** 本类创建的拍品主键：@AfterAll 据此定向删流水/订单/拍品（种子 8 件绝不触碰） */
    private final List<Long> createdLotIds = new ArrayList<>();

    /** 【文章 27-16】构造器注入（测试构造器必须显式 @Autowired） */
    @Autowired
    HammerFallServiceTest(LotRepository lots, BidRecordRepository bids,
                          DealOrderRepository orders, AuctionSessionRepository sessions,
                          StringRedisTemplate redis, RedissonClient redisson,
                          JdbcTemplate jdbc) {
        this.lots = lots;
        this.bids = bids;
        this.orders = orders;
        this.sessions = sessions;
        this.redis = redis;
        this.redisson = redisson;
        this.jdbc = jdbc;
    }

    /** 每测试独立服务实例：三前缀挂本测试子命名空间，键空间互不相干 */
    private HammerFallService serviceFor(String testName) {
        String base = CLEANUP.keyPrefix() + testName + ":";
        // ★号段键预置纳秒级大基数：各测试号段独立从 1 起会发同一个
        // GV1，H2 共享库跨测试类存活，order_no UNIQUE 必撞（实测抓出）。
        // nanoTime 基数让每测试订单号天然错开；INCRBY 1000 后段内
        // 发号 = base+1 起，订单号 "GV"+16 位数字仍短于 VARCHAR(32)。
        redis.opsForValue().set(base + "segment:order", String.valueOf(System.nanoTime()));
        IdService idService = new IdService(redis, redisson, base + "segment:");
        HammerFallService[] holder = new HammerFallService[1];
        // selfProvider 返回被测实例自身（手动实例无代理，见类头装配说明）。
        // ★ObjectProvider 在 Spring 6.2 不是函数接口（getObject 有默认
        // 实现抛异常，另继承 Iterable）——lambda 编译不过，必须匿名类。
        ObjectProvider<HammerFallService> selfProvider = new ObjectProvider<>() {
            @Override
            public HammerFallService getObject() {
                return holder[0];
            }
        };
        holder[0] = new HammerFallService(lots, bids, orders, sessions, idService,
                redis, redisson, selfProvider,
                base + "stream", base + "delay:", base + "lock:");
        return holder[0];
    }

    /** 插一个测试场次（status 走 DB 默认 SCHEDULED）；主键登记供 @AfterAll 清场 */
    private long insertSession(String title) {
        AuctionSession session = new AuctionSession();
        session.setTitle(title);
        session.setStartTime(LocalDateTime.now().plusDays(1));
        session.setEndTime(LocalDateTime.now().plusDays(1).plusHours(2));
        long id = sessions.insert(session);
        createdSessionIds.add(id);
        return id;
    }

    /** 插一件测试拍品（insert 不含 status 列，DB 默认 ON_VIEW，再按需推进） */
    private long insertLot(long sessionId, String title, String status) {
        Lot lot = new Lot();
        lot.setSessionId(sessionId);
        lot.setCategoryId(1L);
        lot.setTitle(title);
        lot.setDescription("落槌测试拍品");
        lot.setStartPrice(new BigDecimal("1000.00"));
        lot.setCurrentPrice(new BigDecimal("1000.00"));
        lot.setRandomCode("HF" + System.nanoTime());
        long lotId = lots.insert(lot);
        createdLotIds.add(lotId);
        if (!"ON_VIEW".equals(status)) {
            assertThat(lots.updateStatus(lotId, status)).isEqualTo(1);
        }
        return lotId;
    }

    /** 插一条出价流水（只增不改，金额 BigDecimal 精确） */
    private void insertBid(long lotId, long userId, String amount) {
        BidRecord record = new BidRecord();
        record.setLotId(lotId);
        record.setUserId(userId);
        record.setAmount(new BigDecimal(amount));
        bids.insert(record);
    }

    /**
     * Mockito 单测用的空 selfProvider：被测路径（hammerLotInTransaction/
     * hammerFall）不经 self 代理，getObject 不会被调；匿名类而非 lambda
     * （ObjectProvider 非函数接口）。返回 null 钉死"若误调必 NPE 暴露"。
     */
    private static ObjectProvider<HammerFallService> nullSelfProvider() {
        return new ObjectProvider<>() {
            @Override
            public HammerFallService getObject() {
                return null;
            }
        };
    }

    /**
     * 【文章 27-16】DEAL 正路径：订单 + Stream 事件 + 延时倒计时三产出齐全。
     * 业务：两条出价（9000 与 9500），最高价 9500 竞得——落槌瞬间
     * "置 DEAL、建单、发事件、投倒计时"一个原子事实。
     * 语法点：findTopByLotId ORDER BY amount DESC, id ASC LIMIT 1；
     * XADD fields 全字符串（amount.toPlainString 防科学计数法）；
     * ZADD score=payDeadline epochMillis（atZone(systemDefault) 统一时区）；
     * 锁 finally 释放——落槌完成后锁键必须不存在（否则后续落槌全 409）。
     */
    @Test
    void dealtLotCreatesOrderStreamEventAndDelayTask() {
        HammerFallService service = serviceFor("deal");
        long sessionId = insertSession("成交测试场");
        long lotId = insertLot(sessionId, "成交拍品", "BIDDING");
        insertBid(lotId, 991L, "9000.00");
        insertBid(lotId, 991L, "9500.00");

        HammerResult result = service.hammerLot(lotId);

        assertThat(result.getOutcome()).isEqualTo("DEAL");
        assertThat(result.getLotId()).isEqualTo(lotId);
        assertThat(result.getUserId()).isEqualTo(991L);
        assertThat(result.getAmount()).isEqualByComparingTo("9500.00");
        assertThat(result.getOrderNo()).startsWith("GV");

        // 拍品置 DEAL + 订单落库（status 走 DB 默认 UNPAID，冻结契约）
        assertThat(lots.findById(lotId).orElseThrow().getStatus()).isEqualTo("DEAL");
        DealOrder order = orders.findById(result.getOrderId()).orElseThrow();
        assertThat(order.getOrderNo()).isEqualTo(result.getOrderNo());
        assertThat(order.getLotId()).isEqualTo(lotId);
        assertThat(order.getUserId()).isEqualTo(991L);
        assertThat(order.getAmount()).isEqualByComparingTo("9500.00");
        assertThat(order.getStatus()).isEqualTo("UNPAID");
        assertThat(order.getPayDeadline())
                .isAfter(LocalDateTime.now().plusMinutes(29))
                .isBefore(LocalDateTime.now().plusMinutes(31));

        // Stream 成交事件：fields 全字符串，与订单事实一致
        String streamKey = CLEANUP.keyPrefix() + "deal:stream";
        // ★opsForStream().range 泛型固定 <String,Object,Object>（hashKey/
        // value 序列化器口径，泛型不变必须精确接收）；String 模板反序列化
        // 运行时键值全是 String，getValue 的 Map.equals 按内容比较，
        // 与全字符串期望 Map 直接 isEqualTo 成立。
        List<MapRecord<String, Object, Object>> records =
                redis.opsForStream().range(streamKey, Range.unbounded());
        assertThat(records).hasSize(1);
        Map<String, String> expected = new LinkedHashMap<>();
        expected.put("orderNo", order.getOrderNo());
        expected.put("lotId", String.valueOf(lotId));
        expected.put("userId", "991");
        expected.put("amount", "9500.00");
        assertThat(records.get(0).getValue()).isEqualTo(expected);

        // 延时倒计时：member=ORDER_CLOSE JSON（orderId 数值字面量），
        // score=payDeadline epochMillis（与订单 payDeadline 同一时刻）
        String delayKey = CLEANUP.keyPrefix() + "deal:delay:order";
        String expectedPayload = String.format(
                "{\"type\":\"ORDER_CLOSE\",\"orderId\":%d,\"orderNo\":\"%s\"}",
                result.getOrderId(), order.getOrderNo());
        Set<String> members = redis.opsForZSet().rangeByScore(delayKey, 0, Double.MAX_VALUE);
        assertThat(members).containsExactly(expectedPayload);
        long expectedDue = order.getPayDeadline().atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
        assertThat(redis.opsForZSet().score(delayKey, expectedPayload)).isEqualTo((double) expectedDue);

        // 锁用完即释放：落槌完成后锁键不存在
        assertThat(redis.hasKey(CLEANUP.keyPrefix() + "deal:lock:lot:" + lotId)).isFalse();
    }

    /**
     * 【文章 27-16】PASSED 流拍：无出价只置状态，三产出全无。
     * 业务：无人出价的拍品流拍——不建单（没有竞得人）、不发成交
     * 事件（下游结算无单可结）、不投支付倒计时（没有待付订单）。
     * 语法点：findTopByLotId Optional 空是正常分支（不是异常）；
     * updateStatus("PASSED") int 必查；Stream/延时键根本不该被创建。
     */
    @Test
    void noBidLotPassesWithoutOrderOrEvents() {
        HammerFallService service = serviceFor("passed");
        long sessionId = insertSession("流拍测试场");
        long lotId = insertLot(sessionId, "流拍拍品", "BIDDING");

        HammerResult result = service.hammerLot(lotId);

        assertThat(result.getOutcome()).isEqualTo("PASSED");
        assertThat(result.getOrderId()).isNull();
        assertThat(result.getOrderNo()).isNull();
        assertThat(lots.findById(lotId).orElseThrow().getStatus()).isEqualTo("PASSED");
        assertThat(redis.hasKey(CLEANUP.keyPrefix() + "passed:stream")).isFalse();
        assertThat(redis.hasKey(CLEANUP.keyPrefix() + "passed:delay:order")).isFalse();
    }

    /**
     * 【文章 27-16】SKIPPED 幂等：已终态拍品重复落槌不重复建单。
     * 业务：延时消息重投/人工误触发对已 DEAL 拍品再落槌——
     * 状态门禁第二道闸拦截，返回 SKIPPED，订单数不变。
     * 手法：先正常落槌一次（DEAL），再落第二次断言 SKIPPED；
     * findByUserId(992) 订单数恒 1（重复建单会涨到 2）。
     */
    @Test
    void alreadyTerminalLotIsSkippedIdempotently() {
        HammerFallService service = serviceFor("skip");
        long sessionId = insertSession("幂等测试场");
        long lotId = insertLot(sessionId, "幂等拍品", "BIDDING");
        insertBid(lotId, 992L, "8000.00");

        assertThat(service.hammerLot(lotId).getOutcome()).isEqualTo("DEAL");
        HammerResult second = service.hammerLot(lotId);

        assertThat(second.getOutcome()).isEqualTo("SKIPPED");
        assertThat(second.getOrderId()).isNull();
        assertThat(orders.findByUserId(992L)).hasSize(1);
        // 事件也只有一条（SKIPPED 分支不产出）
        assertThat(redis.opsForStream().size(CLEANUP.keyPrefix() + "skip:stream")).isEqualTo(1L);
    }

    /**
     * 【文章 27-16】404：拍品不存在显式翻译，不 NPE。
     * 业务：落槌消息里的 lotId 指向已删除拍品——Optional 空是
     * 正常分支，翻译成 BusinessException(404) 暴露给调用方。
     */
    @Test
    void missingLotThrows404() {
        HammerFallService service = serviceFor("missing");
        BusinessException ex = catchThrowableOfType(
                () -> service.hammerLot(999999999L), BusinessException.class);
        assertThat(ex).isNotNull();
        assertThat(ex.getCode()).isEqualTo(404);
        assertThat(ex.getMessage()).contains("拍品不存在");
    }

    /**
     * 【文章 27-16】409：锁被占时快速失败不排队。
     * 业务：定时任务与人工触发同时落槌同一拍品——后到者 3s 内
     * 抢不到锁抛 409（让用户稍后重试），而不是阻塞排队拖垮线程。
     * 手法：主线程真抢锁（leaseTime=30s 显式给定不启用看门狗），
     * ★竞争者必须是另一线程——Redisson 锁可重入，同线程再抢
     * 直接成功（重入计数+1）永远撞不出 409；独立线程持锁期间
     * 调 hammerLot——tryLock 等满 3s 返回 false → 409；
     * finally 释放锁。断言耗时≥2.5s 钉死"真的等了等待窗口"。
     */
    @Test
    void lockHeldByAnotherThreadCauses409() throws InterruptedException {
        HammerFallService service = serviceFor("conflict");
        long sessionId = insertSession("锁冲突测试场");
        long lotId = insertLot(sessionId, "锁冲突拍品", "BIDDING");
        insertBid(lotId, 993L, "7000.00");

        RLock lock = redisson.getLock(CLEANUP.keyPrefix() + "conflict:lock:lot:" + lotId);
        assertThat(lock.tryLock(0, 30, TimeUnit.SECONDS)).isTrue();
        try {
            AtomicReference<BusinessException> caught = new AtomicReference<>();
            AtomicReference<Long> elapsed = new AtomicReference<>(0L);
            Thread competitor = new Thread(() -> {
                long start = System.nanoTime();
                caught.set(catchThrowableOfType(() -> service.hammerLot(lotId), BusinessException.class));
                elapsed.set(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
            }, "hammer-competitor");
            competitor.start();
            competitor.join(TimeUnit.SECONDS.toMillis(10));
            assertThat(caught.get()).isNotNull();
            assertThat(caught.get().getCode()).isEqualTo(409);
            assertThat(elapsed.get()).isGreaterThanOrEqualTo(2500L);
            // 抢锁失败绝不动业务：拍品状态不变、无订单
            assertThat(lots.findById(lotId).orElseThrow().getStatus()).isEqualTo("BIDDING");
            assertThat(orders.findByUserId(993L)).isEmpty();
        } finally {
            lock.unlock();
        }
    }

    /**
     * 【文章 27-16】整场落槌：逐件独立落槌 + 场次置 ENDED。
     * 业务：SESSION_END 延时消息到点，整场三件拍品（两件有出价、
     * 一件无出价）逐件落槌——成交 2 件、流拍 1 件，场次终态 ENDED。
     * 语法点：hammerFall 刻意不包大事务（一件失败不回滚其他件）；
     * 只统计 BIDDING/ON_VIEW 拍品；updateStatus("ENDED") int 必查。
     */
    @Test
    void hammerFallEndsSessionAndCountsDeals() {
        HammerFallService service = serviceFor("session");
        long sessionId = insertSession("整场落槌测试场");
        long lotA = insertLot(sessionId, "整场拍品A", "BIDDING");
        long lotB = insertLot(sessionId, "整场拍品B", "BIDDING");
        long lotC = insertLot(sessionId, "整场拍品C", "BIDDING");
        insertBid(lotA, 994L, "9500.00");
        insertBid(lotB, 994L, "8000.00");
        // lotC 无出价 → 流拍

        int dealt = service.hammerFall(sessionId);

        assertThat(dealt).isEqualTo(2);
        assertThat(sessions.findById(sessionId).orElseThrow().getStatus()).isEqualTo("ENDED");
        assertThat(lots.findById(lotA).orElseThrow().getStatus()).isEqualTo("DEAL");
        assertThat(lots.findById(lotB).orElseThrow().getStatus()).isEqualTo("DEAL");
        assertThat(lots.findById(lotC).orElseThrow().getStatus()).isEqualTo("PASSED");
        assertThat(orders.findByUserId(994L)).hasSize(2);
        assertThat(redis.opsForStream().size(CLEANUP.keyPrefix() + "session:stream")).isEqualTo(2L);
    }

    /**
     * 【文章 27-16】SESSION_END 重复消费：幂等空跑不重复建单。
     * 业务：at-least-once 投递下整场落槌消息可能重投——第二遍
     * 全部拍品已终态（第一道闸 continue），成交数 0、订单数不变、
     * 场次仍 ENDED（updateStatus 同值更新仍回 1，int 必查不误抛）。
     */
    @Test
    void repeatedSessionEndIsIdempotent() {
        HammerFallService service = serviceFor("replay");
        long sessionId = insertSession("重放测试场");
        long lotId = insertLot(sessionId, "重放拍品", "BIDDING");
        insertBid(lotId, 995L, "6000.00");

        assertThat(service.hammerFall(sessionId)).isEqualTo(1);
        assertThat(service.hammerFall(sessionId)).isZero();

        assertThat(orders.findByUserId(995L)).hasSize(1);
        assertThat(sessions.findById(sessionId).orElseThrow().getStatus()).isEqualTo("ENDED");
        assertThat(redis.opsForStream().size(CLEANUP.keyPrefix() + "replay:stream")).isEqualTo(1L);
    }

    /**
     * 【文章 27-16】★int 必查：置 DEAL 未生效必须抛异常且不建单。
     * 业务：updateStatus 回 0（并发删除/状态机竞态）——若静默忽略，
     * 拍品带着旧状态建了单，"半成交态"事故。正确姿势：抛 500 回滚。
     * 手法：Mockito mock 仓储精确制造 updateStatus=0（真库造不出），
     * 断言 BusinessException(500) 且 insert 从未被调（建单在门禁之后）。
     */
    @Test
    void dealStatusUpdateFailureThrowsAndNeverInsertsOrder() {
        LotRepository lotRepo = mock(LotRepository.class);
        BidRecordRepository bidRepo = mock(BidRecordRepository.class);
        DealOrderRepository orderRepo = mock(DealOrderRepository.class);
        AuctionSessionRepository sessionRepo = mock(AuctionSessionRepository.class);
        Lot lot = new Lot();
        lot.setStatus("BIDDING");
        when(lotRepo.findById(1L)).thenReturn(Optional.of(lot));
        BidRecord top = new BidRecord();
        top.setUserId(2L);
        top.setAmount(new BigDecimal("9000.00"));
        when(bidRepo.findTopByLotId(1L)).thenReturn(Optional.of(top));
        when(lotRepo.updateStatus(1L, "DEAL")).thenReturn(0);

        HammerFallService service = new HammerFallService(lotRepo, bidRepo, orderRepo, sessionRepo,
                mock(IdService.class), redis, redisson, nullSelfProvider(),
                CLEANUP.keyPrefix() + "mock:stream", CLEANUP.keyPrefix() + "mock:delay:",
                CLEANUP.keyPrefix() + "mock:lock:");

        assertThatThrownBy(() -> service.hammerLotInTransaction(1L))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("成交状态更新未生效");
        verify(orderRepo, never()).insert(any(DealOrder.class));
    }

    /**
     * 【文章 27-16】★int 必查：流拍置 PASSED 未生效同样抛异常。
     * 业务：流拍分支的 updateStatus 也必查——回 0 静默忽略会让
     * 拍品永远卡在 BIDDING（无人知晓它已流拍）。
     */
    @Test
    void passedStatusUpdateFailureThrows() {
        LotRepository lotRepo = mock(LotRepository.class);
        BidRecordRepository bidRepo = mock(BidRecordRepository.class);
        Lot lot = new Lot();
        lot.setStatus("BIDDING");
        when(lotRepo.findById(1L)).thenReturn(Optional.of(lot));
        when(bidRepo.findTopByLotId(1L)).thenReturn(Optional.empty());
        when(lotRepo.updateStatus(1L, "PASSED")).thenReturn(0);

        HammerFallService service = new HammerFallService(lotRepo, bidRepo,
                mock(DealOrderRepository.class), mock(AuctionSessionRepository.class),
                mock(IdService.class), redis, redisson, nullSelfProvider(),
                CLEANUP.keyPrefix() + "mock:stream", CLEANUP.keyPrefix() + "mock:delay:",
                CLEANUP.keyPrefix() + "mock:lock:");

        assertThatThrownBy(() -> service.hammerLotInTransaction(1L))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("流拍状态更新未生效");
    }

    /**
     * 【文章 27-16】整场落槌的场次门禁：404 与终态更新 int 必查。
     * 业务：场次不存在抛 404（DelayTaskDispatcher 原样上抛告警）；
     * 场次刚查到却 updateStatus 回 0（并发删除）抛 500 不静默。
     * 手法：mock 场次仓储制造两种形态；拍品清单空（聚焦场次门禁）。
     */
    @Test
    void hammerFallSessionGuards() {
        AuctionSessionRepository sessionRepo = mock(AuctionSessionRepository.class);
        LotRepository lotRepo = mock(LotRepository.class);
        HammerFallService service = new HammerFallService(lotRepo,
                mock(BidRecordRepository.class), mock(DealOrderRepository.class), sessionRepo,
                mock(IdService.class), redis, redisson, nullSelfProvider(),
                CLEANUP.keyPrefix() + "mock:stream", CLEANUP.keyPrefix() + "mock:delay:",
                CLEANUP.keyPrefix() + "mock:lock:");

        // 场次不存在 → 404
        when(sessionRepo.findById(42L)).thenReturn(Optional.empty());
        BusinessException notFound = catchThrowableOfType(
                () -> service.hammerFall(42L), BusinessException.class);
        assertThat(notFound).isNotNull();
        assertThat(notFound.getCode()).isEqualTo(404);

        // 场次存在但终态更新回 0 → 500（拍品清单空，聚焦场次门禁）
        AuctionSession session = new AuctionSession();
        session.setTitle("并发删除场");
        when(sessionRepo.findById(43L)).thenReturn(Optional.of(session));
        when(lotRepo.findBySessionId(43L)).thenReturn(List.of());
        when(sessionRepo.updateStatus(43L, "ENDED")).thenReturn(0);
        BusinessException updateFailed = catchThrowableOfType(
                () -> service.hammerFall(43L), BusinessException.class);
        assertThat(updateFailed).isNotNull();
        assertThat(updateFailed.getCode()).isEqualTo(500);
        assertThat(updateFailed.getMessage()).contains("场次终态更新未生效");
    }

    /**
     * 【文章 27-16】类级清场：先 DELETE 本类 DB 行恢复冻结种子态，再清 Redis 键。
     *
     * <p>为什么必须清 DB：H2 是共享命名内存库（jdbc:h2:mem:gavel;
     * DB_CLOSE_DELAY=-1，同 JVM 跨上下文存活），而 Spring 测试上下文
     * 按配置缓存复用——后续测试类复用本上下文时 schema.sql/data.sql
     * 不会重跑，本类插的 6 场次/8 拍品/出价/订单若不清掉就永久残留，
     * 让 WarmupServiceTest 等按冻结种子行数断言的测试读到脏计数
     * （期望 2 场次实际 8，集成 run2 实测抓出）。只清 Redis 键不够。
     *
     * <p>删除序（子表先于父表，逻辑 FK 序）：bid_record、deal_order
     * 都引用 lot_id，先删两张子表再删 lot，最后删 auction_session——
     * schema 虽未建物理外键，按依赖序删是绝不碰种子的纪律：
     * 全部按本类登记的主键定向 DELETE（出价/订单按登记 lotId 关联删，
     * 落槌服务建的订单必挂在本类拍品下），种子 2 场次/8 拍品分毫不动。
     * JUnit 保证测试失败也执行 @AfterAll；PER_CLASS 让本方法非静态
     * 访问实例登记列表（同 BidServiceTest 模式）。
     */
    @AfterAll
    void cleanupKeysAndRows() {
        for (Long lotId : createdLotIds) {
            jdbc.update("DELETE FROM bid_record WHERE lot_id = ?", lotId);
            jdbc.update("DELETE FROM deal_order WHERE lot_id = ?", lotId);
        }
        for (Long lotId : createdLotIds) {
            jdbc.update("DELETE FROM lot WHERE id = ?", lotId);
        }
        for (Long sessionId : createdSessionIds) {
            jdbc.update("DELETE FROM auction_session WHERE id = ?", sessionId);
        }
        CLEANUP.cleanup();
    }
}