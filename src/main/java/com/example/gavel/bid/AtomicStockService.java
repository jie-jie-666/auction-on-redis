package com.example.gavel.bid;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 【文章 27-12】【文章 27-16】【文章 29-8】库存原子扣减：Lua check-and-decr，比较与扣减不可分割。
 *
 * <p>═══ 类头四问 ═══
 *
 * <p><b>① 为什么用它（不用会怎样）</b>：号牌余量/秒杀名额/活动库存都是
 * "全局共享配额"——多实例并发扣减时，若先 GET 读余量、Java 里判断够不够、
 * 再 DECRBY 扣减，三步之间别的实例也在读同一个余量：两个客户端都读到 10、
 * 都判断 8 够扣、都 DECRBY 8，余量变 -6，<b>超卖</b>。配额扣减必须
 * "比较+扣减"原子完成，Redis 单线程 Lua 是内存级最快的实现。
 *
 * <p><b>② 利用 Redis 的什么性质</b>：
 * <ul>
 *   <li><b>EVAL 脚本原子性</b>：GET 比较→DECRBY 扣减在脚本内作为一个命令
 *       执行，期间不被任何客户端插队——两个并发扣减串行化，绝不会双双通过
 *       "余量足够"的判断；</li>
 *   <li><b>DECRBY 原子整数运算</b>：扣减本身也是原子的（对比 GET-减法-SET），
 *       脚本内用它保证扣减步不丢更新；</li>
 *   <li><b>单线程串行</b>：所有实例的扣减脚本在 Redis 端排队逐个执行，
 *       天然全局有序，无需 DB 行锁。</li>
 * </ul>
 *
 * <p><b>③ 怎么实现</b>：initStock 用 setIfAbsent 幂等初始化（覆盖运行中
 * 库存=凭空补货/抹账，严禁）；tryDecrement 执行 Lua——键不存在返回 -1
 * （未初始化，调用方决定降级或拒绝）、余量不足返回 0、扣减成功返回 1。
 * 键由调用方拼：RedisKeyConstants.RATE + "stock:" + 业务 id——冻结键名单
 * 无独立库存前缀，配额与限流语义同构（全局共享余量），复用 RATE 前缀
 * 以场景名 stock 区分，键空间仍可全局审计。
 *
 * <p><b>④ 同等或更优替代（只列同等或更好，附边界）</b>：
 * <ul>
 *   <li><b>DB CAS 条件更新（持久正确性更优）</b>：UPDATE stock SET n=n-?
 *       WHERE id=? AND n&gt;=?，影响行数 1=成功 0=不足——余量随业务数据
 *       落盘，Redis 宕机/重启不丢状态；DB 行锁保证并发扣减串行，绝不超卖。
 *       本方案的边界：Redis 故障丢库存状态后若直接重建满额，已扣减的份额
 *       凭空恢复→超卖；必须以 DB 为准重建。所以<b>钱/货的最终防线必须是
 *       DB CAS</b>，Redis Lua 是高并发快路径（预热扣减、挡掉绝大多数无效
 *       请求），DB 是持久正确性兜底——对照实测见 demo.rate.DbCasStockDemo；</li>
 *   <li><b>Redisson RSemaphore（同等偏工程化）</b>：PaddleSemaphoreService
 *       即其封装，带等待通知；本类胜在算法摊开、无额外依赖、三态返回
 *       可区分"未初始化"。</li>
 * </ul>
 *
 * <p>═══ GET+DECRBY 两步走的超卖时间线（为什么必须 Lua） ═══
 * <pre>
 * 时刻1  客户端A GET stock → 10，判断 10>=8 通过
 * 时刻2  客户端B GET stock → 10，判断 10>=8 通过（A 还没扣！）
 * 时刻3  A DECRBY stock 8 → 余量 2
 * 时刻4  B DECRBY stock 8 → 余量 -6，超卖 6 件
 * </pre>
 * 判断与扣减之间的窗口就是事故窗口；Lua 把窗口压成零。
 *
 * <p>语法机制：DefaultRedisScript&lt;Long&gt; static final 常量全局复用，
 * 首次 EVAL 后自动 EVALSHA；KEYS[1]=库存键（Cluster 路由依据），
 * ARGV[1]=扣减数量（字符串，脚本内 tonumber）；返回 Long 三态。
 */
@Component
public class AtomicStockService {

    /**
     * 【文章 27-12】【文章 27-16】【文章 29-8】check-and-decr 脚本
     * （返回 Long：1=扣减成功 / 0=余量不足 / -1=键不存在未初始化）。
     * KEYS[1]=库存键；ARGV[1]=本次扣减数量。
     */
    private static final DefaultRedisScript<Long> SCRIPT;

    static {
        SCRIPT = new DefaultRedisScript<>();
        SCRIPT.setScriptText(
                // GET 读余量并转数值；键不存在时 GET 返回 false，tonumber(false)=nil。
                // 不这么写（nil 直接比大小）：Lua 对 nil 做算术/比较直接抛错断脚本
                "local stock = tonumber(redis.call('GET', KEYS[1]))\n"
                // 未初始化单独返回 -1：与"余量不足 0"区分，调用方可据此降级或告警。
                // 不这么写（nil 当 0）：未初始化被误判为售罄，业务拒绝原因失真
                + "if stock == nil then\n"
                + "    return -1\n"
                + "end\n"
                // 比较：余量不足拒绝，且不扣减（拒绝不留痕）。
                // 不这么写（先 DECRBY 再判断负数回补）：扣成负数的瞬间别的脚本
                // 可能读到负值，回补前的窗口内状态已被污染
                + "if stock < tonumber(ARGV[1]) then\n"
                + "    return 0\n"
                + "end\n"
                // 扣减：DECRBY 原子减 n。与上面的比较同脚本原子执行，
                // 两个并发扣减不可能同时通过"足够"判断——超卖窗口为零。
                // 不这么写（GET-减法-SET）：SET 覆盖会丢掉并发扣减的更新
                + "redis.call('DECRBY', KEYS[1], ARGV[1])\n"
                + "return 1");
        SCRIPT.setResultType(Long.class);
    }

    /** 唯一依赖：字符串模板（库存值是纯数字字符串） */
    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 27-16】构造器注入：final 不可变，显式可测试 */
    public AtomicStockService(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 27-16】幂等初始化库存：setIfAbsent 只在不存在的时写入。
     *
     * <p>业务作用：活动/场次开始前灌入配额。严禁覆盖运行中库存——
     * 已扣减的份额被重置等于凭空补货，超卖事故。需要调整余量走专门的
     * 增减接口（INCRBY/DECRBY），不走初始化。
     *
     * @param key   库存键（RATE + "stock:" + 业务 id，调用方拼好）
     * @param stock 初始库存（≥0）
     * @return true=本次初始化成功；false=已存在（幂等跳过）
     */
    public boolean initStock(String key, long stock) {
        return Boolean.TRUE.equals(
                stringRedisTemplate.opsForValue().setIfAbsent(key, String.valueOf(stock)));
    }

    /**
     * 【文章 27-12】【文章 27-16】【文章 29-8】原子扣减库存：Lua 比较+扣减一步完成。
     *
     * <p>业务作用：号牌发放/秒杀下单的快路径扣减。三态返回让调用方精确
     * 区分失败原因：1 成功放行；0 售罄拒绝；-1 未初始化（降级/告警分支）。
     *
     * <p>语法机制：n&lt;1 前置拒绝（扣 0/负数无业务意义，负数会变成补货）；
     * execute 返回 null（管道/事务上下文）按未初始化处理，null 安全。
     *
     * @param key 库存键
     * @param n   扣减数量（≥1）
     * @return 1=扣减成功；0=余量不足；-1=键不存在或参数非法
     */
    public long tryDecrement(String key, long n) {
        if (n < 1) {
            return -1;
        }
        Long result = stringRedisTemplate.execute(SCRIPT, List.of(key), String.valueOf(n));
        return result == null ? -1 : result;
    }

    /**
     * 【文章 27-16】读当前库存：监控/对账用，非扣减依据（读到的值随时在变）。
     *
     * @param key 库存键
     * @return 当前余量；null=键不存在
     */
    public Long currentStock(String key) {
        String value = stringRedisTemplate.opsForValue().get(key);
        return value == null ? null : Long.valueOf(value);
    }
}