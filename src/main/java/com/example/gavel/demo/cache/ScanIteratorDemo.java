package com.example.gavel.demo.cache;

import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 【文章 27-10】SCAN 替代 KEYS 正例：游标渐进遍历 + 去重收集。
 *
 * <p>与反例 KeysBlockingDemo 成对：那边讲透 KEYS 为什么阻塞单线程服务端
 * （O(N) 一口气扫完，期间所有请求排队），本类给出唯一正解的完整形态。
 * 生产清理工具 util.ScanCleanupUtil 是同一纪律的"收集+批删"应用。
 *
 * <p>四问框架：
 * <ul>
 *   <li><b>为什么用 Redis（的 SCAN 命令）</b>：运维/测试需要按模式遍历键空间
 *       （清理某批预热键、统计某层键数），但键空间可能百万级——
 *       遍历必须"分期执行"，不能一条命令占住服务端。SCAN 就是为此设计的
 *       渐进式迭代器：每次调用只处理一小批，命令间隙其他请求正常服务。</li>
 *   <li><b>利用 Redis 的什么性质</b>：① 游标语义——SCAN 返回"新游标+本批键"，
 *       游标回 0 即遍历完成，服务端无需为迭代保存会话状态（游标是位反转
 *       计数，无状态可恢复）；② 弱一致性保证——遍历期间新增/删除的键
 *       不保证可见，但<b>全程存在的键至少返回一次</b>（可能重复，
 *       所以收集端必须去重）；③ COUNT 是工作量提示而非精确条数——
 *       服务端按桶遍历，单批返回数会浮动，调用方不能假设"每批恰好 N 条"。</li>
 *   <li><b>怎么实现</b>：redisTemplate.scan(ScanOptions.MATCH pattern COUNT 500)
 *       返回 Cursor——模板层封装了"发 SCAN、解回复、推进游标"的循环，
 *       调用方只见键流；LinkedHashSet 收集去重（保序便于观察），
 *       try-with-resources 保证游标关闭。COUNT 500 与 TestKeyCleanup/
 *       ScanCleanupUtil 同值：太小往返次数多，太大单批耗时长，500 是折中。</li>
 *   <li><b>同等或更优替代</b>：键设计期带业务批次号/日期段，清理直接按
 *       已知键名 DEL（免遍历）是更优方向——SCAN 服务于"键名不可枚举"
 *       的兜底场景。Redis 7.4 字段级 TTL（HEXPIRE）能减少大 Hash 的
 *       清理需求，但键级遍历仍离不开 SCAN。严禁 FLUSHDB/FLUSHALL 替代：
 *       无差别清库在共享实例上等于事故。</li>
 * </ul>
 *
 * <p>语法机制：Cursor 实现 Closeable，不关闭会泄漏服务端游标状态
 * （虽然 SCAN 游标本身无状态，客户端缓冲与连接资源仍需释放）；
 * hasNext/next 是 Iterator 形态，模板内部按需拉取下一批——
 * 遍历一亿键也不会把一亿键一次装进客户端内存（分批流式）。
 */
@Component
public class ScanIteratorDemo {

    /** 每批工作量提示：与全平台清理纪律同值（TestKeyCleanup/ScanCleanupUtil） */
    private static final long SCAN_COUNT = 500L;

    /** 字符串模板：键名纯字符串，SCAN 模式匹配与收集最直观 */
    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 27-10】构造器注入：单依赖 final 不可变，禁字段注入 */
    public ScanIteratorDemo(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 27-10】按模式收集全部匹配键（去重）：SCAN 游标完整遍历。
     *
     * <p>业务作用：清理前的"看看有哪些键"——运维纪律要求删除前必须能
     * 列出将被删除的清单；也用于测试断言"某前缀下恰好有哪些键"。
     *
     * <p>为什么必须去重：SCAN 的弱一致性保证只承诺"全程存在的键至少
     * 返回一次"，rehash 期间同一键可能出现在多个批次——不去重会把
     * 键数统计虚高、批删清单重复。LinkedHashSet 一步完成去重+保序。
     *
     * <p>语法点：try-with-resources 关闭 Cursor；hasNext 触发下一批
     * SCAN 请求，游标回 0 且本批耗尽后 hasNext 返回 false，循环自然终止。
     */
    public Set<String> collectByPattern(String pattern) {
        Set<String> keys = new LinkedHashSet<>();
        ScanOptions options = ScanOptions.scanOptions().match(pattern).count(SCAN_COUNT).build();
        try (Cursor<String> cursor = stringRedisTemplate.scan(options)) {
            while (cursor.hasNext()) {
                keys.add(cursor.next());
            }
        }
        return keys;
    }

    /**
     * 【文章 27-10】按模式统计键数：收集去重后取 size。
     *
     * <p>为什么不用 DBSIZE：DBSIZE 是全库键数，无法按模式过滤；
     * 为什么不用 KEYS 数长度：KEYS 是生产禁手（见 KeysBlockingDemo）。
     * 统计是低频运维动作，SCAN 全量遍历的渐进成本完全可接受。
     */
    public long countByPattern(String pattern) {
        return collectByPattern(pattern).size();
    }
}