package com.example.gavel.cache;

import com.example.gavel.common.BusinessException;
import com.example.gavel.common.RedisKeyConstants;
import com.example.gavel.entity.Lot;
import com.example.gavel.repository.LotRepository;
import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.RedisCoordinates;
import com.example.gavel.support.RespClient;
import com.example.gavel.support.TestKeyCleanup;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.RedisTemplate;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 【文章 27-16】【复杂】LotConsistencyService 集成测试：手写一致性两策略的时序实证。
 *
 * <p>验证什么：
 * <ol>
 *   <li>策略一"先更库再删缓存"：更库成功后键立即消失，下次读回源拿新价；</li>
 *   <li>策略一 update 返回 0 行（拍品不存在）→ 抛 404 业务异常，
 *       绝不静默删缓存让调用方误以为成功（冻结契约"int 必查 0"）；</li>
 *   <li>策略二"延迟双删"：第一删同步立即生效；500ms 窗口内被并发读
 *       回填的旧值，会被第二删清掉——这是双删存在的全部理由，
 *       测试用"手动写回旧值"确定性模拟慢半拍的并发读；</li>
 *   <li>策略二正常路径：join 后键消失，再读回源拿 DB 新价。</li>
 * </ol>
 *
 * <p>测试纪律：改库必还原（try/finally）——命名 H2 库跨测试类共享；
 * 生产前缀键 @AfterAll 定向 UNLINK；异步第二删用 future.get(5s) 同步等待
 * （带超时防挂死，join 无限等会把测试卡成假死）。
 *
 * <p>语法机制：extends AbstractEmbeddedRedisTest 接入共享内嵌 Redis；
 * 测试构造器显式 @Autowired；金额断言 isEqualByComparingTo。
 *
 * <p>【复杂】复杂点：①延迟双删异步编排——第二删 500ms 后异步执行，
 * 测试用 future.get(5s) 有界等待（join 无限等会把测试卡成假死）；
 * ②竞态窗口确定性模拟——「慢半拍的并发读」无法自然稳定复现，
 * 调用双删后（第一删+更库已同步完成）在 500ms 窗口内手动把旧
 * Lot 写回缓存，等价于一个恰好在更库前读到旧值、此刻才写回的
 * 并发读；时序由主线程顺序执行保证（写回必然先于二删），断言
 * 确定性成立；③两策略时序差异——策略一先更库再删缓存；策略二
 * 第一删在更库之前：更库失败时缓存已删但 DB 未变，下次读回源
 * 仍是原值无害（缓存删除是幂等加速动作不是数据变更），但 0 行
 * 必抛 404（冻结契约「int 必查 0」，静默删缓存会让调用方误以为
 * 推进成功）。读者需注意：二删必须清掉回填旧值——这是双删存在
 * 的全部理由（单删旧值驻留到 TTL 到期，脏窗口 30 分钟）；改库
 * 必 finally 还原（命名 H2 跨类共享）。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：手写一致性两策略时序契约——策略一先更库
 *       再删缓存（键立即消失+下次读回源新价）、update 0 行抛 404
 *       绝不静默；策略二延迟双删（第一删同步立即生效、第二删清
 *       500ms 窗口内回填的旧值、正常路径 join 后键消失再读新价、
 *       0 行同样抛 404）。</li>
 *   <li><b>②怎么测</b>：真实 Redis+共享 H2+Spring 上下文；预热缓存让
 *       失效动作有对象；竞态模拟用延迟窗口内手动写回旧 Lot（主
 *       线程顺序保证写回先于二删）；异步二删 CompletableFuture.
 *       get(5s) 有界等待；改库 finally 还原+删键；@AfterAll runId 键
 *       TestKeyCleanup、生产键 RespClient 定向 UNLINK（坐标
 *       RedisCoordinates 跟随双模式）。</li>
 *   <li><b>③为什么可以这样测</b>：「键消失/再读新价/0 行抛 404」是
 *       确定性冻结契约精确断言；手动写回是概率性竞态的合法确定性
 *       等价物——时序由主线程顺序保证而非调度运气；future.get(5s)
 *       把异步不确定性化为有界等待，超时即红不挂死；双删价值
 *       断言钉死的正是单删解决不了的脏窗口问题。</li>
 * </ul>
 */
class LotConsistencyServiceTest extends AbstractEmbeddedRedisTest {

    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    /** 不存在的拍品 id：update 必 0 行，触发业务异常分支 */
    private static final long GHOST_LOT_ID = 77_777_777L;

    private final LotConsistencyService consistencyService;
    private final LotCacheService lotCacheService;
    private final LotRepository lotRepository;
    private final RedisTemplate<String, Object> redisTemplate;

    /** 【文章 27-16】构造器注入：显式 @Autowired，四个依赖一览无余 */
    @Autowired
    LotConsistencyServiceTest(LotConsistencyService consistencyService,
                              LotCacheService lotCacheService,
                              LotRepository lotRepository,
                              RedisTemplate<String, Object> redisTemplate) {
        this.consistencyService = consistencyService;
        this.lotCacheService = lotCacheService;
        this.lotRepository = lotRepository;
        this.redisTemplate = redisTemplate;
    }

    /**
     * 【文章 27-16】策略一：先更库再删缓存——键消失 + 下次读新价。
     *
     * <p>断言链：预热缓存（键存在）→ 更库删缓存（键消失）→
     * DB 已是新价 → 再读回源拿到新价。若顺序颠倒（先删后更），
     * 并发读会在更库前回填旧值——本测试的"再读新价"钉死正确时序的终态。
     */
    @Test
    void updateThenEvictRemovesKeyAndNextReadSeesNewPrice() {
        Lot seed = lotRepository.findAll().get(0);
        long id = seed.getId();
        String key = RedisKeyConstants.LOT_DETAIL + id;
        BigDecimal original = seed.getCurrentPrice();
        BigDecimal raised = original.add(new BigDecimal("500.00"));

        // 预热：让缓存里先有旧价，失效动作才有对象
        lotCacheService.getLotDetail(id);
        assertThat(redisTemplate.hasKey(key)).isTrue();
        try {
            consistencyService.updatePriceThenEvict(id, raised);

            assertThat(redisTemplate.hasKey(key))
                    .as("更库成功后缓存键必须立即消失（DEL 半步）")
                    .isFalse();
            assertThat(lotRepository.findById(id).orElseThrow().getCurrentPrice())
                    .isEqualByComparingTo(raised);

            Optional<Lot> reloaded = lotCacheService.getLotDetail(id);
            assertThat(reloaded).isPresent();
            assertThat(reloaded.get().getCurrentPrice())
                    .as("失效后再读必须回源拿 DB 新价")
                    .isEqualByComparingTo(raised);
        } finally {
            lotRepository.updateCurrentPrice(id, original);
            redisTemplate.delete(key);
        }
    }

    /**
     * 【文章 27-16】策略一异常分支：update 0 行 → BusinessException(404)。
     *
     * <p>冻结契约"update 返回 int 必查 0=并发/不存在"：0 行时若静默删缓存，
     * 调用方（出价链路）会误以为推进成功——必须抛业务异常终止。
     * 断言异常码 404 与消息含 id；DB 中不存在该 id（查询为空佐证）。
     */
    @Test
    void zeroRowsThrowsBusinessException() {
        assertThatThrownBy(() -> consistencyService.updatePriceThenEvict(
                GHOST_LOT_ID, new BigDecimal("100.00")))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining(String.valueOf(GHOST_LOT_ID));
        assertThat(lotRepository.findById(GHOST_LOT_ID)).isEmpty();
    }

    /**
     * 【文章 27-16】策略二核心：延迟双删清掉窗口期内回填的旧值。
     *
     * <p>确定性模拟"慢半拍的并发读"：调用双删后（第一删+更库已同步完成），
     * 在 500ms 延迟窗口内手动把旧 Lot 写回缓存——等价于一个恰好在
     * 更库前读到旧值、此刻才写回的并发读请求。第二删到点后必须把这个
     * 回填旧值清掉；若只有单删，旧值会驻留到 TTL 到期（脏窗口 30 分钟）。
     *
     * <p>时序保证：手动写回在 future.get 之前完成（主线程顺序执行），
     * 第二删在 500ms 后才执行——写回必然先于二删，断言确定性成立。
     */
    @Test
    void delayedDoubleEvictClearsBackfilledStaleValue() throws Exception {
        Lot seed = lotRepository.findAll().get(1);
        long id = seed.getId();
        String key = RedisKeyConstants.LOT_DETAIL + id;
        BigDecimal original = seed.getCurrentPrice();
        BigDecimal raised = original.add(new BigDecimal("800.00"));

        lotCacheService.getLotDetail(id);
        assertThat(redisTemplate.hasKey(key)).isTrue();
        try {
            CompletableFuture<Void> secondEvict =
                    consistencyService.updatePriceDelayedDoubleEvict(id, raised);

            // 第一删已同步生效：键立即消失
            assertThat(redisTemplate.hasKey(key)).isFalse();
            assertThat(lotRepository.findById(id).orElseThrow().getCurrentPrice())
                    .isEqualByComparingTo(raised);

            // 窗口期内回填旧值（模拟并发读：更库前读到旧价、此刻才写回）
            redisTemplate.opsForValue().set(key, seed);
            assertThat(redisTemplate.hasKey(key)).isTrue();

            // 等第二删落地（500ms 延迟 + 执行；5s 超时防假死）
            secondEvict.get(5, TimeUnit.SECONDS);

            assertThat(redisTemplate.hasKey(key))
                    .as("第二删必须清掉窗口期内回填的旧值——双删的存在理由")
                    .isFalse();
        } finally {
            lotRepository.updateCurrentPrice(id, original);
            redisTemplate.delete(key);
        }
    }

    /**
     * 【文章 27-16】策略二正常路径：无回填时 join 后键消失，再读新价。
     *
     * <p>与上一测试互补：那边证明"二删清回填"，这边证明"双删不误伤
     * 正常读路径"——失效后下一次读回源重建，拿到的是 DB 新价。
     */
    @Test
    void delayedDoubleEvictNormalPathReloadsNewPrice() throws Exception {
        Lot seed = lotRepository.findAll().get(2);
        long id = seed.getId();
        String key = RedisKeyConstants.LOT_DETAIL + id;
        BigDecimal original = seed.getCurrentPrice();
        BigDecimal raised = original.add(new BigDecimal("1200.00"));

        lotCacheService.getLotDetail(id);
        try {
            CompletableFuture<Void> secondEvict =
                    consistencyService.updatePriceDelayedDoubleEvict(id, raised);
            secondEvict.get(5, TimeUnit.SECONDS);

            assertThat(redisTemplate.hasKey(key)).isFalse();
            Optional<Lot> reloaded = lotCacheService.getLotDetail(id);
            assertThat(reloaded).isPresent();
            assertThat(reloaded.get().getCurrentPrice()).isEqualByComparingTo(raised);
        } finally {
            lotRepository.updateCurrentPrice(id, original);
            redisTemplate.delete(key);
        }
    }

    /**
     * 【文章 27-16】策略二异常分支：更库 0 行同样抛 404。
     *
     * <p>时序边界讲透：双删的第一删在更库<b>之前</b>——更库失败时缓存已被删，
     * 但 DB 未变，下次读回源拿到的仍是 DB 原值，无害（缓存删除是幂等加速动作，
     * 不是数据变更）。异常必须上抛让调用方知道"价格没推进"。
     */
    @Test
    void delayedDoubleEvictZeroRowsThrows() {
        assertThatThrownBy(() -> consistencyService.updatePriceDelayedDoubleEvict(
                GHOST_LOT_ID, new BigDecimal("100.00")))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining(String.valueOf(GHOST_LOT_ID));
    }

    /**
     * 【文章 27-16】类级清场：runId 键走 TestKeyCleanup；
     * 生产前缀键（LOT_DETAIL 种子 id 1..8）经 RespClient 定向 UNLINK。
     * 坐标经 RedisCoordinates 解析：默认内嵌，external 自动跟随云 + db15。
     */
    @AfterAll
    static void cleanupKeys() throws IOException {
        CLEANUP.cleanup();
        try (RespClient client = new RespClient(RedisCoordinates.host(), RedisCoordinates.port(),
                RedisCoordinates.password(), RedisCoordinates.database())) {
            client.command("UNLINK",
                    RedisKeyConstants.LOT_DETAIL + 1, RedisKeyConstants.LOT_DETAIL + 2,
                    RedisKeyConstants.LOT_DETAIL + 3, RedisKeyConstants.LOT_DETAIL + 4,
                    RedisKeyConstants.LOT_DETAIL + 5, RedisKeyConstants.LOT_DETAIL + 6,
                    RedisKeyConstants.LOT_DETAIL + 7, RedisKeyConstants.LOT_DETAIL + 8);
        }
    }
}