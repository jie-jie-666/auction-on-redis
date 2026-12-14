package com.example.gavel.demo.lua;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 【文章 29-3】【文章 27-12】运行环境（一）：redis.call 与 redis.pcall 的错误语义，
 * 以及 KEYS/ARGV 分离的原因。
 *
 * <p>为什么需要区分 call 与 pcall：脚本里调用 Redis 命令有两种入口——redis.call
 * 遇到命令错误会抛出 Lua 错误、中断整段脚本；redis.pcall 遇到错误返回一个 err 表
 * （{err="..."}），脚本可以检查后继续执行。选错入口，要么一个可恢复的小错中断了
 * 整个原子操作，要么把本该中断的严重错误吞掉继续跑。理解这对差异是写健壮脚本的关键。
 *
 * <p>机制：脚本经 DefaultRedisScript 包装由 StringRedisTemplate.execute 发到服务端
 * 单线程执行。execute(script, keys, args...) 的 keys 列表对应脚本里的 KEYS 数组、
 * args 对应 ARGV 数组。为什么键必须走 KEYS 而非在脚本里硬编码：Redis Cluster 要靠
 * KEYS 声明的键计算哈希槽来路由命令，硬编码键名让集群无法路由（单机能跑、集群报错）；
 * ARGV 只携带非键参数。ReturnType 由构造第二参声明。
 *
 * <p>怎么实现：每个方法聚焦一个语义点，逐行 -- 注释。涉及键的方法由调用方传入
 * 带测试前缀的键，测试侧统一清场。
 *
 * <p>同等或更优替代：call/pcall 是 Redis 提供的两个脚本命令入口，无替代。若脚本
 * 逻辑简单到不会出错，用 call 更直接；需要容错继续时用 pcall。生产脚本（解锁、
 * 限流等）通常用 call 让错误显式暴露，由上层决定重试或放弃。
 */
@Component
public class RedisCallVsPcallDemo {

    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 29-3】【文章 27-12】构造器注入字符串模板：命令参数与返回值都是字符串，StringRedisTemplate 最合适。 */
    public RedisCallVsPcallDemo(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 29-3】【文章 27-12】redis.call 遇错中断整段脚本，错误传到客户端。
     *
     * <p>先 SET 一个非整数字符串，再 redis.call('incr',...)。INCR 对非整数报错，
     * redis.call 把该错误当 Lua 错误抛出，脚本立即中断，客户端收到异常。注意
     * 中断前的 SET 已生效（Redis 脚本不回滚，详见 LuaAtomicityDemo）。
     *
     * @param key 测试键（调用方传带测试前缀的键）
     * @return 正常情况下不会返回——INCR 报错使脚本中断抛异常
     */
    public Long callIncrErrorPropagates(String key) {
        String lua = """
                redis.call('set', KEYS[1], 'not-a-number')  -- 先写入非整数字符串；键走 KEYS[1] 以便集群路由
                return redis.call('incr', KEYS[1])          -- INCR 要求整数，对字符串报错；redis.call 遇错抛 Lua 错误中断整段脚本
                """;
        DefaultRedisScript<Long> script = new DefaultRedisScript<>(lua, Long.class);
        return stringRedisTemplate.execute(script, List.of(key));
    }

    /**
     * 【文章 29-3】【文章 27-12】redis.pcall 遇错返回 err 表，脚本不中断。
     *
     * <p>同样的 SET+INCR，但用 redis.pcall。INCR 报错时 pcall 不抛异常，而是返回
     * 一个 table，其 err 字段是错误消息字符串。脚本可检查 r.err 决定后续逻辑。
     *
     * @param key 测试键
     * @return "table|ERR value is not an integer or out of range"
     */
    public String pcallReturnsErrTable(String key) {
        String lua = """
                redis.call('set', KEYS[1], 'not-a-number')   -- 写入非整数字符串
                local r = redis.pcall('incr', KEYS[1])       -- pcall 遇错不中断，返回 err 表 {err="..."}
                return type(r) .. '|' .. r.err               -- r 是 table；r.err 是错误消息（无位置前缀）
                """;
        return evalString(lua, List.of(key));
    }

    /**
     * 【文章 29-3】【文章 27-12】pcall 捕获错误后脚本继续执行后续命令。
     *
     * <p>承接上例：pcall 拿到 err 表后，脚本继续 SET 第二个键并读回，证明错误
     * 没有中断脚本。这是 pcall 相对 call 的核心价值——容错继续。
     *
     * @param key      第一个键（INCR 会失败）
     * @param afterKey 第二个键（错误后仍被写入）
     * @return "true|after-error"：检测到错误，且后续命令照常执行
     */
    public String pcallAllowsContinue(String key, String afterKey) {
        String lua = """
                redis.call('set', KEYS[1], 'not-a-number')   -- 写入非整数字符串
                local r = redis.pcall('incr', KEYS[1])       -- INCR 失败，pcall 返回 err 表而非中断
                local failed = (r.err ~= nil)                -- 检查 err 字段判断是否出错
                redis.call('set', KEYS[2], 'after-error')    -- 错误之后继续执行：写第二个键（证明脚本没中断）
                return tostring(failed) .. '|' .. redis.call('get', KEYS[2])  -- true|after-error
                """;
        return evalString(lua, List.of(key, afterKey));
    }

    /**
     * 【文章 29-3】【文章 27-12】KEYS/ARGV 分离：键走 KEYS 供集群路由，参数走 ARGV。
     *
     * <p>execute 的 keys 列表填入 KEYS 数组、args 填入 ARGV 数组。脚本用 KEYS[1]
     * 作命令的键、ARGV[1] 作值。为什么必须这样分离：Redis Cluster 根据 KEYS 声明
     * 的键算哈希槽决定把脚本路由到哪个节点；若把键名硬编码进脚本体，集群无法得知
     * 涉及哪些键、无法路由（单机可行、集群报错），Redis 7+ 还会标记访问未声明键的
     * 脚本。ARGV 只放非键参数，不参与路由。
     *
     * @param key   写入的键（走 KEYS[1]）
     * @param value 写入的值（走 ARGV[1]）
     * @return "value|1|1"：读回的值、KEYS 个数、ARGV 个数
     */
    public String keysArgvRouting(String key, String value) {
        String lua = """
                redis.call('set', KEYS[1], ARGV[1])          -- 键来自 KEYS[1]（集群据此路由），值来自 ARGV[1]（非键参数）
                return redis.call('get', KEYS[1]) .. '|' .. #KEYS .. '|' .. #ARGV  -- 读回值，并报告 KEYS/ARGV 各几个
                """;
        DefaultRedisScript<String> script = new DefaultRedisScript<>(lua, String.class);
        return stringRedisTemplate.execute(script, List.of(key), value);
    }

    /**
     * 【文章 29-3】【文章 27-12】把 Lua 文本包装成返回字符串的脚本并执行（带 KEYS/ARGV）。
     * keys 列表对应 KEYS 数组，args 对应 ARGV 数组；String.class 即 ReturnType.VALUE。
     */
    private String evalString(String lua, List<String> keys, Object... args) {
        DefaultRedisScript<String> script = new DefaultRedisScript<>(lua, String.class);
        return stringRedisTemplate.execute(script, keys, args);
    }
}