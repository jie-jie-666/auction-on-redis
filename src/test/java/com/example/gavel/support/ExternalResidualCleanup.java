package com.example.gavel.support;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 【任务30】external 跨轮残留退出清理：JVM 内不可删的键，退出时定向清。
 *
 * <p>═══ 隔离缺口根因（证据报告 §8.7 实测） ═══
 * 云 db15 复跑后残留 142 键，其中两类不带 gavel:test:&lt;runId&gt;: 前缀，
 * TestKeyCleanup 的前缀 SCAN 扫不到，成为跨轮 churn 源：
 * <ul>
 *   <li><b>redisson_unlock_latch:*</b>（实测 129 个）：容器内 DelayQueueService
 *       的 @Scheduled(fixedDelay=1000) pollScheduled 每秒 tryLock(0,10s)，
 *       Redisson 每次加锁都建解锁通知 latch 键（生产前缀 gavel:delay:poll:lock
 *       派生）。后台任务与 JVM 同生命周期，任何 @AfterAll 时点删它都会与
 *       下一秒的 poller 竞态——只能在退出时清。短命键本有 TTL 会自然过期，
 *       退出清理是把「自然过期窗口内的残留」也归零，复跑起点恒干净。</li>
 *   <li><b>gavel:bloom:lot 与 {gavel:bloom:lot}:config</b>：共享单例
 *       LotCacheService 的 bloomReady 标志与位图必须同生命周期——JVM 内
 *       删位图后续类不会重新 tryInit，contains 全假误拒真实拍品（纪律见
 *       LotCacheServiceTest 类注释）。所以 JVM 内刻意不删，跨轮残留由
 *       本钩子在进程退出时定向清：彼时所有测试已完毕，无活跃持有者。</li>
 *   <li><b>{gavel:test:&lt;runId&gt;:rr:*}:permits/:value</b>（任务33，实测×10
 *       持久残留）：RRateLimiter 的许可计数键。双重逃逸：①Redisson 给
 *       限流器名加 {} hash-tag 包裹（集群槽位路由用），实际键首字符是
 *       '{'，TestKeyCleanup 的 gavel:test:&lt;runId&gt;:* 前缀 SCAN 扫不到；
 *       ②无 TTL——Redisson Lua 源码实证：仅当 keepAliveTime&gt;0 或配置
 *       Hash 自身有 TTL 时才给 permits/value 键 pexpire，测试用
 *       trySetRate 不设 keepAliveTime，两键永不过期。故纳入退出钩子
 *       按模式定向清，db15 无需手工 UNLINK 即归零。</li>
 *   <li><b>redisson__execute_task_once_latch:*</b>（任务33 可选低优先）：
 *       Redisson 一次性任务的瞬态门闩，实测约 6 分钟内自消；登记是
 *       保险丝——把自然过期窗口内的残留也归零，复跑起点恒干净。
 *       对比：gavel:delay:poll:lock 不登记——生产语义键，tryLock 显式
 *       10s lease 自消，且持锁中删锁键有 IllegalMonitorStateException
 *       风险（解锁时锁已不在），退出时点 poller 可能仍在最后一轮。</li>
 * </ul>
 *
 * <p>═══ 为什么退出时删是安全的 ═══
 * shutdown hook 与 Spring context close 并发无序，但退出时点已无测试在跑：
 * latch 键只是 Redisson 解锁通知的辅助结构，tryLock(0) 非阻塞无等待者，
 * pub/sub 唤醒走频道不依赖 latch 键存在——即使 poller 最后一轮仍在跑也无害；
 * bloom 位图在退出时已无读方。清理走 RespClient 裸 RESP（独立 socket），
 * 不依赖可能正在关闭的 Spring 连接工厂。
 *
 * <p>═══ 作用域纪律 ═══
 * 仅 external 模式注册钩子（isExternalMode 判定）：本地内嵌 Redis 随进程
 * 销毁，键空间天然归零，无需清理。登记是幂等 Set 操作，多个测试类重复
 * 登记同一键只清一次；钩子 CAS 只注册一次。清理失败静默记 stderr——
 * 退出阶段的清理异常不应改变 JVM 退出码、干扰测试结果。
 */
public final class ExternalResidualCleanup {

    /** 精确键名登记（去重保序）：bloom 位图/config 等完整键名 */
    private static final Set<String> EXIT_KEYS = new LinkedHashSet<>();

    /** SCAN MATCH 模式登记：latch/rr 限流键族等带随机后缀或 hash-tag 包裹的键族 */
    private static final Set<String> EXIT_PATTERNS = new LinkedHashSet<>();

    /** 钩子只注册一次：CAS 抢占，防多测试类重复 addShutdownHook */
    private static final AtomicBoolean HOOK_REGISTERED = new AtomicBoolean();

    static {
        // 默认登记 latch 键族：后台 poller 的 churn 源与具体测试类无关，
        // 设施加载即登记，不依赖任何测试类显式调用
        registerPattern("redisson_unlock_latch:*");
        // 【任务33】rr 限流键族：{} hash-tag 包裹逃逸 runId 前缀 SCAN，
        // 且无 TTL 永不过期（根因详见类注释）。设施级登记覆盖任何
        // 测试类建的 rr 键，防未来新增限流测试遗漏登记；
        // '{' 在 Redis glob 里是普通字符，模式字面匹配键首花括号
        registerPattern("{gavel:test:*:rr:*");
        // 【任务33 可选】一次性任务瞬态门闩：本会自消，登记只为把
        // 自然过期窗口内的残留也归零（UNLINK 不存在键返回 0，幂等无害）
        registerPattern("redisson__execute_task_once_latch:*");
    }

    /** 【任务30】工具类禁实例化 */
    private ExternalResidualCleanup() {
    }

    /** 【任务30】登记一个精确键名：JVM 退出时 UNLINK（幂等，重复登记只清一次） */
    public static void registerKey(String key) {
        EXIT_KEYS.add(key);
        ensureHook();
    }

    /** 【任务30】登记一个 SCAN MATCH 模式：JVM 退出时渐进扫描 + UNLINK 批删 */
    public static void registerPattern(String pattern) {
        EXIT_PATTERNS.add(pattern);
        ensureHook();
    }

    /** 仅 external 模式注册退出钩子；本地内嵌随进程销毁，零操作 */
    private static void ensureHook() {
        if (!ExternalRedisGuard.isExternalMode()) {
            return;
        }
        if (HOOK_REGISTERED.compareAndSet(false, true)) {
            Runtime.getRuntime().addShutdownHook(
                    new Thread(ExternalResidualCleanup::cleanupAtExit, "external-residual-cleanup"));
        }
    }

    /**
     * 退出清理主逻辑：先 UNLINK 精确键，再逐模式 SCAN COUNT 500 + UNLINK
     * 批删（与 TestKeyCleanup 同款渐进纪律，严禁 KEYS/FLUSH）。坐标经
     * RedisCoordinates 解析——external 自动跟随云坐标 + 密码 + db15。
     */
    private static void cleanupAtExit() {
        try (RespClient client = new RespClient(RedisCoordinates.host(), RedisCoordinates.port(),
                RedisCoordinates.password(), RedisCoordinates.database())) {
            if (!EXIT_KEYS.isEmpty()) {
                List<String> args = new ArrayList<>();
                args.add("UNLINK");
                args.addAll(EXIT_KEYS);
                client.command(args.toArray(new String[0]));
            }
            for (String pattern : EXIT_PATTERNS) {
                String cursor = "0";
                do {
                    List<?> reply = (List<?>) client.command(
                            "SCAN", cursor, "MATCH", pattern, "COUNT", "500");
                    cursor = (String) reply.get(0);
                    List<?> keys = (List<?>) reply.get(1);
                    if (!keys.isEmpty()) {
                        List<String> args = new ArrayList<>();
                        args.add("UNLINK");
                        for (Object key : keys) {
                            args.add((String) key);
                        }
                        client.command(args.toArray(new String[0]));
                    }
                } while (!"0".equals(cursor));
            }
        } catch (Exception e) {
            // 退出阶段清理失败不干扰 JVM 退出：残留键多有 TTL 会自然过期，
            // 下一轮 TestKeyCleanup/本钩子仍会再清，静默记日志即可
            System.err.println("[external] 退出残留清理失败（不改变退出码）：" + e.getMessage());
        }
    }
}