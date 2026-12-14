package com.example.gavel.demo.lua;

import org.springframework.data.redis.connection.ReturnType;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 【文章 29-4】【文章 27-12】返回值转换全表：Lua 值如何变成 Redis 协议回复，
 * 再如何被客户端反序列化成 Java 对象。
 *
 * <p>为什么需要懂转换：脚本 return 的值不是原样到 Java——中间隔着"Lua→Redis 协议"
 * 与"协议→Java"两道转换。number 会被向零截断、boolean false 与 nil 都变协议 nil、
 * table 遇 nil 截断且哈希部分丢弃、多返回值只取第一个。不懂这些，脚本返回 3.9 期望
 * 拿到 3.9 却得到 3、返回 false 期望 null 却得到 FALSE、返回带 nil 的数组期望完整
 * 却被截断，全是生产 bug。本类把整张转换表逐项跑通。
 *
 * <p>机制：本类用 StringRedisTemplate.execute(RedisCallback) 拿底层连接，直接调
 * scriptingCommands().eval(脚本字节, ReturnType, numKeys, keysAndArgs)——ReturnType
 * 枚举（INTEGER/BOOLEAN/MULTI/STATUS/VALUE）显式声明期望的协议回复类型，决定客户端
 * 如何反序列化。这比 DefaultRedisScript 更直白地暴露"ReturnType 决定结果类型"。
 * 返回的 byte[] 统一规范成 String、List 递归规范，便于断言。
 *
 * <p>怎么实现：每个方法对应转换表一行，逐行 -- 注释。关键陷阱单独成方法：false 配
 * Boolean 得 FALSE（Lettuce 把协议 nil 映射成 false 而非 null）、false 在数组里变
 * null 元素但不截断（只有真 Lua nil 才截断）、ReturnType 错配抛 NumberFormatException。
 *
 * <p>同等或更优替代：转换规则是 Redis 协议固定的，无替代。规避陷阱的最佳实践是
 * 脚本尽量返回整数（0/1 表布尔）或字符串，少返回裸 boolean/带 nil 的 table；需要
 * 结构化结果时返回不含 nil 空洞的数组。云侧事实：这些转换规则跨版本稳定。
 */
@Component
public class LuaReturnConversionDemo {

    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 29-4】【文章 27-12】构造器注入字符串模板：转换演示走底层连接的 eval，模板提供 execute(RedisCallback) 入口。 */
    public LuaReturnConversionDemo(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 29-4】【文章 27-12】number 向零截断：3.9→3、-3.9→-3、-0.5→0；2^53 仍精确。
     *
     * <p>Lua number 是双精度，转 Redis 整数回复时向零截断（不是四舍五入）。
     * 2^53 在双精度可精确表示的整数边界内，故不丢精度。
     *
     * @return [3, -3, 0, 9007199254740992]
     */
    public List<Object> numberTruncatesTowardZero() {
        String lua = """
                return {3.9, -3.9, -0.5, 2^53}     -- 四个 number：前三个向零截断为 3,-3,0；2^53 在精确整数边界内不丢精度
                """;
        return evalList(lua);
    }

    /**
     * 【文章 29-4】【文章 27-12】boolean true → 整数 1（配 INTEGER）。
     *
     * @return 1
     */
    public Long trueAsLong() {
        String lua = """
                return true                        -- Lua true → Redis 整数回复 1
                """;
        return (Long) eval(lua, ReturnType.INTEGER);
    }

    /**
     * 【文章 29-4】【文章 27-12】boolean false → 协议 nil → Java null（配 INTEGER）。
     *
     * <p>关键陷阱：Lua false 转协议时是 nil（不是 0），配 INTEGER 反序列化得 null。
     * 想要 0 必须在脚本里显式 return 0。
     *
     * @return null
     */
    public Long falseAsLong() {
        String lua = """
                return false                       -- Lua false → Redis 协议 nil（不是 0）→ INTEGER 反序列化为 null
                """;
        return (Long) eval(lua, ReturnType.INTEGER);
    }

    /**
     * 【文章 29-4】【文章 27-12】boolean true → Boolean.TRUE（配 BOOLEAN）。
     *
     * @return true
     */
    public Boolean trueAsBoolean() {
        String lua = """
                return true                        -- Lua true → 整数 1 → BOOLEAN 反序列化为 TRUE
                """;
        return (Boolean) eval(lua, ReturnType.BOOLEAN);
    }

    /**
     * 【文章 29-4】【文章 27-12】boolean false → Boolean.FALSE（配 BOOLEAN，Lettuce nil→false）。
     *
     * <p>关键陷阱：false 转协议 nil，而 Lettuce 的 BooleanOutput 把 nil 映射成 FALSE
     * 而非 null。所以 false 配 BOOLEAN 得 FALSE，与 false 配 INTEGER 得 null 不同。
     *
     * @return false
     */
    public Boolean falseAsBoolean() {
        String lua = """
                return false                       -- Lua false → 协议 nil → Lettuce BooleanOutput 把 nil 映射成 FALSE
                """;
        return (Boolean) eval(lua, ReturnType.BOOLEAN);
    }

    /**
     * 【文章 29-4】【文章 27-12】nil → Boolean.FALSE（配 BOOLEAN，无 return 同理）。
     *
     * <p>return nil 与不写 return 都得协议 nil，配 BOOLEAN 同样 FALSE。因此脚本
     * 用布尔返回值时，"缺失/false/真"无法靠 BOOLEAN 区分，建议改用 0/1 整数。
     *
     * @return false
     */
    public Boolean nilAsBoolean() {
        String lua = """
                return nil                         -- Lua nil → 协议 nil → BOOLEAN 得 FALSE（与 false 不可区分）
                """;
        return (Boolean) eval(lua, ReturnType.BOOLEAN);
    }

    /**
     * 【文章 29-4】【文章 27-12】table 遇真 nil 截断：{1,nil,3} → [1]。
     *
     * <p>数组部分遇到第一个真 Lua nil 就停止序列化，后面的元素全丢。这是"带空洞
     * 数组回传不完整"的根源。
     *
     * @return [1]
     */
    public List<Object> tableTruncatesAtNil() {
        String lua = """
                return {1, nil, 3}                 -- 下标 2 是真 nil，序列化到此截断，3 被丢弃 → [1]
                """;
        return evalList(lua);
    }

    /**
     * 【文章 29-4】【文章 27-12】false 在数组里变 null 元素但不截断：{true,false,1} → [1,null,1]。
     *
     * <p>关键陷阱：false 转协议 nil，作为数组元素时是一个 null 元素，但不会像真
     * Lua nil 那样截断数组——只有真 nil 才截断。故后面的 1 仍在。
     *
     * @return [1, null, 1]
     */
    public List<Object> falseInArrayBecomesNullNotTruncate() {
        String lua = """
                return {true, false, 1}            -- true→1；false→null 元素（不截断）；1→1 → [1,null,1]
                """;
        return evalList(lua);
    }

    /**
     * 【文章 29-4】【文章 27-12】嵌套 table 同样遇 nil 截断：{1,{2,nil,3}} → [1,[2]]。
     *
     * @return [1, [2]]
     */
    public List<Object> nestedTableTruncates() {
        String lua = """
                return {1, {2, nil, 3}}            -- 外层数组两个元素；内层遇 nil 截断为 [2] → [1,[2]]
                """;
        return evalList(lua);
    }

    /**
     * 【文章 29-4】【文章 27-12】数组里的 number 同样向零截断：{1.9,2.9} → [1,2]。
     *
     * @return [1, 2]
     */
    public List<Object> tableFloatsTruncate() {
        String lua = """
                return {1.9, 2.9}                  -- 数组元素是 number 也向零截断 → [1,2]
                """;
        return evalList(lua);
    }

    /**
     * 【文章 29-4】【文章 27-12】table 哈希部分被丢弃：{a=1,b=2} → []。
     *
     * <p>只有数组部分（连续整数键）会被序列化，哈希键值对全部丢弃。纯哈希表回传
     * 空数组。需要回传键值对就拼成字符串或数组。
     *
     * @return []（空列表）
     */
    public List<Object> hashPartDropped() {
        String lua = """
                return {a = 1, b = 2}              -- 纯哈希部分，序列化时全丢弃 → 空数组
                """;
        return evalList(lua);
    }

    /**
     * 【文章 29-4】【文章 27-12】空 table → 空数组：{} → []。
     *
     * @return []（空列表）
     */
    public List<Object> emptyTable() {
        String lua = """
                return {}                          -- 空 table → 空数组
                """;
        return evalList(lua);
    }

    /**
     * 【文章 29-4】【文章 27-12】数组里的字符串保持字符串：{'1','2'} → ["1","2"]。
     *
     * <p>与整数元素不同，字符串元素反序列化为 String 而非 Long。断言时须区分元素
     * 类型，避免把 "1" 当 1。
     *
     * @return ["1", "2"]
     */
    public List<Object> stringElementsStayStrings() {
        String lua = """
                return {'1', '2'}                  -- 字符串元素 → bulk string → 反序列化为 String "1","2"（不是 Long）
                """;
        return evalList(lua);
    }

    /**
     * 【文章 29-4】【文章 27-12】string → bulk string → Java String（配 VALUE）。
     *
     * @return "gavel"
     */
    public String stringToBulk() {
        String lua = """
                return 'gavel'                     -- Lua string → bulk string → VALUE 反序列化为 String
                """;
        return (String) eval(lua, ReturnType.VALUE);
    }

    /**
     * 【文章 29-4】【文章 27-12】nil → 协议 nil → Java null（配 VALUE）。
     *
     * @return null
     */
    public String nilToNull() {
        String lua = """
                return nil                         -- Lua nil → 协议 nil → VALUE 反序列化为 null
                """;
        return (String) eval(lua, ReturnType.VALUE);
    }

    /**
     * 【文章 29-4】【文章 27-12】多返回值只取第一个：return 1,2 → 1。
     *
     * <p>脚本 return 多个值时，只有第一个进入协议回复，其余丢弃。
     *
     * @return 1
     */
    public Long multipleReturnsOnlyFirst() {
        String lua = """
                return 1, 2                        -- 多返回值：只有第一个 1 进入回复，2 被丢弃
                """;
        return (Long) eval(lua, ReturnType.INTEGER);
    }

    /**
     * 【文章 29-4】【文章 27-12】status_reply → 状态回复 → String（配 STATUS）。
     *
     * @return "OK"
     */
    public String statusReply() {
        String lua = """
                return redis.status_reply('OK')    -- 构造状态回复（+OK）→ STATUS 反序列化为 String "OK"
                """;
        return (String) eval(lua, ReturnType.STATUS);
    }

    /**
     * 【文章 29-4】【文章 27-12】ReturnType 错配：status_reply 配 INTEGER 抛 NumberFormatException。
     *
     * <p>状态回复 "OK" 被当整数解析，抛 NumberFormatException（For input string: "OK"）。
     * 这说明 ReturnType 必须与脚本实际回复类型匹配。
     *
     * @return 正常情况下不会返回——类型错配抛异常
     */
    public Object returnTypeMismatch() {
        String lua = """
                return redis.status_reply('OK')    -- 状态回复，却用 INTEGER 接收 → 把 "OK" 当整数解析失败
                """;
        return eval(lua, ReturnType.INTEGER);
    }

    /**
     * 【文章 29-4】【文章 27-12】error_reply → 错误回复 → 客户端抛异常。
     *
     * <p>redis.error_reply('custom-bad') 构造错误回复，客户端收到后抛异常，底层
     * 消息恰为 custom-bad。这是脚本主动向上层报错的方式。
     *
     * @return 正常情况下不会返回——错误回复使客户端抛异常
     */
    public Object errorReply() {
        String lua = """
                return redis.error_reply('custom-bad')  -- 构造错误回复（-custom-bad）→ 客户端抛异常，消息为 custom-bad
                """;
        return eval(lua, ReturnType.VALUE);
    }

    /**
     * 【文章 29-4】【文章 27-12】math.random() 配 INTEGER 恒 0：[0,1) 小数向零截断。
     *
     * <p>math.random() 返回 [0,1) 小数，向零截断后恒 0。想要随机整数须用
     * math.random(m,n)。
     *
     * @return 0
     */
    public Long randomAsIntegerIsZero() {
        String lua = """
                return math.random()               -- [0,1) 小数，向零截断恒 0；要随机整数须用 math.random(m,n)
                """;
        return (Long) eval(lua, ReturnType.INTEGER);
    }

    /**
     * 【文章 29-4】【文章 27-12】底层 eval 并规范化结果：byte[]→String、List 递归。
     * ReturnType 显式声明期望回复类型；numKeys=0、无 KEYS/ARGV（纯转换演示不碰键）。
     */
    private Object eval(String lua, ReturnType returnType) {
        Object raw = stringRedisTemplate.execute((RedisCallback<Object>) conn ->
                conn.scriptingCommands().eval(lua.getBytes(StandardCharsets.UTF_8), returnType, 0));
        return norm(raw);
    }

    /** 【文章 29-4】【文章 27-12】eval 为 MULTI 时的便捷入口，结果规范成 List。 */
    @SuppressWarnings("unchecked")
    private List<Object> evalList(String lua) {
        return (List<Object>) eval(lua, ReturnType.MULTI);
    }

    /** 【文章 29-4】【文章 27-12】把 byte[] 规范成 String、List 递归规范，其余原样返回。 */
    private static Object norm(Object o) {
        if (o instanceof byte[] bytes) {
            return new String(bytes, StandardCharsets.UTF_8);
        }
        if (o instanceof List<?> list) {
            List<Object> out = new ArrayList<>(list.size());
            for (Object e : list) {
                out.add(norm(e));
            }
            return out;
        }
        return o;
    }
}