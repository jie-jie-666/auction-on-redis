package com.example.gavel.scenario;

import com.example.gavel.common.RedisKeyConstants;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 【文章 27-3】场次拍品索引读端（List 结构）：SESSION_INDEX 的消费侧。
 *
 * <p>四问框架：
 * <ol>
 *   <li><b>解决什么问题</b>：场次详情页要按上架顺序展示"本场全部拍品 id"。
 *       M1 缓存模块把拍品 id 序列写入 SESSION_INDEX+sessionId（List），
 *       本服务是读端：整表取回、分页切片、长度维护。</li>
 *   <li><b>不用会怎样</b>：每次进场次页都 SELECT ... WHERE session_id=?
 *       走数据库，开场瞬间高频读压库；List 的 LRANGE 是纯内存切片，
 *       微秒级返回。没有索引缓存，数据库成为场次页的单点瓶颈。</li>
 *   <li><b>替代方案（只列同等或更优）</b>：MySQL 本身（idx_lot_session
 *       索引支撑）在一致性上更优——它是事实源，Redis 是读加速投影，
 *       拍品上下架必须同步重建索引（M1 职责）。ZSet 在"按权重排序"
 *       场景更优，但场次索引只需保持上架顺序，List 的有序性天然吻合
 *       且内存更省（quicklist：listpack 节点串成的双向链表）。</li>
 *   <li><b>利用 Redis 什么性质 / 适用边界</b>：List 底层 quicklist，
 *       两端操作 O(1)，按下标切片 LRANGE O(S+N)（S 起点偏移、N 元素数）。
 *       读端纪律：LRANGE 0 -1 全量取回只用于小列表（单场拍品几十件）；
 *       大列表必须分页（LRANGE start stop），否则一次回传几百 MB
 *       阻塞服务端输出缓冲区。LTRIM 保留指定区间、其余裁掉——
 *       索引长度失控时（异常重复写入）用它收敛，O(N) 但只发生在维护动作。
 *       边界：本服务只读+裁剪，绝不 LPUSH/RPUSH——写入端归 M1，
 *       读写分工防止两个模块各自维护顺序造成索引漂移。</li>
 * </ol>
 *
 * <p>语法机制：range(key, start, stop) 即 LRANGE，闭区间、支持负下标
 * （-1 = 最后一个元素）；leftTrim(key, start, stop) 即 LTRIM，
 * 保留 [start, stop] 区间。size(key) 即 LLEN O(1)（quicklist 维护总长计数）。
 */
@Service
public class SessionIndexService {

    /** 字符串模板：索引成员是 lotId 文本，纯字符串读写 */
    private final StringRedisTemplate redis;

    /** 索引键前缀：生产 = RedisKeyConstants.SESSION_INDEX（gavel:session:index:） */
    private final String sessionIndexPrefix;

    /** 【文章 27-3】生产构造器：键前缀委托冻结常量 */
    @Autowired
    public SessionIndexService(StringRedisTemplate redis) {
        this(redis, RedisKeyConstants.SESSION_INDEX);
    }

    /** 【文章 27-3】全参构造器：测试注入 TEST_PREFIX 命名空间 */
    public SessionIndexService(StringRedisTemplate redis, String sessionIndexPrefix) {
        this.redis = redis;
        this.sessionIndexPrefix = sessionIndexPrefix;
    }

    /**
     * 【文章 27-3】整场拍品 id（LRANGE 0 -1）。
     * 返回 List&lt;String&gt; 保持 List 顺序（M1 写入顺序即展示顺序）。
     * 键不存在返回空 List 而非 null——Spring 模板对不存在的键
     * 返回空集合，调用方无需判 null（空场次/未预热都走空列表分支）。
     */
    public List<String> lotIds(long sessionId) {
        List<String> ids = redis.opsForList().range(sessionIndexPrefix + sessionId, 0, -1);
        return ids == null ? List.of() : ids;
    }

    /**
     * 【文章 27-3】索引长度（LLEN）。O(1)：quicklist 头尾指针与
     * 节点计数维护总长，无需遍历。页面"本场 N 件拍品"徽标专用。
     */
    public long lotCount(long sessionId) {
        Long size = redis.opsForList().size(sessionIndexPrefix + sessionId);
        return size == null ? 0 : size;
    }

    /**
     * 【文章 27-3】分页切片（LRANGE start stop）。
     * 语法：page 从 0 起，start = page*size，stop = start+size-1（闭区间）。
     * stop 越界不报错——Redis 自动夹到最后一个元素，尾页天然短于 size。
     * 业务：场次页懒加载，首屏只取前 20 件，滚动再取下一页。
     */
    public List<String> lotIdPage(long sessionId, int page, int size) {
        long start = (long) page * size;
        List<String> ids = redis.opsForList()
                .range(sessionIndexPrefix + sessionId, start, start + size - 1);
        return ids == null ? List.of() : ids;
    }

    /**
     * 【文章 27-3】长度维护（LTRIM 0 keep-1）。
     * 业务：索引异常膨胀（重复预热等事故）时裁掉尾部多余元素，
     * 保留头部 keep 个。
     * ★keep ≤ 0 必须特判清空：直接算 keep-1 会得到 -1，而
     * LTRIM 0 -1 是"全量保留"（-1 表示最后一个元素）——语义恰好相反，
     * 这是区间命令最经典的边界翻车点。清空用 LTRIM 1 0：
     * start &gt; stop 的区间结果为空列表，键随之被服务端删除
     * （空集合不占键空间），比 DEL 更贴合"裁剪到 0 个"的语义连续性。
     * 返回裁剪后的实际长度，调用方据此审计裁掉了多少。
     */
    public long trimTo(long sessionId, long keep) {
        String key = sessionIndexPrefix + sessionId;
        if (keep <= 0) {
            redis.opsForList().trim(key, 1, 0);
        } else {
            redis.opsForList().trim(key, 0, keep - 1);
        }
        return lotCount(sessionId);
    }
}