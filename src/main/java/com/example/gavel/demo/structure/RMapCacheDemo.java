package com.example.gavel.demo.structure;

import org.redisson.api.RMapCache;
import org.redisson.api.RMapCacheNative;
import org.redisson.api.RSetCache;
import org.redisson.api.RedissonClient;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

/**
 * 【文章 27-9】带过期的 Map/Set 三路线对照：RMapCache vs RMapCacheNative vs RSetCache。
 *
 * <p>四问框架：
 * <ol>
 *   <li><b>解决什么问题</b>：Hash/Set 整体 TTL（EXPIRE key）只能"整键一起死"，
 *       而业务要"每个字段/成员各自过期"——如拍品详情缓存里不同字段
 *       新鲜度不同、临时黑名单成员各自解禁。Redis 7.4 之前服务端没有
 *       字段级 TTL 命令，Redisson 用客户端方案补位；7.4 起 HEXPIRE 族
 *       让服务端原生支持。</li>
 *   <li><b>不用会怎样</b>：整键 TTL 一刀切——要么全部字段陪葬（缓存
 *       命中率暴跌），要么永不过期（脏数据堆积）；自己拆成 N 个
 *       String 键模拟字段 TTL，键数爆炸且失去 Hash 的内存紧凑性。</li>
 *   <li><b>替代方案（只列同等或更优）</b>：Redis 7.4+ 原生 HEXPIRE 族
 *       （服务端字段级 TTL；HSETEX/HGETEX/HGETDEL 融合命令是 8.0.0
 *       新增，见 Redis80Demo）在可靠性上更优——过期由服务端
 *       惰性+周期删除保证，不依赖任何客户端存活；RMapCache 的
 *       客户端驱逐在"所有客户端都下线"时过期字段滞留（无人执行
 *       驱逐任务），这是它的固有边界。RMapCacheNative 正是 Redisson
 *       对原生 HEXPIRE 的封装，7.4+ 环境应优先选它。</li>
 *   <li><b>利用 Redis 什么性质 / 适用边界</b>：RMapCache 底层 =
 *       Hash 本体 + 两个辅助 ZSet（timeout 集 score=过期时刻、
 *       idle 集 score=最后访问时刻）+ 客户端 EvictionScheduler
 *       定时任务扫描到点字段执行 HDEL——利用 ZSet 按 score 有序
 *       找"已到期"成员，过期语义完全在客户端实现，服务端只见
 *       普通 Hash/ZSet 命令（所以 5.0 也能跑）。RMapCacheNative
 *       底层 = HEXPIRE 命令 + listpackex 编码（7.4 实测：小 Hash
 *       带字段 TTL 时 OBJECT ENCODING 从 listpack 变 listpackex，
 *       每个 listpack 条目尾部追加过期时间戳，仍是紧凑连续内存）。
 *       RSetCache 同 RMapCache 思路（Set + timeout ZSet + 客户端驱逐）。
 *       边界：客户端路线的键必须始终经 Redisson API 读写——
 *       用原生 HSET 绕过辅助 ZSet 登记，该字段永不过期。</li>
 * </ol>
 *
 * <p>演示类形态：纯 POJO 服务（无 Spring 注解），测试手动实例化并
 * 注入 TEST_PREFIX 命名空间键——对照演示不进生产容器，不启动
 * 驱逐调度线程污染共享实例。版本守卫在镜像测试上标注：
 * RMapCache/RSetCache 路线 5.0 可跑，Native 路线 @RequiresRedisVersion("7.4")。
 */
public class RMapCacheDemo {

    /** Redisson 客户端：三种带过期对象都从它获取 */
    private final RedissonClient redisson;

    /** 【文章 27-9】构造器注入：单依赖，测试传容器里的 RedissonClient */
    public RMapCacheDemo(RedissonClient redisson) {
        this.redisson = redisson;
    }

    /**
     * 【文章 27-9】路线一：RMapCache 客户端字段 TTL（5.0 即可用）。
     * 语法：getMapCache(name).put(field, value, ttl, unit)——
     * 一次调用背后是 Lua 脚本原子完成 HSET + 辅助 ZSet 登记
     * （timeout 集 ZADD score=now+ttl），并唤醒 EvictionScheduler。
     * 返回该字段的旧值（无则 null），与 Map.put 语义一致。
     * 过期执行：调度任务周期扫描 timeout ZSet 到点成员 → HDEL +
     * ZREM，读路径也会惰性判断（读到已过期字段先删再返回 null）。
     */
    public String putClientTtl(String key, String field, String value, Duration ttl) {
        RMapCache<String, String> cache = redisson.getMapCache(key);
        return cache.put(field, value, ttl.toMillis(), TimeUnit.MILLISECONDS);
    }

    /**
     * 【文章 27-9】路线一剩余 TTL 查询：remainTimeToLive(field)。
     * 返回值语义（Redisson 约定）：正数=剩余毫秒；-1=字段存在但
     * 未设 TTL；-2=字段不存在。底层读 timeout ZSet 的 score 换算。
     */
    public long clientTtlRemaining(String key, String field) {
        RMapCache<String, String> cache = redisson.getMapCache(key);
        return cache.remainTimeToLive(field);
    }

    /**
     * 【文章 27-9】路线二：RMapCacheNative 服务端字段 TTL（≥7.4）。
     * 语法：getMapCacheNative(name).put(field, value, Duration)——
     * 底层是 Lua 脚本原子组合 HSET 写值 + HPEXPIRE 设字段 TTL
     * （Redisson 3.52.0 字节码实证；HSETEX 融合命令是 8.0.0 新增，
     * 7.4 只有 HEXPIRE 族 9 命令，本封装未用 HSETEX），
     * 过期由服务端惰性+周期删除保证，客户端下线也不影响。
     * 小 Hash 触发 listpackex 编码：listpack 条目尾追加过期时间，
     * 内存依旧紧凑（对照 7.4 之前"字段 TTL 只能拆键"的窘境）。
     * ★5.0 内嵌实例上调用必然报错（unknown command），镜像测试
     * 用 @RequiresRedisVersion("7.4") 守卫，T3 云端补测。
     */
    public String putNativeTtl(String key, String field, String value, Duration ttl) {
        RMapCacheNative<String, String> cache = redisson.getMapCacheNative(key);
        return cache.put(field, value, ttl);
    }

    /**
     * 【文章 27-9】路线二剩余 TTL：底层 HTTL key FIELDS 1 field
     * （7.4 新增，毫秒级返回字段剩余寿命），-1/-2 语义同上。
     */
    public long nativeTtlRemaining(String key, String field) {
        RMapCacheNative<String, String> cache = redisson.getMapCacheNative(key);
        return cache.remainTimeToLive(field);
    }

    /**
     * 【文章 27-9】路线二撤销字段 TTL：clearExpire(field) 底层
     * HPERSIST key FIELDS 1 field——字段转为永久（值保留），
     * 返回是否真的撤销了（字段本无 TTL 时 false）。
     * 业务对照：临时封禁提前解禁 = 撤销该成员的过期。
     */
    public boolean nativeClearExpire(String key, String field) {
        RMapCacheNative<String, String> cache = redisson.getMapCacheNative(key);
        return Boolean.TRUE.equals(cache.clearExpire(field));
    }

    /**
     * 【文章 27-9】路线三：RSetCache 成员级 TTL（客户端路线，5.0 可用）。
     * 语法：getSetCache(name).add(value, ttl, unit)——Set 本体 SADD
     * + timeout ZSet 登记，Lua 原子；到点由 EvictionScheduler SREM。
     * 业务对照：限时标签/临时白名单——每个成员各自到期移除，
     * 集合整体长存。返回是否新增成员（Set 语义：重复 add 返回
     * false 但会刷新 TTL）。
     */
    public boolean setCacheAdd(String key, String value, Duration ttl) {
        RSetCache<String> cache = redisson.getSetCache(key);
        return cache.add(value, ttl.toMillis(), TimeUnit.MILLISECONDS);
    }

    /**
     * 【文章 27-9】RSetCache 当前成员数：size() 读 Set 本体 SCARD
     * （已到期但尚未被驱逐任务清理的成员可能短暂计入——客户端
     * 驱逐是周期性的，读路径 contains 会惰性过滤，这是与原生
     * 服务端过期的精度差异，注释留痕）。
     */
    public int setCacheSize(String key) {
        RSetCache<String> cache = redisson.getSetCache(key);
        return cache.size();
    }
}