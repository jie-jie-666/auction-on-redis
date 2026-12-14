package com.example.gavel.scenario;

import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.TestKeyCleanup;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【文章 27-3】SessionIndexService 镜像测试：场次索引 List 读端 + 长度维护。
 *
 * <p>验证什么：
 * <ol>
 *   <li>LRANGE 0 -1 保序（图录号次序即展示次序，List 相对 Set 的核心价值）；</li>
 *   <li>LLEN O(1) 计数；未预热场次返回空列表/0（正常分支不报错）；</li>
 *   <li>分页切片闭区间语义：page 从 0 起，尾页天然短于 size，越界页空列表；</li>
 *   <li>LTRIM 裁剪：保留头部 keep 个，keep ≤ 0 清空整键（键随之消失）。</li>
 * </ol>
 *
 * <p>写入归属：索引由 M1 预热写入，本测试用模板 rightPushAll 模拟预热
 * （RPUSH 保持插入顺序），被测服务只读+运维裁剪——读写分工与生产一致。
 *
 * <p>隔离：全参构造器注入 CLEANUP.keyPrefix()，@AfterAll SCAN+UNLINK 定向清场。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：场次索引 List 读端+长度维护——LRANGE 0 -1
 *       保序（图录号次序即展示次序，List 相对 Set 的核心价值）；
 *       LLEN O(1) 计数；分页闭区间切片（page 0 起、尾页天然短、
 *       越界页空列表）；LTRIM 保留头部 keep 个、keep≤0 清空整键
 *       （空集合不占键空间）；未预热场次空列表/0 正常分支。</li>
 *   <li><b>②怎么测</b>：真实 Redis+模板 rightPushAll 模拟 M1 预热
 *       写入（RPUSH 保持插入顺序，被测服务只读+运维裁剪）；
 *       手动 new 服务注入 CLEANUP 前缀；直接 hasKey 验证 keep=0
 *       后键消失；每测试专属 sessionId；@AfterAll SCAN+UNLINK。</li>
 *   <li><b>③为什么可以这样测</b>：List 保序是 RPUSH/LRANGE 确定性
 *       语义——containsExactly 精确断言展示次序（顺序错了就是
 *       展示事故）；Redis 自动把越界 stop 夹到末元素、start 超
 *       长度回空——分页边界是服务端确定性行为无需防御代码；
 *       空集合自动删键是 Redis 通用纪律，hasKey false 直接验证；
 *       读写分工与生产一致（M1 预热写入、本服务只读）。</li>
 * </ul>
 */
class SessionIndexServiceTest extends AbstractEmbeddedRedisTest {

    /** 本类专属清场器 */
    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    /** 字符串模板：模拟 M1 预热写入 + 直接验证裁剪后的键状态 */
    private final StringRedisTemplate redis;

    /** 被测服务：索引键前缀落在测试命名空间 */
    private final SessionIndexService sessionIndex;

    /** 索引键前缀：拼 sessionId 成完整键 */
    private final String indexPrefix;

    /** 【文章 27-3】构造器注入（测试构造器必须显式 @Autowired） */
    @Autowired
    SessionIndexServiceTest(StringRedisTemplate redis) {
        this.redis = redis;
        this.indexPrefix = CLEANUP.keyPrefix() + "session:index:";
        this.sessionIndex = new SessionIndexService(redis, indexPrefix);
    }

    /**
     * 【文章 27-3】保序全量读 + 计数。
     * 业务：场次详情页按图录号次序渲染拍品清单，顺序错了就是展示事故。
     * 语法点：RPUSH 依次追加 → LRANGE 0 -1 原序返回；LLEN 与元素数一致。
     */
    @Test
    void lotIdsPreserveInsertionOrder() {
        long sessionId = 9001L;
        redis.opsForList().rightPushAll(indexPrefix + sessionId, "11", "12", "13", "14");

        assertThat(sessionIndex.lotIds(sessionId)).containsExactly("11", "12", "13", "14");
        assertThat(sessionIndex.lotCount(sessionId)).isEqualTo(4L);
    }

    /**
     * 【文章 27-3】分页闭区间与尾页/越界页。
     * 业务：场次页懒加载，首屏 2 件、滚动取下一页；最后一页不足 size
     * 是常态，越界页（用户手改 URL）必须空列表而不是异常。
     * 语法点：page 0 起 → start=page*size，stop=start+size-1（闭区间）；
     * Redis 自动把越界 stop 夹到末元素，start 超长度则回空。
     */
    @Test
    void paginationSlicesWithClosedInterval() {
        long sessionId = 9002L;
        redis.opsForList().rightPushAll(indexPrefix + sessionId, "21", "22", "23", "24", "25");

        assertThat(sessionIndex.lotIdPage(sessionId, 0, 2)).containsExactly("21", "22");
        assertThat(sessionIndex.lotIdPage(sessionId, 1, 2)).containsExactly("23", "24");
        // 尾页：只剩 1 件，天然短于 size
        assertThat(sessionIndex.lotIdPage(sessionId, 2, 2)).containsExactly("25");
        // 越界页：空列表（正常分支）
        assertThat(sessionIndex.lotIdPage(sessionId, 9, 2)).isEmpty();
    }

    /**
     * 【文章 27-3】LTRIM 长度维护：保留头部、清空整键。
     * 业务：重复预热等事故让索引膨胀，运维裁掉尾部多余元素；
     * keep=0 时区间 start>stop 结果为空列表，键被 Redis 自动删除
     * （空集合不占键空间——这是 Redis 的通用纪律）。
     * 语法点：trimTo 返回裁剪后的实际长度，供审计"裁掉了多少"。
     */
    @Test
    void trimKeepsHeadAndClearsKeyWhenKeepZero() {
        long sessionId = 9003L;
        redis.opsForList().rightPushAll(indexPrefix + sessionId, "31", "32", "33", "34");

        assertThat(sessionIndex.trimTo(sessionId, 2)).isEqualTo(2L);
        assertThat(sessionIndex.lotIds(sessionId)).containsExactly("31", "32");

        assertThat(sessionIndex.trimTo(sessionId, 0)).isZero();
        assertThat(redis.hasKey(indexPrefix + sessionId)).isFalse();
    }

    /**
     * 【文章 27-3】未预热场次的空分支。
     * 业务：场次刚排期还没预热，用户提前打开场次页——展示"拍品即将公布"
     * 空态，而不是 NPE/500。
     * 语法点：键不存在时 LRANGE 回空列表、LLEN 回 0，服务再兜一层 null 防御。
     */
    @Test
    void missingIndexIsEmptyNotNull() {
        long sessionId = 9004L;

        List<String> ids = sessionIndex.lotIds(sessionId);

        assertThat(ids).isNotNull().isEmpty();
        assertThat(sessionIndex.lotCount(sessionId)).isZero();
        assertThat(sessionIndex.lotIdPage(sessionId, 0, 10)).isEmpty();
    }

    /** 【文章 27-16】类级清场：只删本类 runId 前缀键 */
    @AfterAll
    static void cleanupKeys() {
        CLEANUP.cleanup();
    }
}