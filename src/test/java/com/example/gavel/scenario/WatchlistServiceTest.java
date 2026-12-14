package com.example.gavel.scenario;

import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.TestKeyCleanup;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【文章 27-4】【复杂】WatchlistService 镜像测试：Hash 主存储 + Set 镜像 + 离线合并。
 *
 * <p>验证什么（关注清单的完整生命周期）：
 * <ol>
 *   <li>关注 → HSET 时间文本 + SADD 镜像双写，单点读回（HEXISTS/HGET/HKEYS）；</li>
 *   <li>取关幂等：第一次 true、第二次 false（HDEL 删不存在 field 回 0 不报错）；</li>
 *   <li>HMGET 批量对齐：未关注的 field 位置是 null 而非缺位（下标语义钉死）；</li>
 *   <li>游客离线关注 → 登录合并：HSETNX 保留更早的关注时间，只补新增件，
 *       临时键合并后立即 DEL，TTL 只是"永不登录"的兜底；</li>
 *   <li>空清单/未知用户是正常分支：Optional.empty、空集合、hasWatchlist=false。</li>
 * </ol>
 *
 * <p>隔离纪律：服务用全参构造器注入 CLEANUP.keyPrefix() 派生命名空间
 * （生产构造器才引用冻结常量），@AfterAll SCAN+UNLINK 定向清场，
 * 共享内嵌实例上与其他测试类互不污染；严禁 FLUSHDB/KEYS。
 *
 * <p>为什么直接 new 服务而不用容器 Bean：容器 Bean 的键前缀是冻结生产常量，
 * 测试若用它就会写生产键空间（清场扫不到）。全参构造器正是为此刻意留的接缝
 * ——被测逻辑与生产完全一致，只有键命名空间不同。
 *
 * <p>【复杂】复杂点：①离线→登录合并生命周期编排——临时键
 * （TTL 7 天只是「永不登录」兜底）→mergeOnLogin HSETNX 保留
 * 更早关注时间（更早的兴趣表达更有运营价值）只补新增件→
 * 合并后临时键立即 DEL；三键协同（Hash 主+Set 镜像+临时键）
 * 每步终态直读验证；②确定性时间改写手法——先手动把正式
 * 清单 506 的时间改成固定更早时刻（2027-01-01T08:00），再离线
 * 关注合并比对该时刻原样保留——不依赖毫秒级时间差（两次
 * 关注时间太近会让「更早」判定随机翻车）；③HMGET null 占位
 * 对齐陷阱——批量读 List 与入参 lotIds 严格按下标对齐，中间
 * 未关注是 null 而非缺位（挤掉会导致后两件错位——批量接口
 * 最隐蔽的 bug）；④双写一致性——watch HSET 时间文本+SADD
 * 镜像双写，unwatch HDEL/SREM 同步删，直读镜像键验证 SADD/
 * SREM 真的发生（不只写了 Hash）。读者需注意：全参构造器
 * 刻意留的接缝（容器 Bean 键前缀是冻结生产常量，测试用它
 * 会写生产键空间清场扫不到）；HDEL 返回实际删除 field 数
 * 区分 true/false 幂等。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：关注清单完整生命周期——关注双写（Hash
 *       时间+Set 镜像）三条读路径同时成立；取关幂等双结构同步
 *       删；HMGET 批量 null 占位对齐；离线关注→登录合并
 *       （HSETNX 保留更早时间/只补新增/临时键即 DEL/TTL 兜底）；
 *       空清单未知用户正常分支。</li>
 *   <li><b>②怎么测</b>：真实 Redis+手动 new 服务注入 CLEANUP
 *       前缀（生产逻辑仅键命名空间不同）；模板直读镜像键/
 *       getExpire/hasKey 验证双写与临时键回收；确定性时间改写
 *       （固定更早时刻）再合并比对；批量 hasSize(3)+get(1)
 *       isNull 钉对齐；@AfterAll SCAN+UNLINK。</li>
 *   <li><b>③为什么可以这样测</b>：HSETNX「存在即保留」是确定性
 *       命令语义——更早时间保留精确断言；时间改写是确定性
 *       接缝（毫秒级时间差会让「更早」判定随机翻车，固定时刻
 *       可复现）；HMGET null 占位是 RESP 协议确定性行为（缺位
 *       会错位），下标对齐精确断言；双写非原子但测试顺序验证
 *       各终态——镜像一致性由直读证明而非信返回值。</li>
 * </ul>
 */
class WatchlistServiceTest extends AbstractEmbeddedRedisTest {

    /** 本类专属清场器：runId 随机，键前缀唯一 */
    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    /** 字符串模板：直接读 Redis 验证双写与 TTL（不只信服务返回值） */
    private final StringRedisTemplate redis;

    /** 被测服务：Hash 主存储前缀与 Set 镜像前缀都落在测试命名空间 */
    private final WatchlistService watchlist;

    /** Set 镜像键前缀：断言双写时直接拼键读 */
    private final String watchSetPrefix;

    /**
     * 【文章 27-4】构造器注入：测试构造器必须显式 @Autowired
     * （Spring 测试构造器默认不装配，漏标报 No ParameterResolver）。
     */
    @Autowired
    WatchlistServiceTest(StringRedisTemplate redis) {
        this.redis = redis;
        this.watchSetPrefix = CLEANUP.keyPrefix() + "watchset:";
        this.watchlist = new WatchlistService(redis,
                CLEANUP.keyPrefix() + "watchlist:", watchSetPrefix);
    }

    /**
     * 【文章 27-4】关注双写与单点读回。
     * 业务：竞买人点关注后，详情页按钮高亮（HEXISTS）、清单页显示时间（HGET）、
     * 共同关注代数（Set 镜像）三条读路径必须同时成立。
     * 语法点：HGET 存的是 ISO 时间文本，LocalDateTime.parse 可还原；
     * 直接读镜像键验证 SADD 真的发生（不是只写了 Hash）。
     */
    @Test
    void watchWritesHashAndSetMirror() {
        long userId = 1001L;
        long lotId = 501L;

        watchlist.watch(userId, lotId);

        assertThat(watchlist.isWatching(userId, lotId)).isTrue();
        assertThat(watchlist.hasWatchlist(userId)).isTrue();
        Optional<LocalDateTime> at = watchlist.watchedAt(userId, lotId);
        assertThat(at).isPresent();
        assertThat(at.orElseThrow()).isBeforeOrEqualTo(LocalDateTime.now());
        assertThat(watchlist.watchedLotIds(userId)).containsExactly("501");
        // Set 镜像：TagService 的 SINTER 共同关注依赖这份投影
        assertThat(redis.opsForSet().isMember(watchSetPrefix + userId, "501")).isTrue();
    }

    /**
     * 【文章 27-4】取关幂等 + 双结构同步删除。
     * 业务：用户重复点击取关（网络重试/双击）不能报错，第二次只是"本来就没关注"。
     * 语法点：HDEL 返回实际删除的 field 数（0 或 1），服务据此区分 true/false；
     * 镜像 SREM 同样幂等。取关后 HGET 回 nil → Optional.empty 是正常分支。
     */
    @Test
    void unwatchIsIdempotentAndClearsBothStructures() {
        long userId = 1002L;
        watchlist.watch(userId, 502L);

        assertThat(watchlist.unwatch(userId, 502L)).isTrue();
        assertThat(watchlist.unwatch(userId, 502L)).isFalse();

        assertThat(watchlist.isWatching(userId, 502L)).isFalse();
        assertThat(watchlist.watchedAt(userId, 502L)).isEmpty();
        assertThat(redis.opsForSet().isMember(watchSetPrefix + userId, "502")).isFalse();
    }

    /**
     * 【文章 27-4】HMGET 批量对齐：null 占位不缺位。
     * 业务：列表页一次渲染 3 件拍品的关注状态，返回 List 必须与入参
     * lotIds 严格按下标对齐——中间那件没关注就是 null，绝不能"挤掉"
     * 导致后两件错位（这是批量接口最隐蔽的 bug）。
     * 语法点：HVALS 只回值不回 field，件数与关注数一致。
     */
    @Test
    void batchReadKeepsNullPlaceholderAlignment() {
        long userId = 1003L;
        watchlist.watch(userId, 503L);
        watchlist.watch(userId, 505L);

        List<String> batch = watchlist.watchedAtBatch(userId, List.of(503L, 504L, 505L));

        assertThat(batch).hasSize(3);
        assertThat(batch.get(0)).isNotNull();
        assertThat(batch.get(1)).isNull();
        assertThat(batch.get(2)).isNotNull();
        assertThat(watchlist.watchedTimestamps(userId)).hasSize(2);
    }

    /**
     * 【文章 27-4】离线关注 → 登录合并：保留更早时间、只补新增、临时键即删。
     * 业务：游客在设备上关注了两件（其中一件登录后发现早就关注过），
     * 合并语义必须是"老关注时间不被覆盖"（更早的兴趣表达更有运营价值），
     * 新增件补入，返回新增数 1。
     * 手法：先把正式清单里 506 的时间改成固定的更早时刻（确定性断言，
     * 不依赖毫秒级时间差），再离线关注 506/507，合并后比对该时刻原样保留。
     * 语法点：临时键 TTL 7 天（getExpire 秒 > 0），合并后 DEL 立即回收。
     */
    @Test
    void mergeOnLoginKeepsEarlierTimestampAndDeletesTempKey() {
        long userId = 1004L;
        String tempId = "device-abc";
        String tempKey = CLEANUP.keyPrefix() + "watchlist:temp:" + tempId;
        LocalDateTime earlier = LocalDateTime.of(2027, 1, 1, 8, 0);
        watchlist.watch(userId, 506L);
        redis.<String, String>boundHashOps(CLEANUP.keyPrefix() + "watchlist:" + userId)
                .put("506", earlier.toString());

        watchlist.watchOffline(tempId, 506L);
        watchlist.watchOffline(tempId, 507L);
        assertThat(redis.getExpire(tempKey)).isPositive();

        int merged = watchlist.mergeOnLogin(userId, tempId);

        assertThat(merged).isEqualTo(1);
        assertThat(watchlist.watchedLotIds(userId)).containsExactlyInAnyOrder("506", "507");
        assertThat(watchlist.watchedAt(userId, 506L)).contains(earlier);
        assertThat(redis.hasKey(tempKey)).isFalse();
        assertThat(redis.opsForSet().isMember(watchSetPrefix + userId, "507")).isTrue();
    }

    /**
     * 【文章 27-4】空分支集合：未知用户/空临时清单都不报错。
     * 业务：新用户首次打开"我的关注"、游客设备号从未关注过——
     * 页面要展示空态引导而不是 500。
     * 语法点：键不存在时 HKEYS/HVALS 回空集合、HEXISTS 回 0、
     * HGETALL 回空 Map，服务统一转成空集合/0，调用方无需判 null。
     */
    @Test
    void emptyStatesAreNormalBranches() {
        long unknownUser = 1005L;

        assertThat(watchlist.hasWatchlist(unknownUser)).isFalse();
        assertThat(watchlist.watchedLotIds(unknownUser)).isEmpty();
        assertThat(watchlist.watchedTimestamps(unknownUser)).isEmpty();
        assertThat(watchlist.watchedAt(unknownUser, 999L)).isEmpty();
        assertThat(watchlist.isWatching(unknownUser, 999L)).isFalse();
        assertThat(watchlist.mergeOnLogin(unknownUser, "no-such-device")).isZero();
    }

    /** 【文章 27-16】类级清场：SCAN MATCH 本类 runId 前缀 → UNLINK，只删自己 */
    @AfterAll
    static void cleanupKeys() {
        CLEANUP.cleanup();
    }
}