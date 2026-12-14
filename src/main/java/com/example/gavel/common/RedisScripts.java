package com.example.gavel.common;

import org.springframework.data.redis.core.script.DefaultRedisScript;

/**
 * 【文章 27-16】共享 Lua 脚本单一来源：全平台"比较并删除"原子操作的唯一脚本常量。
 *
 * <p>业务作用：两个模块共用同一条脚本，语义完全一致——
 * "只有值仍是我写入的那个，才允许删除"：
 * <ol>
 *   <li><b>M2 分布式锁释放</b>：加锁时 value=持有者 UUID，解锁时以 UUID 为 ARGV
 *       执行本脚本。为什么不能 GET 比对后再 DEL 两步走：两条命令之间锁可能
 *       恰好过期、被另一个竞买人抢到（value 换成新持有者的 UUID），
 *       此时第二步 DEL 删掉的是<b>别人的锁</b>——互斥彻底失效，
 *       两个线程同时进入落槌临界区，成交价可能被并发覆盖。
 *       这类 bug 只在"锁过期瞬间恰好有人抢锁"的窄窗口出现，测试极难复现，
 *       生产偶发且致命，必须用原子脚本从根上堵死。</li>
 *   <li><b>M4 防重令牌消费</b>：下单前发一次性令牌
 *       （键=ORDER_TOKEN+userId，值=UUID），提交订单时以 UUID 为 ARGV
 *       执行本脚本——<b>校验即消费</b>：
 *       返回 1 说明令牌存在且匹配，同时键已删除，同一令牌第二次提交返回 0 被拒。
 *       修正"只校验不删"的坑：若只 GET 校验存在性，TTL 窗口内同一令牌
 *       可重放任意多次，防重形同虚设；先 GET 后 DEL 两步走同样有并发窗口，
 *       两个请求同时通过校验、双双下单。原子比较删除让"校验+消费"不可分割。</li>
 * </ol>
 *
 * <p>Lua 原子性边界（讲透，防误用）：Redis 以单线程执行命令，EVAL 提交的
 * 整个脚本作为一个命令排队执行，期间不会插入任何其他客户端的命令——
 * 这就是"比较+删除"两步在脚本内天然原子的原因，无需 WATCH/MULTI 乐观锁。
 * 但边界要清楚：原子性只保证"不被插队"，<b>不保证失败回滚</b>——
 * 脚本中途报错，已执行的写命令不会撤销。所以本脚本刻意只有一条写命令
 * （DEL），且放在比较成功之后，不存在"删了一半"的中间态。
 * 另：脚本必须短小（Redis 建议毫秒级），长脚本会阻塞整个服务端，
 * 这也是不把复杂业务塞进 Lua 的原因。
 *
 * <p>脚本逐行讲解：
 * <pre>
 * if redis.call('get', KEYS[1]) == ARGV[1] then
 *     return redis.call('del', KEYS[1])
 * else
 *     return 0
 * end
 * </pre>
 * <ul>
 *   <li>{@code redis.call(...)}：Lua 内调用 Redis 命令的桥接函数，
 *       命令名小写字符串，参数依次跟上；出错直接抛断脚本（对比 pcall 返回错误对象）。</li>
 *   <li>{@code KEYS[1]}：调用方传入的键名数组第 1 个（Lua 数组下标从 1 起）。
 *       键必须走 KEYS 而非拼进脚本文本——Redis Cluster 靠 KEYS 路由槽位，
 *       硬编码键名的脚本在集群模式直接报错。</li>
 *   <li>{@code ARGV[1]}：调用方传入的参数数组第 1 个，这里是"期望值"
 *       （锁持有者 UUID 或订单令牌 UUID）。GET 返回的 bulk string 与 ARGV
 *       都是 Lua string，== 按字节精确比较，无类型转换陷阱。</li>
 *   <li>键不存在时 GET 返回 false（Lua 布尔），false == 字符串 恒为假，
 *       自然走 else 返回 0——"键已过期/已被消费"与"值不匹配"同样拒绝，语义正确。</li>
 *   <li>{@code return redis.call('del', ...)}：DEL 返回删除的键数（此处必为 1），
 *       直接作为脚本返回值；else 分支返回 0。调用方以 Long 接收：1=成功，0=拒绝。</li>
 * </ul>
 *
 * <p>语法机制：DefaultRedisScript&lt;Long&gt; 是 Spring Data Redis 的脚本载体——
 * 泛型 Long 声明返回值类型，setResultType(Long.class) 告诉模板把 Redis 整数
 * 回复转成 java.lang.Long；首次执行走 EVAL，之后 Redis 服务端缓存脚本 SHA，
 * 客户端自动改走 EVALSHA（少传脚本正文，省带宽）。声明为 static final 常量：
 * 脚本对象线程安全、全局复用，严禁各模块自写字符串副本——
 * 散落副本一旦有人改错一个字符，原子语义静默破坏且无从审计。
 */
public final class RedisScripts {

    /**
     * 【文章 27-16】比较并删除原子脚本（结果类型 Long）：
     * 值匹配→删键返回 1；不匹配/键不存在→不动返回 0。
     * 锁释放传持有者 UUID，令牌消费传订单令牌 UUID（ORDER_TOKEN+userId→UUID）——同脚本双业务，
     * 调用方式：{@code stringRedisTemplate.execute(COMPARE_AND_DEL_SCRIPT,
     * List.of(key), expectedValue)}。
     */
    public static final DefaultRedisScript<Long> COMPARE_AND_DEL_SCRIPT;

    static {
        // 静态初始化块装配脚本：文本与结果类型一次设定，此后只读。
        // 不用构造器传参的写法是为了让"文本+类型"的装配在常量声明处一目了然
        COMPARE_AND_DEL_SCRIPT = new DefaultRedisScript<>();
        COMPARE_AND_DEL_SCRIPT.setScriptText(
                "if redis.call('get', KEYS[1]) == ARGV[1] then "
                        + "return redis.call('del', KEYS[1]) "
                        + "else return 0 end");
        COMPARE_AND_DEL_SCRIPT.setResultType(Long.class);
    }

    /** 【文章 27-16】工具类禁实例化：私有构造堵死 new，所有成员皆静态常量 */
    private RedisScripts() {
    }
}