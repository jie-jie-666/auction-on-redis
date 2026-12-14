package com.example.gavel.scenario;

import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.TestKeyCleanup;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【文章 27-2】【复杂】UvService 镜像测试：HyperLogLog 独立访客（去重/合并/误差）。
 *
 * <p>验证什么：
 * <ol>
 *   <li>PFADD 重复访客不增加基数（小基数下 HLL 稀疏编码是精确的）；</li>
 *   <li>PFCOUNT 当日 UV；键不存在回 0（还没人访问是正常分支）；</li>
 *   <li>PFMERGE 跨日合并去重：同一访客两天都来只算 1，源键只读不动；</li>
 *   <li>★概率语义实证：5000 个不同访客的估算值落在标准误差带内
 *       （HLL 标准误差 0.81%，断言用 ±3% 宽带上界，避免偶发尾部样本假红）。</li>
 * </ol>
 *
 * <p>为什么必须实测误差而不是断言等值：HLL 是概率结构，大基数下
 * PFCOUNT 返回估算值——写死 isEqualTo(5000) 的测试是"对概率结构要求确定性"
 * 的典型错误，会随机翻车。展示层应标注"约"，测试应断言误差带。
 *
 * <p>内存对照（文章要点）：5000 访客的 HLL 稠密编码固定 12KB，
 * 而 Set 存 5000 个成员要几百 KB——UV 场景用精度换内存是划算的取舍。
 *
 * <p>【复杂】复杂点：①概率结构误差带断言（测量学核心）——
 * HLL 大基数 PFCOUNT 返回估算值，写死 isEqualTo(5000) 是
 * 「对概率结构要求确定性」的典型错误会随机翻车；标准误差
 * 0.81%，断言用 ±3% 宽带 [4850,5150] 覆盖偶发尾部样本避免
 * 概率性假红；小基数稀疏编码精确（3 访客恰 3）可等值断言
 * ——两种基数区间两种断言姿势；②日期错开隔离——同类共享
 * 键命名空间方法顺序不保证，daily 用 06-01/大基数用 06-02/
 * 合并用 06-07+06-09/未访问日用 09-01（若用 plusDays(1)=06-02
 * 会与大基数测试日期撞车，被别的测试灌入访客污染断言）；
 * ③PFMERGE 源键只读——union 逐桶取最大值写目标键，源键不被
 * 修改（断言两天各自 dailyUv 仍 2）；目标键落 window: 子命名
 * 空间清场一并扫到；④去重语义大基数同样成立——重复灌同一批
 * 访客基数不再增长（estimate 不变）。读者需注意：PFADD 返回
 * 1 表示至少一个寄存器被更新非「新增访客数」；展示层应标「约」。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：HLL 独立访客全契约——PFADD 重复访客不增
 *       基数（小基数稀疏精确）；PFCOUNT 当日 UV/键不存在回 0；
 *       PFMERGE 跨日合并去重源键只读；大基数估算落在标准误差
 *       带内（概率语义实证）。</li>
 *   <li><b>②怎么测</b>：真实 Redis+手动 new 服务注入 CLEANUP
 *       前缀；固定日期错开隔离（06-01/06-02/06-07/06-09/09-01
 *       互不撞）；5000 访客分 10 批 PFADD（每批 500 成员一次
 *       往返可变参批量）；误差带 isBetween(4850,5150)；模板
 *       直读源键验证 PFMERGE 非破坏；@AfterAll SCAN+UNLINK
 *       （含 window: 子命名空间）。</li>
 *   <li><b>③为什么可以这样测</b>：HLL 是概率结构——误差带断言
 *       是测量学合法姿势（±3% 宽带覆盖 0.81% 标准误差尾部样本，
 *       容忍非掩盖：语义漂移仍会红在带外）；小基数稀疏编码精确
 *       等值断言合法（两区间两姿势不混淆）；去重/合并/源只读
 *       是确定性命令语义精确断言；日期错开是同类共享命名空间
 *       的隔离纪律（方法顺序不保证）。</li>
 * </ul>
 */
class UvServiceTest extends AbstractEmbeddedRedisTest {

    /** 本类专属清场器 */
    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    /** 字符串模板：直接验证源键未被 PFMERGE 修改 */
    private final StringRedisTemplate redis;

    /** 被测服务：UV 键前缀落在测试命名空间 */
    private final UvService uv;

    /** UV 键前缀 */
    private final String uvPrefix;

    /** 【文章 27-2】构造器注入（测试构造器必须显式 @Autowired） */
    @Autowired
    UvServiceTest(StringRedisTemplate redis) {
        this.redis = redis;
        this.uvPrefix = CLEANUP.keyPrefix() + "uv:";
        this.uv = new UvService(redis, uvPrefix);
    }

    /**
     * 【文章 27-2】当日 UV 去重计数。
     * 业务：运营看板"今日独立访客"，同一人刷 100 次也只算 1。
     * 语法点：PFADD 返回 1 表示至少一个寄存器被更新（估算值可能变了），
     * 返回 0 表示全部桶不变；小基数下稀疏编码精确，故 3 个不同访客
     * 的 PFCOUNT 恰好是 3。
     */
    @Test
    void dailyUvDeduplicatesVisitors() {
        LocalDate day = LocalDate.of(2027, 6, 1);

        assertThat(uv.recordVisit(day, "visitor-a")).isTrue();
        assertThat(uv.recordVisit(day, "visitor-b")).isTrue();
        assertThat(uv.recordVisit(day, "visitor-c")).isTrue();
        assertThat(uv.recordVisit(day, "visitor-a")).isFalse();

        assertThat(uv.dailyUv(day)).isEqualTo(3L);
        // 未访问日回 0：选一个本类其他测试绝不碰的日期（方法执行顺序不保证，
        // 若用 day.plusDays(1)=06-02 会与大基数测试的日期撞车）
        assertThat(uv.dailyUv(LocalDate.of(2027, 9, 1))).isZero();
    }

    /**
     * 【文章 27-2】PFMERGE 跨日合并去重 + 源键只读。
     * 业务："春拍周累计独立访客"——同一人周一周三都来，周 UV 只算 1。
     * 语法点：union(dest, src...) 逐桶取最大值写目标键，源键不被修改
     * （断言两天各自的 dailyUv 仍是 2）；目标键落在 window: 子命名空间，
     * 测试清场一并扫到。
     */
    @Test
    void mergedUvDeduplicatesAcrossDaysAndKeepsSources() {
        // 日期与本类其他测试错开（daily 用 06-01、大基数用 06-02）：
        // 同类共享键命名空间，撞日期会被别的测试灌入的访客污染断言
        LocalDate monday = LocalDate.of(2027, 6, 7);
        LocalDate wednesday = LocalDate.of(2027, 6, 9);
        uv.recordVisit(monday, "visitor-a");
        uv.recordVisit(monday, "visitor-b");
        uv.recordVisit(wednesday, "visitor-b");
        uv.recordVisit(wednesday, "visitor-c");

        long merged = uv.mergedUv("spring-week", List.of(monday, wednesday));

        assertThat(merged).isEqualTo(3L);
        assertThat(uv.dailyUv(monday)).isEqualTo(2L);
        assertThat(uv.dailyUv(wednesday)).isEqualTo(2L);
        assertThat(redis.hasKey(uvPrefix + "window:spring-week")).isTrue();
        // 空窗口合并：0（正常分支）
        assertThat(uv.mergedUv("empty-window", List.of(LocalDate.of(2027, 7, 1)))).isZero();
    }

    /**
     * 【文章 27-2】大基数误差带实证（概率结构的正确断言姿势）。
     * 业务：开场瞬间数万访客，HLL 用 12KB 给出 ±0.81% 标准误差的估算
     * ——这是"用精度换内存"的取舍，Set 精确但内存高一个数量级。
     * 手法：5000 个不同访客分 10 批 PFADD（每批 500 个成员一次往返，
     * 顺带演示可变参批量），断言估算落在 [4850, 5150]（±3% 宽带，
     * 覆盖 0.81% 标准误差的偶发尾部样本，避免概率性假红）。
     */
    @Test
    void largeCardinalityStaysWithinErrorBand() {
        LocalDate day = LocalDate.of(2027, 6, 2);
        String dayKey = uvPrefix + "20270602";
        int total = 5000;
        for (int batch = 0; batch < 10; batch++) {
            List<String> visitors = new ArrayList<>(500);
            for (int i = 0; i < 500; i++) {
                visitors.add("visitor-" + (batch * 500 + i));
            }
            redis.opsForHyperLogLog().add(dayKey, visitors.toArray(new String[0]));
        }

        long estimate = uv.dailyUv(day);

        assertThat(estimate).isBetween((long) (total * 0.97), (long) (total * 1.03));
        // 重复灌同一批访客：基数不再增长（去重语义在大基数下同样成立）
        redis.opsForHyperLogLog().add(dayKey, "visitor-0", "visitor-1", "visitor-2");
        assertThat(uv.dailyUv(day)).isEqualTo(estimate);
    }

    /** 【文章 27-16】类级清场：只删本类 runId 前缀键（含 window: 子命名空间） */
    @AfterAll
    static void cleanupKeys() {
        CLEANUP.cleanup();
    }
}