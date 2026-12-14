package com.example.gavel.demo.structure;

import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.RequiresRedisVersion;
import com.example.gavel.support.TestKeyCleanup;
import org.assertj.core.data.Offset;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【文章 27-7】【复杂】VectorSetDemo 镜像测试：向量相似度检索守卫实证。
 *
 * <p>验证什么（全部 ≥8.0 守卫，内嵌 5.0.14 自动 skip）：
 * <ol>
 *   <li>VADD/VEMB/VDIM/VISMEMBER 写读回环：新增回 1、同成员更新回 0；
 *       读回向量带 Q8 量化误差（delta 容差断言，绝不精确相等）；</li>
 *   <li>VSIM ELE WITHSCORES 相似度排序：查询向量与库内成员余弦
 *       相似度归一化（0~1），近平行向量分数远高于正交向量，
 *       结果按分数降序（LinkedHashMap 保序实证）；</li>
 *   <li>VREM 删除后搜索不再命中；空键 VDIM=0（正常分支）。</li>
 * </ol>
 *
 * <p>业务价值："找与这件拍品描述向量最接近的 N 件"——推荐/去重底座。
 * ★云侧 8.2.13 实测：VectorSet 是核心内建（无需加载模块，对照
 * JSON/FT/TS/BF 默认未加载）；HNSW 近似最近邻 O(logN) 而非全表扫描。
 *
 * <p>守卫标方法级；每测试独立子前缀键；@AfterAll SCAN+UNLINK。
 *
 * <p>【复杂】复杂点：①Q8 量化误差——VEMB 读回向量带量化
 * 误差（默认 Q8 有损压缩），delta 容差断言（Offset 0.05）
 * 绝不精确相等；②RESP2 float 文本形态——本平台 Lettuce 强制
 * RESP2，VEMB 回复是 float 文本非二进制（codec 形态事实）；
 * ③断言口径——不钉死查询成员自身是否入榜（实现细节），
 * 钉死相对排序与分数区间（归一化 [0,1]、近平行远高于正交、
 * LinkedHashMap 保序即分数降序）；④HNSW 近似最近邻 O(logN)
 * 而非全表扫描（云侧 8.2.13 实测 VectorSet 是核心内建，无需
 * 加载模块，对照 JSON/FT/TS/BF 默认未加载）。读者需注意：
 * delta 容差是量化误差的诚实反映非掩盖（精确相等会把量化
 * 当缺陷误判）；相对排序与归一化区间才是可断言的不变量，
 * 具体分数是实现细节。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：向量相似度检索的写读回环+余弦排序+
 *       删除，对应"找与这件拍品描述向量最接近的 N 件"推荐/
 *       去重底座：VADD/VEMB/VDIM/VISMEMBER 回环；VSIM ELE
 *       WITHSCORES 相似度排序；VREM 删后搜索不再命中；空键
 *       VDIM=0 正常分支。</li>
 *   <li><b>②怎么测</b>：真实 Redis + 容器 demo；方法级守卫 ≥8.0
 *       （内嵌 5.0.14 自动 skip，云 8.2.13 真跑）；VADD 1/0、
 *       VDIM、VISMEMBER 确定性断言；VEMB delta 0.05 容差
 *       （Q8 量化）；VSIM 相对排序（lotB 远高于 lotC）+ 区间
 *       [0,1] + LinkedHashMap 保序；VREM 后搜索不命中/二删回 0；
 *       标准 runId 清场；超时预算基类继承。</li>
 *   <li><b>③为什么可以这样测</b>：Q8 量化是有损压缩官方语义，
 *       delta 容差是量化误差的诚实反映非掩盖（0.05 覆盖 Q8
 *       量化步长）；不钉查询成员自身入榜是实现细节边界——
 *       相对排序与归一化区间是余弦相似度的数学不变量（近平行
 *       cos≈0.99 → 分数≈0.997，正交 cos=0 → 分数=0.5）；
 *       RESP2 float 文本是平台 codec 事实，解析姿势适配它。</li>
 * </ul>
 */
class VectorSetDemoTest extends AbstractEmbeddedRedisTest {

    /** 本类专属清场器 */
    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    /** 被测演示：手动实例化（纯 POJO，键由调用方给定） */
    private final VectorSetDemo demo;

    /** 【文章 27-7】构造器注入（测试构造器必须显式 @Autowired） */
    @Autowired
    VectorSetDemoTest(StringRedisTemplate redis) {
        this.demo = new VectorSetDemo(redis);
    }

    /**
     * 【文章 27-7】VADD/VEMB/VDIM/VISMEMBER 写读回环。
     * 业务：拍品描述向量入库（语义检索的写入端）。
     * 语法点：VADD key VALUES num comp... member——num 必须与分量
     * 个数一致，member 在最后位；回复 1=新增/0=已存在（更新向量）。
     * VEMB 读回分量数组：RESP2 下是 float 文本形态（本平台 Lettuce
     * 强制 RESP2），默认 Q8 量化有微小误差——断言用 delta 容差。
     * VDIM 全库统一维度；VISMEMBER 存在性 1/0（ghost 回 false）。
     */
    @Test
    @RequiresRedisVersion("8.0")
    void vaddVembVdimensionRoundTripWithQuantizationTolerance() {
        String key = CLEANUP.keyPrefix() + "vset:roundtrip";
        assertThat(demo.addVector(key, "lotA", 1f, 0f, 0f)).isEqualTo(1L);
        assertThat(demo.addVector(key, "lotB", 0.9f, 0.1f, 0f)).isEqualTo(1L);
        assertThat(demo.dimension(key)).isEqualTo(3L);
        assertThat(demo.isMember(key, "lotA")).isTrue();
        assertThat(demo.isMember(key, "ghost")).isFalse();

        // 读回向量：Q8 量化误差用容差断言（绝不精确相等）
        float[] vector = demo.embedding(key, "lotA");
        assertThat(vector).hasSize(3);
        assertThat(vector[0]).isCloseTo(1f, Offset.offset(0.05f));
        assertThat(vector[1]).isCloseTo(0f, Offset.offset(0.05f));
        assertThat(vector[2]).isCloseTo(0f, Offset.offset(0.05f));

        // 同成员再写：0=已存在（向量被更新，不是新增）
        assertThat(demo.addVector(key, "lotA", 1f, 0f, 0f)).isZero();
    }

    /**
     * 【文章 27-7】VSIM 相似度排序 + VREM 删除生效。
     * 业务：以拍品搜相似拍品——lotA(1,0,0) 与 lotB(0.9,0.1,0)
     * 近平行（余弦≈0.99），与 lotC(0,0,1) 正交（余弦=0），
     * 归一化分数 (1+cos)/2：lotB≈0.997 远高于 lotC=0.5。
     * 语法点：VSIM key ELE member WITHSCORES COUNT n——ELE 以库内
     * 成员向量作查询；RESP2 回复扁平数组 [member,score,...] 解析成
     * LinkedHashMap 保序（分数降序即插入序）。断言口径：不钉死
     * 查询成员自身是否入榜（实现细节），钉死相对排序与分数区间。
     * VREM：1=删除/0=不存在；删后 VSIM 不再命中、VISMEMBER=false。
     */
    @Test
    @RequiresRedisVersion("8.0")
    void vsimRanksByCosineSimilarityAndVremRemoves() {
        String key = CLEANUP.keyPrefix() + "vset:similar";
        demo.addVector(key, "lotA", 1f, 0f, 0f);
        demo.addVector(key, "lotB", 0.9f, 0.1f, 0f);
        demo.addVector(key, "lotC", 0f, 0f, 1f);

        Map<String, Double> result = demo.similar(key, "lotA", 3);
        assertThat(result).containsKeys("lotB", "lotC");
        // 近平行分数远高于正交；全部分数落在归一化区间 [0,1]
        assertThat(result.get("lotB")).isGreaterThan(result.get("lotC"));
        assertThat(result.values()).allMatch(score -> score >= 0.0 && score <= 1.0);
        // LinkedHashMap 保序：插入序即分数降序
        List<Double> scores = new ArrayList<>(result.values());
        assertThat(scores).isSortedAccordingTo(Comparator.reverseOrder());

        // 删除 lotC：搜索不再命中，存在性翻 false，二删回 0
        assertThat(demo.remove(key, "lotC")).isEqualTo(1L);
        assertThat(demo.remove(key, "lotC")).isZero();
        assertThat(demo.isMember(key, "lotC")).isFalse();
        assertThat(demo.similar(key, "lotA", 3)).doesNotContainKey("lotC");
        // 空键/不存在键：VDIM=0 正常分支
        assertThat(demo.dimension(CLEANUP.keyPrefix() + "vset:ghost")).isZero();
    }

    /** 【文章 27-16】类级清场：SCAN MATCH 本类 runId 前缀 → UNLINK，只删自己 */
    @AfterAll
    static void cleanupKeys() {
        CLEANUP.cleanup();
    }
}