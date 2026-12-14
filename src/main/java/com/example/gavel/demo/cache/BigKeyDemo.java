package com.example.gavel.demo.cache;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.Map;

/**
 * 【文章 27-10】大 key 治理：Hash 分片拆分 + UNLINK/DEL 删除对照。
 *
 * <p>四问框架：
 * <ul>
 *   <li><b>为什么用 Redis（却要治理大 key）</b>：Redis 快在"单命令操作小对象"。
 *       一个 Hash 装百万字段就成了大 key：HGETALL 一次拉全量撑爆输出缓冲区、
 *       DEL 同步释放百万 entry 阻塞主线程数百毫秒、集群模式单分片内存倾斜。
 *       治理思路不是弃用 Redis，而是把大对象拆成多个小键，
 *       让每条命令回到 O(1)/O(小批量) 的舒适区。</li>
 *   <li><b>利用 Redis 的什么性质</b>：① 键空间水平拆分——分片键各自独立，
 *       集群模式下散落不同槽位，内存与负载均摊；② UNLINK 异步释放——
 *       键空间摘除同步 O(1)，内存回收丢给后台线程，主线程零阻塞；
 *       ③ Hash 小对象编码（listpack）——分片后每片字段少，
 *       内存编码更紧凑（大 Hash 退化为 hashtable 编码，内存翻倍）。</li>
 *   <li><b>怎么实现</b>：shardKey = baseKey + ":shard:" + (field.hashCode() 取模片数)，
 *       同一字段恒落同一片（哈希定位，读写一致）；写入/读取按片路由。
 *       删除对照：构造两个等大大 Hash，分别 DEL 与 UNLINK 计时——
 *       DEL 耗时含同步内存释放，UNLINK 只含摘链，差值即主线程被阻塞的时间。</li>
 *   <li><b>同等或更优替代</b>：Redis 7.4 字段级 TTL（HEXPIRE）能让大 Hash
 *       的冷字段自动过期瘦身，是更优的增量治理（云侧 8.2 支持，
 *       内嵌 5.0.14 不支持，测试需 @RequiresRedisVersion("7.4") 守卫）；
 *       但"存量超大 Hash 的删除"仍必须 UNLINK。按业务维度垂直拆分
 *       （如按日期分键）比哈希取模更利于范围清理，边界是字段路由规则要可推导。</li>
 * </ul>
 *
 * <p>语法机制：Math.floorMod 而非 %——hashCode 可能为负，
 * 负数 % 片数得负索引拼出不存在的片键；floorMod 保证 [0, shards) 恒成立。
 * 演示类顶层类名以 Demo 结尾（命名纪律）。
 */
@Component
public class BigKeyDemo {

    /** 字符串模板：Hash 字段/值都是字符串，观察原始形态最直观 */
    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 27-10】构造器注入：单依赖 final 不可变 */
    public BigKeyDemo(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 27-10】分片键计算：baseKey:shard:N，N = floorMod(field.hashCode(), shards)。
     *
     * <p>为什么用哈希取模而非轮询：读写必须能"由字段名直接推出所在片"——
     * 轮询分配需要额外元数据记录"字段在哪片"，元数据本身又成大 key。
     * 哈希定位零元数据，代价是片间字段数不完全均匀（可接受）。
     */
    public String shardKey(String baseKey, String field, int shards) {
        return baseKey + ":shard:" + Math.floorMod(field.hashCode(), shards);
    }

    /**
     * 【文章 27-10】分片写入：把整份字段表按路由规则拆写多个小 Hash。
     *
     * <p>业务作用：如"全场拍品浏览计数"原本一个百万字段大 Hash，
     * 拆 16 片后每片约 6 万字段，HGETALL 单片、DEL 单片都不再是灾难。
     * 逐片 putAll：每片一条 HMSET，命令粒度小、输出缓冲压力平滑。
     */
    public void writeSharded(String baseKey, Map<String, String> fieldValues, int shards) {
        Map<String, Map<String, String>> byShard = new HashMap<>();
        fieldValues.forEach((field, value) ->
                byShard.computeIfAbsent(shardKey(baseKey, field, shards), k -> new HashMap<>())
                        .put(field, value));
        byShard.forEach((key, entries) -> stringRedisTemplate.opsForHash().putAll(key, entries));
    }

    /**
     * 【文章 27-10】分片读取：由字段名路由到所在片，HGET 单字段 O(1)。
     * 对比大 Hash 时代"为取一个字段被迫 HGETALL 全量"的网络与内存浪费。
     */
    public String readSharded(String baseKey, String field, int shards) {
        Object value = stringRedisTemplate.opsForHash().get(shardKey(baseKey, field, shards), field);
        return value == null ? null : value.toString();
    }

    /**
     * 【文章 27-10】删除对照：构造两个等大大 Hash，DEL 与 UNLINK 各计时。
     *
     * <p>原理讲透：DEL 在主线程内同步释放对象内存——百万元素的 dict
     * 逐 entry free 耗时数百毫秒，期间所有其他命令排队（自造阻塞）；
     * UNLINK 只做键空间摘链（O(1)），把整棵对象树丢给后台线程惰性释放，
     * 主线程立即服务下一条命令。返回两耗时供测试/观察对比。
     *
     * <p>参数规模：2 万字段 × 200 字符 ≈ 4MB/键——足以让 DEL 与 UNLINK
     * 的耗时差在毫秒级可见，又不至于吃满内嵌实例 128MB 内存上限。
     */
    public long[] compareDelVsUnlink(String delKey, String unlinkKey) {
        Map<String, String> big = new HashMap<>();
        String padding = "x".repeat(200);
        for (int i = 0; i < 20_000; i++) {
            big.put("field:" + i, padding);
        }
        stringRedisTemplate.opsForHash().putAll(delKey, big);
        stringRedisTemplate.opsForHash().putAll(unlinkKey, big);

        long start = System.nanoTime();
        stringRedisTemplate.delete(delKey);
        long delNanos = System.nanoTime() - start;

        start = System.nanoTime();
        stringRedisTemplate.unlink(unlinkKey);
        long unlinkNanos = System.nanoTime() - start;

        return new long[]{delNanos, unlinkNanos};
    }
}