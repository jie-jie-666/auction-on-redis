package com.example.gavel.lock;

import com.example.gavel.common.RedisScripts;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 【文章 27-12】【文章 27-16】【文章 29-8】手写分布式锁：SET NX PX 原子加锁 + 指数退避自旋 + Lua 比较并删除释放。
 * （本类释放路径执行共享 Lua 脚本 RedisScripts.COMPARE_AND_DEL_SCRIPT，故含 Lua 类三标注）
 *
 * <p>═══ 类头四问 ═══
 *
 * <p><b>① 为什么用它（不用会怎样）</b>：出价推进 current_price 是"读-比-写"三步
 * 复合操作——读当前价、校验新价更高、写回新价。多实例部署时，两个 JVM 里的线程
 * 可能同时读到 8000、各自校验 9000/9500 通过、先后写回，后写的 9000 覆盖 9500，
 * 高价凭空消失（丢失更新）。JDK 的 synchronized/ReentrantLock 只锁得住<b>本进程</b>
 * 的线程，跨进程互斥必须把"锁状态"放到所有实例都看得见的共享存储里——Redis 就是
 * 这个共享存储。不用分布式锁，拍卖成交价在并发下不可信，这是资损级事故。
 *
 * <p><b>② 利用 Redis 的什么性质</b>：
 * <ul>
 *   <li><b>单线程命令原子性</b>：Redis 逐条执行命令，SET key value NX PX ttl
 *       一条命令内完成"不存在才写入 + 设置过期"，两个客户端同时 SETNX 只有一个
 *       能成功——互斥的根基；</li>
 *   <li><b>TTL 自动过期</b>：持锁进程崩溃后锁不会永久残留，到期自动释放，
 *       不会把整个拍品锁死（防死锁的兜底）；</li>
 *   <li><b>EVAL 脚本原子性</b>：释放锁的"比较 value + 删除"两步在 Lua 脚本内
 *       作为一个命令执行，期间不被任何客户端插队（详见 RedisScripts 类注释）。</li>
 * </ul>
 *
 * <p><b>③ 怎么实现</b>：加锁 setIfAbsent(key, uuid, ttl)（底层 SET NX PX），
 * 成功返回持有者 UUID，失败返回 null；抢锁失败走"指数退避 + 随机抖动 + 上限次数"
 * 的自旋重试，而不是无间隔死循环；释放执行共享脚本
 * {@link RedisScripts#COMPARE_AND_DEL_SCRIPT}，value=自己的 UUID 才删，
 * 返回 1 成功 / 0 拒绝。
 *
 * <p><b>④ 同等或更优替代（只列同等或更好，附边界）</b>：
 * <ul>
 *   <li><b>Redisson RLock（同等偏优）</b>：看门狗自动续期解决"业务没做完锁先过期"，
 *       可重入、等待队列通知（非自旋，省 Redis QPS）。工程上更完备，
 *       本模块 RedissonLockService 即其封装；手写锁的价值是把原理摊开看清。</li>
 *   <li><b>etcd lease / ZooKeeper 临时顺序节点（正确性更优）</b>：两者是 CP 系统，
 *       锁状态经共识协议落盘多数派，网络分区/主从切换时不会丢锁。Redis 主从复制
 *       是异步的——主节点写入锁后未同步就宕机，从节点升主，锁凭空消失，两个客户端
 *       同时持锁（RedLock 算法试图缓解但有时钟假设争议）。对"绝不能双写"的强一致
 *       场景（资金账务），etcd/ZK 是更优选择；代价是吞吐更低、运维更重。
 *       拍卖出价场景用 Redis 锁 + 锁内 DB 校验兜底已足够（DB 层还有行锁防线）。</li>
 * </ul>
 *
 * <p>═══ 为什么释放必须走 Lua，严禁 GET 比对后 DEL 两步走 ═══
 * <pre>
 * 时刻1  线程A GET lock → 值是自己的 UUID，比对通过
 * 时刻2  锁恰好 TTL 到期自动删除（A 的业务做得比 TTL 慢）
 * 时刻3  线程B SETNX 成功，lock 的值变成 B 的 UUID
 * 时刻4  线程A DEL lock → 删掉的是 B 的锁！
 * 时刻5  线程C SETNX 成功 → B、C 同时进入临界区，互斥彻底失效
 * </pre>
 * 这个 bug 只在"锁过期瞬间恰好有人抢锁"的窄窗口出现，测试极难复现、生产偶发且致命。
 * Lua 脚本把"比较+删除"压成一个原子命令，时刻 2~4 的插队窗口从根上消失。
 *
 * <p>语法机制：@Component 注册为 Spring Bean；构造器注入 final StringRedisTemplate
 * （锁的 value 是 UUID 纯字符串，StringRedisTemplate 的 StringRedisSerializer
 * 保证写入的字节与 Lua GET 读回的字节完全一致——若用 JSON 模板，值会带引号包裹，
 * 比较时 ARGV 传裸 UUID 永远不匹配，锁永远解不开，这是序列化器选择的隐蔽坑）。
 */
@Component
public class SimpleRedisLock {

    /** 退避基数：首次重试前睡 50ms。太小≈无退避（Redis QPS 风暴），太大抢锁延迟高 */
    private static final long BASE_BACKOFF_MILLIS = 50;

    /** 退避上限：指数翻倍到 400ms 封顶。无上限会让后期重试间隔长到业务不可接受 */
    private static final long MAX_BACKOFF_MILLIS = 400;

    /** 唯一依赖：字符串模板（加锁 SET NX PX / 释放执行共享 Lua 脚本） */
    private final StringRedisTemplate stringRedisTemplate;

    /**
     * 【文章 27-16】构造器注入：单构造器 Spring 自动装配，final 字段不可变。
     * 不用字段注入——构造器注入让依赖显式、可测试（直接 new 传 mock 即可）。
     */
    public SimpleRedisLock(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 27-16】尝试加锁（单次，不重试）：SET key uuid NX PX ttl 一条命令原子完成。
     *
     * <p>业务作用：抢"落槌临界区"的入场券。value 必须是<b>每次加锁新生成的 UUID</b>
     * 而不是固定字符串——UUID 是持有者身份证，释放时凭它证明"锁还是我的"；
     * 若所有线程写同一个值，过期后误删他人锁的防线（比较并删除）形同虚设。
     *
     * <p>语法机制：setIfAbsent(key, value, timeout) 是 Spring Data Redis 对
     * SET NX PX 的封装，返回 Boolean——true=写入成功（拿到锁），false=键已存在
     * （别人持锁）。注意返回可能为 null（管道/事务上下文），用 Boolean.TRUE.equals
     * 判定避免 NPE。TTL 必须随加锁一次给齐：SET 与 EXPIRE 分两条命令则非原子，
     * 中间崩溃会留下永不过期的死锁（反例见 demo.lock.SetThenExpireDemo）。
     *
     * @param key 锁键（调用方拼好，如 RedisKeyConstants.LOCK + "lot:" + lotId）
     * @param ttl 锁自动过期时长——必须大于临界区最坏耗时，否则业务没做完锁先过期
     * @return 持有者 UUID（加锁成功）；null（别人持锁，本次失败）
     */
    public String tryLock(String key, Duration ttl) {
        // 每次加锁生成全新 UUID：持有者身份唯一，释放时比较并删除才有意义
        String owner = UUID.randomUUID().toString();
        Boolean acquired = stringRedisTemplate.opsForValue().setIfAbsent(key, owner, ttl);
        // Boolean.TRUE.equals：null 安全判定，管道/事务下返回 null 一律视为失败
        return Boolean.TRUE.equals(acquired) ? owner : null;
    }

    /**
     * 【文章 27-16】带退避自旋的加锁：指数退避 + 随机抖动 + 上限次数，抢不到就放弃。
     *
     * <p>业务作用：落槌临界区很短（毫秒级），抢锁失败大概率稍等就能拿到——
     * 直接失败会把正常出价误拒。但重试必须有纪律：
     * <ul>
     *   <li><b>指数退避</b>：间隔 50→100→200→400ms 封顶。无退避的死循环自旋
     *       每秒向 Redis 打出上万次 SETNX（反例见 demo.lock.SpinNoBackoffDemo），
     *       锁没抢到先把 Redis 打挂，还挤占其他业务的命令带宽；</li>
     *   <li><b>随机抖动</b>：间隔取"一半固定 + 一半随机"。若所有客户端用同一
     *       退避序列，它们会在同一时刻集体重试（惊群），抖动把重试时刻摊开；</li>
     *   <li><b>上限次数</b>：超过 maxAttempts 返回 null 快速失败，调用方转成
     *       "系统繁忙请重试"的业务拒绝——无限等待会拖死请求线程池。</li>
     * </ul>
     *
     * <p>语法机制：Thread.sleep 让出 CPU（对比自旋空转烧 CPU）；
     * InterruptedException 必须恢复中断标志（Thread.currentThread().interrupt()）
     * 再退出——吞掉中断会让线程池的 shutdownNow 失效，线程无法被正常关停；
     * ThreadLocalRandom 每线程独立种子，高并发下无共享竞争。
     * 位移 base << (attempt-1) 实现 2 的指数翻倍，Math.min 封顶。
     *
     * @param key         锁键
     * @param ttl         锁过期时长
     * @param maxAttempts 最大尝试次数（含首次），必须 ≥1
     * @return 持有者 UUID；null=重试耗尽仍没抢到（或线程被中断）
     */
    public String lockWithBackoff(String key, Duration ttl, int maxAttempts) {
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            String owner = tryLock(key, ttl);
            if (owner != null) {
                return owner;
            }
            if (attempt == maxAttempts) {
                // 最后一次尝试失败：不再睡退避（睡了也没机会再试），直接放弃
                break;
            }
            // 指数退避：50 * 2^(attempt-1)，封顶 400ms
            long backoff = Math.min(MAX_BACKOFF_MILLIS, BASE_BACKOFF_MILLIS << (attempt - 1));
            // 随机抖动：一半固定 + 一半随机，打散多客户端的集体重试时刻
            long sleepMillis = backoff / 2 + ThreadLocalRandom.current().nextLong(backoff / 2 + 1);
            try {
                Thread.sleep(sleepMillis);
            } catch (InterruptedException e) {
                // 恢复中断标志后退出：让上层（线程池/调用方）感知中断，绝不吞掉
                Thread.currentThread().interrupt();
                return null;
            }
        }
        return null;
    }

    /**
     * 【文章 27-12】【文章 27-16】【文章 29-8】释放锁：执行共享 Lua 脚本"值是我的 UUID 才删"，原子比较并删除。
     *
     * <p>业务作用：临界区做完必须尽快释放，让下一个竞买人进场；但只能删
     * <b>自己的</b>锁——若锁已过期被他人抢走（value 换成新持有者 UUID），
     * 本次释放必须被拒绝（返回 false），否则删掉别人的锁互斥失效
     * （完整时间线见类注释"为什么释放必须走 Lua"）。
     *
     * <p>语法机制：execute(script, List.of(key), expected) 中 keys 走 KEYS 数组
     * （Cluster 按 KEYS 路由槽位），expected 走 ARGV 数组；脚本返回 Long：
     * 1=值匹配且已删除，0=值不匹配或键已不存在（过期/被消费），两种拒绝语义都正确。
     * 脚本常量来自 RedisScripts 单一来源——严禁自写字符串副本，散落副本改错
     * 一个字符原子语义就静默破坏。result 可能为 null（管道/事务），null 安全判定。
     *
     * @param key   锁键（与加锁时完全一致）
     * @param owner 加锁时返回的 UUID（持有者身份证）
     * @return true=成功释放；false=锁已不是自己的（过期被抢/键不存在），未做任何删除
     */
    public boolean unlock(String key, String owner) {
        Long result = stringRedisTemplate.execute(
                RedisScripts.COMPARE_AND_DEL_SCRIPT, List.of(key), owner);
        return result != null && result == 1L;
    }
}