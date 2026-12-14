package com.example.gavel.util;

import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 【文章 27-16】SCAN 游标清理工具：按模式渐进遍历 + UNLINK 异步批删。
 *
 * <p>四问框架：
 * <ul>
 *   <li><b>为什么用 Redis（的命令纪律）</b>：运维清理（如清某批次预热键、
 *       测试残留键）必须遍历键空间。KEYS pattern 是 O(N) 全量阻塞——
 *       Redis 单线程执行命令期间所有其他请求排队，百万键规模下
 *       KEYS 一次卡数百毫秒，生产等于自造故障（云侧已禁用 KEYS）。
 *       SCAN 是 O(1) 渐进游标：每次只遍历一小批，命令间隙其他请求正常执行。</li>
 *   <li><b>利用 Redis 的什么性质</b>：① SCAN 游标语义——返回新游标+本批键，
 *       游标回 0 即完成，遍历期间新增/删除的键不保证可见但保证"全程存在的键
 *       至少返回一次"（可能重复，调用方按需去重）；② UNLINK 异步释放——
 *       键从键空间摘除是同步 O(1)，大对象的内存回收丢给后台线程，
 *       对比 DEL 同步释放大 Hash 会阻塞主线程。</li>
 *   <li><b>怎么实现</b>：redisTemplate.scan(ScanOptions.MATCH pattern COUNT 500)
 *       返回 Cursor（内部封装 SCAN 游标循环），逐键收集；删除按批 UNLINK。
 *       COUNT 500 是每批工作量提示（非精确条数）——太小往返次数多，
 *       太大单批耗时长，500 是吞吐与平滑的折中（与 TestKeyCleanup 同纪律）。</li>
 *   <li><b>同等或更优替代</b>：键设计时带业务批次号/日期段，清理直接
 *       按已知键名 DEL（免遍历）是更优方向——本工具服务于"键名不可枚举"
 *       的兜底场景。严禁 FLUSHDB/FLUSHALL：无差别清库会毁掉其他业务数据，
 *       共享实例上等于事故。Redis 7.4 的 HEXPIRE 等字段级过期能减少
 *       大 Hash 清理需求，但键级清理仍离不开 SCAN。</li>
 * </ul>
 *
 * <p>语法机制：Cursor 实现 Closeable，必须 try-with-resources——
 * 不关闭会泄漏服务端游标状态；Spring Data Redis 的 scan 在模板层
 * 自动处理游标迭代与反序列化，调用方只见键流。
 */
@Component
public class ScanCleanupUtil {

    /** 每批遍历工作量提示：与 TestKeyCleanup 同值，全平台清理纪律一致 */
    private static final long SCAN_COUNT = 500L;

    /** 主力模板：scan/unlink 都经它（键字符串序列化，模式匹配可读键名） */
    private final RedisTemplate<String, Object> redisTemplate;

    /** 【文章 27-16】构造器注入：单依赖 final 不可变 */
    public ScanCleanupUtil(RedisTemplate<String, Object> redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    /**
     * 【文章 27-16】按模式收集键：SCAN MATCH pattern COUNT 500 完整遍历。
     *
     * <p>业务作用：清理前的"看看有哪些键"——先收集后决策，
     * 避免误删（运维纪律：删除前必须能列出将被删除的清单）。
     * 返回 List 可能含重复（SCAN 语义保证），调用方按需 Set 去重。
     */
    public List<String> scanKeys(String pattern) {
        List<String> keys = new ArrayList<>();
        ScanOptions options = ScanOptions.scanOptions().match(pattern).count(SCAN_COUNT).build();
        try (Cursor<String> cursor = redisTemplate.scan(options)) {
            while (cursor.hasNext()) {
                keys.add(cursor.next());
            }
        }
        return keys;
    }

    /**
     * 【文章 27-16】按模式清理键：SCAN 收集 + UNLINK 批删，返回删除数。
     *
     * <p>为什么 UNLINK 而非 DEL：清理目标可能含大 Hash/大 List，
     * DEL 同步释放百万元素的内存会阻塞主线程数百毫秒；
     * UNLINK 把回收丢给后台线程，主线程只做 O(1) 摘链。
     * 分批 UNLINK（每批≤SCAN_COUNT）而非一次全量：单命令参数过多
     * 会撑大输出缓冲区，分批让服务端压力平滑。
     *
     * <p>幂等性：重复执行第二次删除数为 0——清理工具必须可安全重跑。
     */
    public long cleanupByPattern(String pattern) {
        List<String> keys = scanKeys(pattern);
        long deleted = 0;
        for (int from = 0; from < keys.size(); from += (int) SCAN_COUNT) {
            List<String> batch = keys.subList(from, Math.min(from + (int) SCAN_COUNT, keys.size()));
            Long unlinked = redisTemplate.unlink(batch);
            deleted += unlinked == null ? 0 : unlinked;
        }
        return deleted;
    }
}