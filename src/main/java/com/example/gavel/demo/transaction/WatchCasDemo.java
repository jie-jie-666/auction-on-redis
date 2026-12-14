package com.example.gavel.demo.transaction;

import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.RedisOperations;
import org.springframework.data.redis.core.SessionCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 【文章 27-16】演进 Demo：WATCH+MULTI/EXEC 乐观 CAS——被改即废弃，重读重试直到提交。
 * （对照：Lua 脚本"不被插队"的悲观原子；WATCH 是 Redis 原生的乐观锁路线）
 *
 * <p>═══ 类头四问 ═══
 *
 * <p><b>① 为什么用它（不用会怎样）</b>：本类是<b>刻意保留的演进对照</b>，
 * 展示 Redis 原生事务的乐观锁形态。"读-改-写"复合操作若不保护，
 * 并发下丢失更新（两个客户端都读到 10、都写 11，两次自增只生效一次）。
 * WATCH 把被监视键变成"版本哨兵"：EXEC 时若键在 WATCH 之后被任何客户端
 * 改过，整个事务废弃（返回 nil），客户端重读最新值重试——乐观锁的
 * "冲突检测+重试"语义。不用它的代价：要么用 Lua 把逻辑压进脚本
 * （悲观原子，本模块主路线），要么裸读改写丢更新。WATCH 路线的价值：
 * 逻辑留在 Java 侧（可调试/可复用业务代码），Redis 只做冲突检测。
 *
 * <p><b>② 利用 Redis 的什么性质</b>：
 * <ul>
 *   <li><b>WATCH 键版本监视</b>：服务端记录被监视键的"最后修改时刻"，
 *       EXEC 前逐一比对——任何客户端（包括自己）的修改都会让事务废弃，
 *       检测粒度是键级，O(1) 开销；</li>
 *   <li><b>MULTI 命令入队</b>：事务内命令先入队不执行（回复 QUEUED），
 *       EXEC 时一次性顺序执行——入队期间其他客户端命令可穿插，
 *       但 EXEC 执行阶段不被插队；</li>
 *   <li><b>EXEC 的 nil 语义</b>：WATCH 检测到修改→EXEC 返回 nil
 *       （Spring/Lettuce 表现为 null 或空 List），这是"冲突废弃"的
 *       唯一信号，客户端必须据此重试而非当失败报错。</li>
 * </ul>
 *
 * <p><b>③ 怎么实现</b>：casIncrement 在 SessionCallback 内走
 * watch→get→干扰钩子→multi→set→exec 完整流程；exec 空/null 即冲突，
 * 循环重试（每次重新 watch+重读最新值）；提交成功返回实际尝试次数。
 * interference 钩子是教材注入点：测试用它模拟"读后被并发修改"，
 * 生产代码没有这个钩子（冲突来自真实并发）。
 *
 * <p><b>④ 同等或更优替代（只列同等或更好，附边界）</b>：
 * <ul>
 *   <li><b>Lua 脚本原子编排（更优，本模块主路线）</b>：读-比-写压进一个
 *       EVAL，不被插队、无重试风暴、一次往返——AtomicStockService/
 *       BidService 排行推进即此路线；WATCH 的边界：冲突高频时重试次数
 *       暴涨（活锁风险），且逻辑分散在客户端多次往返，延迟更高；</li>
 *   <li><b>分布式锁（同等偏悲观）</b>：SimpleRedisLock/RedissonLockService
 *       把整段临界区互斥，语义直观；读多写少且冲突罕见时 WATCH 更轻
 *       （无锁开销），冲突频繁时锁反而更稳（排队而非反复重试）；</li>
 *   <li><b>DB 事务+条件更新（持久正确性更优）</b>：状态必须落盘时
 *       DB CAS 是最终防线（demo.rate.DbCasStockDemo）。</li>
 * </ul>
 *
 * <p>═══ 三个必须讲清的细节 ═══
 * <ul>
 *   <li><b>WATCH 必须在 MULTI 之前、GET 之前</b>：先读后 watch 的窗口里
 *       键被改就检测不到——监视必须覆盖"读"这个动作本身；</li>
 *   <li><b>EXEC 空回复=冲突而非错误</b>：Lettuce 把 nil EXEC 表现为
 *       空 List（部分版本 null），两种形态都必须按"重试"处理，
 *       漏判会把冲突当成功，丢失更新回归；</li>
 *   <li><b>重试必须重读</b>：冲突后旧 base 值已失效，必须重新 watch+get
 *       拿最新值再算——拿旧值重试等于把别人的更新覆盖掉。</li>
 * </ul>
 *
 * <p>语法机制：SessionCallback 让 watch/multi/exec 绑定同一连接会话
 * （RedisTemplate.execute(SessionCallback) 保证会话内命令走同一连接，
 * 这是 WATCH 语义成立的前提——跨连接的 WATCH 与 EXEC 互不相认）；
 * 泛型 &lt;K,V&gt; 回调需 unchecked 转型到 &lt;String,String&gt;
 * （StringRedisTemplate 的序列化器决定实际类型，转型安全）；
 * multi 后的 set 回复是 null（QUEUED 语义），真实结果在 exec 的 List 里。
 */
@Component
public class WatchCasDemo {

    /** 唯一依赖：字符串模板（SessionCallback 会话绑定同一连接） */
    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 27-16】构造器注入：final 不可变 */
    public WatchCasDemo(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 27-16】乐观 CAS 自增：watch→读→（干扰）→事务写→冲突重试。
     *
     * <p>业务作用（演进对照）：把"读-改-写"用 Redis 原生乐观锁保护起来。
     * 无干扰一次提交（返回 1）；读后被改则首次 EXEC 废弃、重读重试
     * （返回≥2）。与 Lua 路线对照：同一正确性，不同的冲突处置哲学
     * （乐观检测重试 vs 悲观不被插队）。
     *
     * <p>语法机制：每次尝试都是完整新会话（重新 watch）——上一轮 EXEC
     * 废弃后 WATCH 自动解除，无需手工 UNWATCH；interference 在 get 之后
     * multi 之前执行（真实并发修改可能发生在任何时刻，这个位置是最典型的
     * 事故窗口）；maxAttempts 耗尽抛 IllegalStateException（活锁兜底，
     * 生产应转业务降级而非无限重试）。
     *
     * @param key         目标键（测试用 TestKeyCleanup 前缀键；值须为整数文本或不存在）
     * @param interference 干扰钩子：模拟"读后键被并发修改"（测试注入；无干扰传 () -&gt; {}）
     * @param maxAttempts 最大尝试次数（含首次，≥1）
     * @return 实际尝试次数（1=无冲突一次提交；≥2=发生冲突并重试成功）
     */
    public int casIncrement(String key, Runnable interference, int maxAttempts) {
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            Boolean committed = stringRedisTemplate.execute(new SessionCallback<Boolean>() {
                @SuppressWarnings("unchecked")
                @Override
                public <K, V> Boolean execute(RedisOperations<K, V> operations) throws DataAccessException {
                    // StringRedisTemplate 会话的实际类型是 <String,String>，转型安全
                    RedisOperations<String, String> ops = (RedisOperations<String, String>) operations;
                    // ① WATCH 先行：监视必须覆盖后面的 GET（先读后 watch 会漏检）
                    ops.watch(key);
                    // ② 读当前值：不存在按 0 起步（自增语义）
                    String current = ops.opsForValue().get(key);
                    long base = current == null ? 0L : Long.parseLong(current);
                    // ③ 干扰注入点：真实并发里别的客户端此刻改了键，
                    // WATCH 哨兵记下这次修改，EXEC 时事务将被废弃
                    interference.run();
                    // ④ MULTI 入队：后续命令不立即执行（QUEUED）
                    ops.multi();
                    ops.opsForValue().set(key, String.valueOf(base + 1));
                    // ⑤ EXEC：无冲突→顺序执行入队命令；WATCH 检测到修改→nil
                    List<Object> results = ops.exec();
                    // nil/空 List 都是冲突废弃信号（Lettuce 版本差异），必须都判
                    return results != null && !results.isEmpty();
                }
            });
            if (Boolean.TRUE.equals(committed)) {
                return attempt;
            }
            // 冲突废弃：下一轮循环重新 watch+重读最新值（旧 base 已失效）
        }
        // 重试预算耗尽：冲突高频下 WATCH 会活锁，生产应转 Lua/锁路线或降级
        throw new IllegalStateException("WATCH CAS 重试预算耗尽（maxAttempts=" + maxAttempts + "），键=" + key);
    }
}