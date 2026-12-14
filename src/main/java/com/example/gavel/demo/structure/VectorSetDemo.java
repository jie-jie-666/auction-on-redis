package com.example.gavel.demo.structure;

import io.lettuce.core.codec.ByteArrayCodec;
import io.lettuce.core.output.ArrayOutput;
import io.lettuce.core.output.CommandOutput;
import io.lettuce.core.output.IntegerOutput;
import org.springframework.data.redis.connection.DecoratedRedisConnection;
import org.springframework.data.redis.connection.lettuce.LettuceConnection;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 【文章 27-7】VectorSet 向量相似度演示（Redis 8.0 核心内建，≥8.0 守卫）。
 *
 * <p>四问框架：
 * <ol>
 *   <li><b>解决什么问题</b>：语义相似检索——"找与这件拍品描述向量
 *       最接近的 N 件拍品"（推荐/去重/以图搜图的底座）。传统 Set/ZSet
 *       只能精确匹配与数值排序，无法表达"高维空间距离"。</li>
 *   <li><b>不用会怎样</b>：把向量存 Hash 再全量拉回应用层算余弦——
 *       O(N×dim) 每次查询全表扫描，万件拍品即秒级延迟；或引入
 *       独立向量数据库，多一套组件的运维/同步成本。</li>
 *   <li><b>替代方案（只列同等或更优）</b>：专业向量库 Milvus/Qdrant
 *       在规模与功能上更优——十亿级向量、GPU 索引、复杂过滤表达式、
 *       多租户隔离；pgvector 在"与业务同库事务一致"上更优。
 *       Redis VectorSet 的定位：已有 Redis、十万级以内向量、
 *       亚毫秒延迟的轻量语义检索——零新增组件是它的核心收益。</li>
 *   <li><b>利用 Redis 什么性质 / 适用边界</b>：VectorSet 是 8.0
 *       核心内建数据类型（★云侧 8.2.13 实测：无需加载任何模块，
 *       与 JSON/FT/TS/BF 默认未加载形成对照），底层 HNSW 分层
 *       可导航小世界图——近似最近邻（ANN）搜索，O(logN) 量级
 *       而非暴力全扫；支持 Q8/BIN 量化压缩内存（精度换空间）。
 *       单线程命令执行保证 VADD/VREM 原子。边界：ANN 是近似
 *       算法（召回率可调 EFSEARCH），要精确 Top-K 用 TRUTH 参数
 *       （代价是暴力扫描）；维度上限与内存成正比，大模型
 *       1536 维向量建议先降维（REDUCE）。</li>
 * </ol>
 *
 * <p>实现形态：Spring Data Redis 3.5 尚未封装 VectorSet 命令族，
 * 全部走原生通道（与版本守卫演示集同一手法）——命令名/参数按
 * 官方语法逐字节拼装，回复按 RESP2 形态防御解析。原生通道一律
 * 三参 execute 显式 CommandOutput（陷阱与手法见 Redis60Demo 类头
 * 第四问 / execute helper）：整数回复→IntegerOutput(Long)、
 * 数组回复→ArrayOutput(List)。
 * 键由调用方给定，测试一律 TEST_PREFIX 命名空间。
 * 镜像测试 @RequiresRedisVersion("8.0")：内嵌 5.0.14 自动 skip，
 * T3 云端 8.2.13 补测。
 *
 * <p>★服务器配置（任务23）：VectorSet 是 8.0 核心内建数据类型（非模块），
 * VADD/VSIM/VEMB/VREM 开箱即用，无需 loadmodule、无需任何额外配置
 * （云 8.2.13 实测，与 JSON/FT/TS/BF 需加载模块形成对照）。互引：文章 27 ch18。
 */
public class VectorSetDemo {

    /** 字符串模板：execute(RedisCallback) 原生通道的入口 */
    private final StringRedisTemplate redis;

    /** 【文章 27-7】构造器注入：测试传容器里的 StringRedisTemplate */
    public VectorSetDemo(StringRedisTemplate redis) {
        this.redis = redis;
    }

    /**
     * 【文章 27-7】VADD：写入成员向量。
     * 语法：VADD key VALUES num comp1 comp2 ... member——
     * VALUES 声明"明文分量"路线（对照 FP32 二进制 blob 路线），
     * num=维度数必须与后续分量个数一致，member 是成员名（最后位）。
     * 回复：整数 1=新增成员，0=成员已存在（向量被更新）。
     * 服务端把向量挂进 HNSW 图（默认 Q8 量化前的精确 float 存储，
     * 可选 NOQUANT/Q8/BIN 参数控制量化策略）。
     */
    public long addVector(String key, String member, float... components) {
        List<byte[]> args = new ArrayList<>();
        args.add(bytes("VADD"));
        args.add(bytes(key));
        args.add(bytes("VALUES"));
        args.add(bytes(String.valueOf(components.length)));
        for (float component : components) {
            args.add(bytes(String.valueOf(component)));
        }
        args.add(bytes(member));
        // VADD 回复整数 1/0 → IntegerOutput（get() 即 Long）
        Object reply = execute(new IntegerOutput<>(ByteArrayCodec.INSTANCE), args);
        return reply instanceof Long n ? n : 0;
    }

    /**
     * 【文章 27-7】VSIM：按成员向量找相似 Top-N。
     * 语法：VSIM key ELE member WITHSCORES COUNT n——
     * ELE 声明"以库内已有成员的向量作查询向量"（对照 VALUES
     * 明文查询向量）；WITHSCORES 附带相似度分数（0~1，越接近 1
     * 越相似，Redis 用余弦相似度归一化）；COUNT 截断 Top-N。
     * RESP2 回复形态：扁平数组 [member1, score1, member2, score2, ...]
     * （WITHSCORES 时成员与分数交替；不带 WITHSCORES 则纯成员数组）。
     * 返回 LinkedHashMap 保序——相似度降序即插入序。
     */
    public Map<String, Double> similar(String key, String member, int count) {
        // VSIM WITHSCORES 回复扁平数组 [member, score, ...] → ArrayOutput
        // （bulk 元素→byte[]；两参 execute 落默认 ByteArrayOutput 会丢元素）
        Object reply = execute(new ArrayOutput<>(ByteArrayCodec.INSTANCE),
                List.of(bytes("VSIM"), bytes(key), bytes("ELE"),
                        bytes(member), bytes("WITHSCORES"), bytes("COUNT"), bytes(String.valueOf(count))));
        Map<String, Double> result = new LinkedHashMap<>();
        if (reply instanceof List<?> items) {
            for (int i = 0; i + 1 < items.size(); i += 2) {
                result.put(str(items.get(i)), Double.parseDouble(str(items.get(i + 1))));
            }
        }
        return result;
    }

    /**
     * 【文章 27-7】VISMEMBER：成员存在性判定。
     * 语法：VISMEMBER key member → 整数 1/0。
     * 与 SISMEMBER 同语义但作用于 VectorSet 类型——类型错配
     * （对普通 Set 发 VISMEMBER）报 WRONGTYPE，单线程命令分派
     * 先查类型表再执行，这是 Redis 类型安全的统一纪律。
     */
    public boolean isMember(String key, String member) {
        // VISMEMBER 回复整数 1/0 → IntegerOutput
        Object reply = execute(new IntegerOutput<>(ByteArrayCodec.INSTANCE),
                List.of(bytes("VISMEMBER"), bytes(key), bytes(member)));
        return reply instanceof Long n && n == 1;
    }

    /**
     * 【文章 27-7】VEMB：读回成员向量。
     * 语法：VEMB key member → 分量数组。RESP2 下每个分量是
     * 批量字符串（float 的文本形态），RESP3 下才是 double 类型——
     * 本平台 Lettuce 强制 RESP2（兼容内嵌 5.0），故按字符串解析
     * 再 parseFloat（防御式：两种回复形态都能消化）。
     * 量化注意：默认存储经过 Q8 量化时读回值与写入值有微小
     * 量化误差（断言用 delta 容差而非精确相等）。
     */
    public float[] embedding(String key, String member) {
        // VEMB 回复分量数组（RESP2 每分量是 bulk 文本）→ ArrayOutput
        Object reply = execute(new ArrayOutput<>(ByteArrayCodec.INSTANCE),
                List.of(bytes("VEMB"), bytes(key), bytes(member)));
        if (!(reply instanceof List<?> items)) {
            return new float[0];
        }
        float[] vector = new float[items.size()];
        for (int i = 0; i < items.size(); i++) {
            vector[i] = Float.parseFloat(str(items.get(i)));
        }
        return vector;
    }

    /**
     * 【文章 27-7】VDIM：向量维度。语法：VDIM key → 整数维度。
     * 所有成员共享同一维度——VADD 维度不一致直接报错，
     * HNSW 图的距离计算要求空间维度统一。
     * ★空键语义（云 8.2.13 实测校正）：VDIM 对不存在的键报
     * "ERR key does not exist"（并非回 0）——首跑 vsim 测试尾部
     * 探幽灵键就炸在这里。本方法对外契约保持"空键返回 0"：
     * 先 EXISTS 归一化（不存在直接回 0，不发 VDIM），调用方
     * 无需感知服务端报错分支；存在才发 VDIM 取真实维度。
     */
    public long dimension(String key) {
        // 空键归一化：8.2 的 VDIM 对不存在键报错，先 EXISTS 探路
        if (!Boolean.TRUE.equals(redis.hasKey(key))) {
            return 0;
        }
        // VDIM 回复整数维度 → IntegerOutput
        Object reply = execute(new IntegerOutput<>(ByteArrayCodec.INSTANCE),
                List.of(bytes("VDIM"), bytes(key)));
        return reply instanceof Long n ? n : 0;
    }

    /**
     * 【文章 27-7】VREM：删除成员。语法：VREM key member →
     * 整数 1=删除成功/0=成员不存在。HNSW 图删点是"标记删除+
     * 后台修复连边"，删除后搜索不再命中该成员。
     */
    public long remove(String key, String member) {
        // VREM 回复整数 1/0 → IntegerOutput
        Object reply = execute(new IntegerOutput<>(ByteArrayCodec.INSTANCE),
                List.of(bytes("VREM"), bytes(key), bytes(member)));
        return reply instanceof Long n ? n : 0;
    }

    /**
     * 【文章 27-7】原生执行通道：三参 execute(cmd, 显式 CommandOutput, args)
     * 统一入口。命令名与参数原样发给服务端——绕过模板的命令枚举
     * （3.5 未收录 VectorSet 族）；显式 Output 绕过 LettuceConnection$TypeHints
     * 的默认 ByteArrayOutput（整数回复抛异常/数组回复丢元素，陷阱详见
     * Redis60Demo 类头第四问）。getDelegate() 剥掉 StringRedisTemplate 的
     * DefaultStringRedisConnection 装饰（或 close-suppressing 代理）取原生
     * LettuceConnection（三参 execute 是它的扩展，RedisConnection 接口未声明）。
     * 回复由调用方按 RESP2 形态防御解析：IntegerOutput→Long、
     * ArrayOutput→List（bulk 元素 byte[]/整数元素 Long/嵌套 List）。
     */
    private Object execute(CommandOutput<byte[], byte[], ?> output, List<byte[]> args) {
        return redis.execute((RedisCallback<Object>) connection ->
                ((LettuceConnection) ((DecoratedRedisConnection) connection).getDelegate())
                        .execute(str(args.get(0)), output,
                                args.subList(1, args.size()).toArray(new byte[0][])));
    }

    /** 【文章 27-7】UTF-8 字节化：命令与参数统一编码入口 */
    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    /**
     * 【文章 27-7】回复防御转换：原生通道 bulk 回复是 byte[]，
     * 状态/整数回复可能是 String/Long——统一转字符串再解析，
     * 绝不裸 cast（ClassCastException 是原生通道第一大坑）。
     */
    private static String str(Object reply) {
        if (reply instanceof byte[] raw) {
            return new String(raw, StandardCharsets.UTF_8);
        }
        return String.valueOf(reply);
    }
}