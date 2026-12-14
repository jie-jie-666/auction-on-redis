package com.example.gavel.scenario;

import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.RequiresRedisVersion;
import com.example.gavel.support.TestKeyCleanup;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【文章 27-5】【复杂】TagService 镜像测试：Set 代数（交/并/判存/随机/弹出）。
 *
 * <p>验证什么：
 * <ol>
 *   <li>SADD 幂等（重复打标不计新增）、SREM 删不存在回 0；</li>
 *   <li>SISMEMBER 判存、SMEMBERS 全量；</li>
 *   <li>SINTER 共同标签 / 共同关注（读 WatchlistService 的 Set 镜像键）
 *       ——服务端求交，两个源集合都不被修改；</li>
 *   <li>SRANDMEMBER 抽样不删 vs SPOP 抽样即删（破坏性差异钉死）；</li>
 *   <li>SMISMEMBER 批量判存（≥6.2 守卫）、SINTERCARD 交集计数（≥7.0 守卫）。</li>
 * </ol>
 *
 * <p>★守卫为什么标在方法而不是类：ExecutionCondition 的求值早于
 * Spring 容器 refresh（类级 beforeAll），而内嵌 Redis 坐标是容器初始化器
 * 写进系统属性的——类级守卫会在坐标尚未发布时去探 localhost:6379，
 * 探不到就整类 skip（连本该跑的基线用例一起误伤）。方法级守卫求值时
 * 容器已就绪、坐标已发布，判定准确。这是本套测试的统一纪律。
 *
 * <p>版本守卫清单（供 T3 云端补测）：hasTagsBatch → 6.2；
 * commonTagCount/commonWatchCount → 7.0。内嵌 5.0.14 上自动 skip。
 *
 * <p>【复杂】复杂点：①方法级守卫时序（统一纪律，守卫首跑
 * 缺陷根因）——ExecutionCondition 求值早于 Spring 容器 refresh
 * （类级 beforeAll），内嵌坐标由容器初始化器写进系统属性，
 * 类级守卫在坐标未发布时探 localhost:6379 探不到就整类 skip
 * （连基线用例一起误伤）；方法级求值时容器已就绪判定准确；
 * ②跨版本语义——SMISMEMBER（≥6.2）批量判存返回 Map 按入参
 * 顺序重建（LinkedHashMap）；SINTERCARD（≥7.0）原生 execute
 * 直发 numkeys 显式+LIMIT 0 不截断精确计数；③SINTER 源集合
 * 非破坏——intersect 只回结果不改源（断言两源集合元素数
 * 不变），与 SINTERSTORE 写目标键区分；④SRANDMEMBER vs SPOP
 * 破坏性差异——正数 count 不放回抽样（至多基数个不重复）
 * 不删 vs 弹出即基数减一，必须实测钉死；⑤跨服务键契约——
 * commonWatched 读 WatchlistService 双写的 Set 镜像，两服务
 * 共享同一 watchSetPrefix 才能求交（Hash 主存储存时间、Set
 * 镜像专供代数）。读者需注意：SADD 返回「新增成员数」是
 * 幂等判据；空集合抽样 null 正常分支。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：Set 代数全契约——SADD 幂等/SREM 删不
 *       存在回 0；SISMEMBER 判存/SMEMBERS 全量；SINTER 共同
 *       标签/共同关注（服务端求交源集合不动）；SRANDMEMBER
 *       抽样不删 vs SPOP 抽样即删；SMISMEMBER 批量判存保序；
 *       SINTERCARD 交集计数。</li>
 *   <li><b>②怎么测</b>：真实 Redis+两服务共享 watchSetPrefix
 *       （跨服务键契约）；模板直读 SCARD 验证服务端终态；
 *       方法级 @RequiresRedisVersion 6.2/7.0 守卫（内嵌 5.0.14
 *       自动 skip 云端补测）；原生 execute 直发 SINTERCARD；
 *       containsExactlyInAnyOrder 忽略 Set 无序；@AfterAll
 *       SCAN+UNLINK。</li>
 *   <li><b>③为什么可以这样测</b>：Set 代数是服务端确定性语义——
 *       交集/弹出/抽样精确断言；方法级守卫是时序正确的版本
 *       门槛（类级求值早于坐标发布会误 skip 整类——统一纪律），
 *       skip 是合法门槛非缺陷；抽样随机性用「属于集合+不重复+
 *       基数变化」性质断言而非钉死具体成员（随机结果不可精确
 *       预测）；源集合非破坏直读终态证明，防 SINTERSTORE 语义
 *       混淆。</li>
 * </ul>
 */
class TagServiceTest extends AbstractEmbeddedRedisTest {

    /** 本类专属清场器 */
    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    /** 字符串模板：直接验证集合终态（不只信服务返回值） */
    private final StringRedisTemplate redis;

    /** 被测服务：标签键与关注镜像键都在测试命名空间 */
    private final TagService tags;

    /** 关注清单服务：造 Set 镜像数据供共同关注代数用 */
    private final WatchlistService watchlist;

    /** 标签键前缀 */
    private final String tagPrefix;

    /** 【文章 27-5】构造器注入：两个服务共享同一 watchSetPrefix 才能做交集 */
    @Autowired
    TagServiceTest(StringRedisTemplate redis) {
        this.redis = redis;
        this.tagPrefix = CLEANUP.keyPrefix() + "tag:";
        String watchSetPrefix = CLEANUP.keyPrefix() + "watchset:";
        this.tags = new TagService(redis, tagPrefix, watchSetPrefix);
        this.watchlist = new WatchlistService(redis, CLEANUP.keyPrefix() + "watchlist:", watchSetPrefix);
    }

    /**
     * 【文章 27-5】打标幂等 + 判存 + 移除。
     * 业务：运营给拍品打三个标签，重复提交（表单双击）不能报错也不能重复计数；
     * 打错标签可撤（SREM 删不存在成员回 0）。
     * 语法点：SADD 返回"新增成员数"，已存在的成员不计入——这是幂等的判据。
     */
    @Test
    void addRemoveAndMembership() {
        long lotId = 7001L;

        assertThat(tags.addTags(lotId, "青釉", "缠枝莲", "刻花")).isEqualTo(3L);
        assertThat(tags.addTags(lotId, "青釉")).isZero();
        assertThat(tags.tagsOf(lotId)).containsExactlyInAnyOrder("青釉", "缠枝莲", "刻花");
        assertThat(tags.hasTag(lotId, "青釉")).isTrue();
        assertThat(tags.hasTag(lotId, "粉彩")).isFalse();

        assertThat(tags.removeTags(lotId, "刻花")).isEqualTo(1L);
        assertThat(tags.removeTags(lotId, "不存在的标签")).isZero();
        assertThat(tags.tagsOf(lotId)).containsExactlyInAnyOrder("青釉", "缠枝莲");
        // 直接读 SCARD 验证服务端终态（不只信服务返回值）
        assertThat(redis.opsForSet().size(tagPrefix + lotId)).isEqualTo(2L);
    }

    /**
     * 【文章 27-5】SINTER 共同标签：相似推荐的朴素形态。
     * 业务：两件拍品标签交集越多越相似，推荐位据此排序。
     * 语法点：intersect 只回结果不改源集合——断言两个源集合元素数不变，
     * 与 SINTERSTORE（写目标键）区分开。
     */
    @Test
    void commonTagsIntersectsWithoutMutatingSources() {
        tags.addTags(7002L, "青釉", "宋式", "刻花");
        tags.addTags(7003L, "青釉", "宋式", "印花");

        assertThat(tags.commonTags(7002L, 7003L)).containsExactlyInAnyOrder("青釉", "宋式");
        assertThat(tags.tagsOf(7002L)).hasSize(3);
        assertThat(tags.tagsOf(7003L)).hasSize(3);
        // 无交集：空集合是正常分支（不是 null）
        tags.addTags(7004L, "粉彩");
        assertThat(tags.commonTags(7002L, 7004L)).isEmpty();
    }

    /**
     * 【文章 27-5】共同关注：读 WatchlistService 双写的 Set 镜像。
     * 业务：社交化竞拍"你和好友都盯着这 2 件"。
     * 语法点：Hash 主存储存关注时间，Set 镜像专供代数——两种结构
     * 各取所长，本用例验证跨服务协作的键契约一致（同一 watchSetPrefix）。
     */
    @Test
    void commonWatchedReadsSetMirror() {
        watchlist.watch(8001L, 101L);
        watchlist.watch(8001L, 102L);
        watchlist.watch(8002L, 102L);
        watchlist.watch(8002L, 103L);

        assertThat(tags.commonWatched(8001L, 8002L)).containsExactly("102");
        assertThat(tags.commonWatched(8001L, 8003L)).isEmpty();
    }

    /**
     * 【文章 27-5】SRANDMEMBER 不删 vs SPOP 即删。
     * 业务："猜你想搜"随机标签位（可重复展示）用 SRANDMEMBER；
     * "标签抽奖池抽走即少一个"用 SPOP。
     * 语法点：正数 count 的 SRANDMEMBER 是不放回抽样（至多集合基数个、
     * 不重复）；SPOP 后集合基数减一——破坏性差异必须实测钉死。
     */
    @Test
    void randomMemberKeepsSetWhilePopRemoves() {
        long lotId = 7005L;
        tags.addTags(lotId, "甲", "乙", "丙");

        String sampled = tags.randomTag(lotId);
        assertThat(sampled).isIn("甲", "乙", "丙");
        List<String> two = tags.randomTags(lotId, 2);
        assertThat(two).hasSize(2).doesNotHaveDuplicates();
        assertThat(tags.tagsOf(lotId)).hasSize(3);

        String popped = tags.popTag(lotId);
        assertThat(popped).isIn("甲", "乙", "丙");
        assertThat(tags.tagsOf(lotId)).hasSize(2).doesNotContain(popped);
        // 空集合抽样：null 是正常分支
        assertThat(tags.randomTag(7999L)).isNull();
        assertThat(tags.popTag(7999L)).isNull();
    }

    /**
     * 【文章 27-5】SMISMEMBER 批量判存（≥6.2）。
     * 业务：列表页一次判 3 个标签是否命中，一条命令替代 3 次 SISMEMBER。
     * 语法点：返回 Map 按入参顺序重建（LinkedHashMap），命中 true、
     * 未命中 false；5.0 服务端不认识该命令，故守卫 6.2，云端补测。
     */
    @Test
    @RequiresRedisVersion("6.2")
    void batchMembershipPreservesRequestOrder() {
        long lotId = 7006L;
        tags.addTags(lotId, "青釉", "刻花");

        Map<String, Boolean> result = tags.hasTagsBatch(lotId, List.of("青釉", "粉彩", "刻花"));

        assertThat(result).containsExactly(
                Map.entry("青釉", true), Map.entry("粉彩", false), Map.entry("刻花", true));
    }

    /**
     * 【文章 27-5】SINTERCARD 交集计数（≥7.0）。
     * 业务：推荐位只显示"共同标签 N 个"徽标时，只要数字不要结果集
     * ——大集合场景省掉整份交集传输。
     * 语法点：原生 execute 直发 SINTERCARD numkeys key key LIMIT 0，
     * numkeys 必须显式给（多键命令通用语法），LIMIT 0 = 不截断精确计数。
     */
    @Test
    @RequiresRedisVersion("7.0")
    void intercardCountsBothTagAndWatchlist() {
        tags.addTags(7007L, "青釉", "宋式", "刻花");
        tags.addTags(7008L, "青釉", "宋式");
        watchlist.watch(8004L, 201L);
        watchlist.watch(8004L, 202L);
        watchlist.watch(8005L, 202L);

        assertThat(tags.commonTagCount(7007L, 7008L)).isEqualTo(2L);
        assertThat(tags.commonWatchCount(8004L, 8005L)).isEqualTo(1L);
        assertThat(tags.commonWatchCount(8004L, 8999L)).isZero();
    }

    /** 【文章 27-16】类级清场：只删本类 runId 前缀键 */
    @AfterAll
    static void cleanupKeys() {
        CLEANUP.cleanup();
    }
}