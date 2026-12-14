package com.example.gavel.demo.lua;

import io.lettuce.core.codec.ByteArrayCodec;
import io.lettuce.core.output.ArrayOutput;
import io.lettuce.core.output.CommandOutput;
import io.lettuce.core.output.IntegerOutput;
import io.lettuce.core.output.StatusOutput;
import io.lettuce.core.output.ValueOutput;
import org.springframework.data.redis.connection.DecoratedRedisConnection;
import org.springframework.data.redis.connection.lettuce.LettuceConnection;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 【文章 29-7】【文章 27-12】Functions（Redis 7.0+）：把脚本升级成持久化、命名、可复制的库函数。
 *
 * <p>为什么需要 Functions：EVAL 每次要么传脚本全文（费带宽），要么靠 EVALSHA 命中脚本缓存
 * ——而缓存会被 SCRIPT FLUSH 清空、被 LRU 驱逐（7.4）、重启即失。Functions 把函数作为"库"
 * 常驻服务端：持久化进 RDB/AOF、复制到从库、重启仍在，FCALL 按名调用即可，彻底免掉缓存失效
 * 与重复传全文的烦恼。这是 EVAL 的演进形态。
 *
 * <p>机制：FUNCTION LOAD 注册一个库——代码首行 shebang（#!lua name=库名）声明引擎与库名，
 * redis.register_function 注册函数（位置形式或带 flags/description 的表形式）。FCALL 函数名
 * numkeys keys args 调用；no-writes 标志的函数可经 FCALL_RO 路由到只读副本。Spring Data Redis
 * 没有 Functions 专用 API，故经底层连接发原生命令。
 *
 * <p>★输出类型陷阱（任务28 云实测修复）：两参 execute(cmd, args) 按命令名选解码器
 * （LettuceConnection 的 TypeHints 表），FUNCTION/FCALL 未收录→落默认 ByteArrayOutput：
 * 整数回复在 set(long) 抛 "ByteArrayOutput does not support set(long)"（FCALL gavel_add
 * 实测炸），嵌套数组回复 multi() 空操作丢元素。正解是三参 execute(cmd, 显式
 * CommandOutput, args)：批量串→ValueOutput(byte[])、整数→IntegerOutput(Long)、
 * 数组→ArrayOutput(List)、状态→StatusOutput(String)，本类统一 norm 规范化
 * （陷阱机理详见 Redis60Demo 类头第四问）。
 *
 * <p>怎么实现：封装 LOAD / LOAD REPLACE / FCALL / FCALL_RO / LIST / DELETE / FLUSH 八个入口，
 * 库代码常量含两个函数（gavel_add 纯计算、gavel_get 带 no-writes 读键）。
 *
 * <p>同等或更优替代：Functions 本身就是 EVAL 的更优替代（持久化+命名+复制），7.0+ 推荐；
 * 但它要求 Redis ≥7.0，低版本仍须用 EVAL/EVALSHA。云侧事实：8.2.13 支持 Functions；7.0 引入；
 * 7.0.1（#10744）起只读函数禁 PFCOUNT/PUBLISH/SPUBLISH；Functions 持久化，故不受 7.4 脚本缓存 LRU 驱逐影响。
 *
 * <p>★服务器配置（任务23）——busy-reply-threshold（函数耗时阈值）：
 * FUNCTION LOAD/FCALL 命令本身开箱即用无需额外配置；服务器侧行为开关是
 * 慢函数治理阈值（与 EVAL 脚本同一套机制）。
 * <ul>
 *   <li><b>busy-reply-threshold</b>（毫秒；旧名 lua-time-limit，7.0 更名，旧名
 *       别名兼容）：默认 5000——本工程函数皆短平快，默认够用，conf 未显式
 *       配置。语义：超阈不杀函数（原子性契约，中断会留半写数据）——记日志＋
 *       此后普通命令一律报 BUSY，仅 FUNCTION KILL（限尚未写过的函数）或
 *       SHUTDOWN NOSAVE（已写过只剩此路）能止血；设 0/负值关闭阈值检查，
 *       死循环函数无法 kill，生产严禁。conf/CONFIG SET 两态皆可。</li>
 * </ul>
 * 互引：deploy/redis-production.conf 与文章 27 ch18；LuaScriptCacheDemo/
 * RedissonConfig 类头同口径。
 *
 * <p>版本守卫：本类演示需 Redis ≥7.0。内嵌实例是 5.0.14，无 FUNCTION 命令，对应测试用
 * {@code @RequiresRedisVersion("7.0")} 守卫，低版本自动跳过（skipped 而非 failed）。
 */
@Component
public class LuaFunctionsDemo {

    /**
     * 【文章 29-7】【文章 27-12】函数库代码：首行 shebang 声明引擎与库名，随后注册两个函数。
     * 逐行 -- 注释解释 shebang、两种注册形式、no-writes 标志的作用。
     */
    private static final String LIBRARY_CODE = """
            #!lua name=gavel_lib
            -- 上一行是 shebang：#!lua 声明引擎为 Lua，name= 指定库名（FUNCTION LOAD 会返回这个库名）
            redis.register_function('gavel_add', function(keys, args)   -- 位置形式注册函数 gavel_add；keys/args 是两个入参数组
              return tonumber(args[1]) + tonumber(args[2])              -- 把两个 ARGV 转数字相加；args 元素是字符串故须 tonumber
            end)                                                      -- 结束 gavel_add 的回调函数
            redis.register_function{                                  -- 表形式注册：可附带 flags/description 等元数据
              function_name = 'gavel_get',                            -- 函数名 gavel_get
              callback = function(keys, args)                         -- 回调：读 KEYS[1] 的值
                return redis.call('get', keys[1])                     -- GET 键值；因声明 no-writes，可经 FCALL_RO 在只读副本执行
              end,
              flags = { 'no-writes' },                                -- no-writes 标志：声明本函数不写，允许只读路由（FCALL_RO）
              description = '读取单个键的值'                            -- 描述：FUNCTION LIST 会列出它
            }
            """;

    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 29-7】【文章 27-12】构造器注入字符串模板：Functions 无专用 API，经 execute(RedisCallback) 拿底层连接发原生命令。 */
    public LuaFunctionsDemo(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 29-7】【文章 27-12】FUNCTION LOAD：注册函数库，返回库名。
     *
     * @return 库名 gavel_lib（批量串回复 → byte[] → 规范成 String）
     */
    public String loadLibrary() {
        // FUNCTION LOAD 回库名（批量串）→ ValueOutput（get() 即 byte[]，norm 转 String）
        return (String) exec(new ValueOutput<>(ByteArrayCodec.INSTANCE), "FUNCTION", "LOAD", LIBRARY_CODE);
    }

    /**
     * 【文章 29-7】【文章 27-12】FUNCTION LOAD REPLACE：覆盖同名库（重定义函数时用）。
     *
     * <p>不带 REPLACE 时重复 LOAD 同名库会报 "library already exists"；带 REPLACE 则原子替换。
     *
     * @return 库名 gavel_lib
     */
    public String loadLibraryReplace() {
        // 同 LOAD：批量串回复 → ValueOutput
        return (String) exec(new ValueOutput<>(ByteArrayCodec.INSTANCE), "FUNCTION", "LOAD", "REPLACE", LIBRARY_CODE);
    }

    /**
     * 【文章 29-7】【文章 27-12】FCALL 调用纯计算函数 gavel_add：numkeys=0，两个数走 ARGV。
     *
     * @param a 加数
     * @param b 加数
     * @return 两数之和（整数回复 → Long）
     */
    public Long fcallAdd(long a, long b) {
        // ★FCALL 整数回复 → IntegerOutput（get() 即 Long）：两参 execute 落默认
        // ByteArrayOutput，set(long) 直接抛 UnsupportedOperationException（云实测炸点）
        return (Long) exec(new IntegerOutput<>(ByteArrayCodec.INSTANCE),
                "FCALL", "gavel_add", "0", String.valueOf(a), String.valueOf(b));
    }

    /**
     * 【文章 29-7】【文章 27-12】FCALL 调用读键函数 gavel_get：numkeys=1，键走 KEYS。
     *
     * @param key 要读的键
     * @return 键值（批量串 → String）；键不存在返回 null
     */
    public String fcallGet(String key) {
        // 批量串/nil 回复 → ValueOutput（键不存在时 get() 回 null，norm 原样透传）
        return (String) exec(new ValueOutput<>(ByteArrayCodec.INSTANCE), "FCALL", "gavel_get", "1", key);
    }

    /**
     * 【文章 29-7】【文章 27-12】FCALL_RO 只读调用 gavel_get：因函数带 no-writes 标志，可路由到只读副本。
     *
     * @param key 要读的键
     * @return 键值（String）；键不存在返回 null
     */
    public String fcallRoGet(String key) {
        // 同 fcallGet：批量串/nil → ValueOutput
        return (String) exec(new ValueOutput<>(ByteArrayCodec.INSTANCE), "FCALL_RO", "gavel_get", "1", key);
    }

    /**
     * 【文章 29-7】【文章 27-12】FUNCTION LIST：列出已注册的库（数组回复 → List）。
     *
     * @return 库信息列表（规范化后的 List）
     */
    public Object listLibraries() {
        // FUNCTION LIST 回嵌套数组 → ArrayOutput（bulk 元素 byte[]/整数 Long/嵌套 List）
        return exec(new ArrayOutput<>(ByteArrayCodec.INSTANCE), "FUNCTION", "LIST");
    }

    /**
     * 【文章 29-7】【文章 27-12】FUNCTION DELETE：按库名删除一个库。
     *
     * @return 状态回复 OK（String）
     */
    public String deleteLibrary() {
        // +OK 状态回复 → StatusOutput（get() 即 String "OK"）
        return (String) exec(new StatusOutput<>(ByteArrayCodec.INSTANCE), "FUNCTION", "DELETE", "gavel_lib");
    }

    /**
     * 【文章 29-7】【文章 27-12】FUNCTION FLUSH：清空所有函数库（影响整个实例，测试用专属实例隔离）。
     *
     * @return 状态回复 OK（String）
     */
    public String flushFunctions() {
        // +OK 状态回复 → StatusOutput
        return (String) exec(new StatusOutput<>(ByteArrayCodec.INSTANCE), "FUNCTION", "FLUSH");
    }

    /**
     * 【文章 29-7】【文章 27-12】发原生 FUNCTION/FCALL 命令并规范化结果。
     * command 是命令名，args 是其余参数（统一转 UTF-8 字节）；output 由调用方
     * 按回复类型显式指定（陷阱见类头）。三参 execute 是 LettuceConnection 的扩展
     * （RedisConnection 接口未声明），getDelegate() 剥掉 StringRedisTemplate 的
     * DefaultStringRedisConnection 装饰（或 close-suppressing 代理）取原生连接。
     * norm 把 byte[] 转 String、List 递归，便于上层断言。
     */
    private Object exec(CommandOutput<byte[], byte[], ?> output, String command, String... args) {
        byte[][] raw = new byte[args.length][];
        for (int i = 0; i < args.length; i++) {
            raw[i] = args[i].getBytes(StandardCharsets.UTF_8);
        }
        Object result = stringRedisTemplate.execute((RedisCallback<Object>) conn ->
                ((LettuceConnection) ((DecoratedRedisConnection) conn).getDelegate())
                        .execute(command, output, raw));
        return norm(result);
    }

    /** 【文章 29-7】【文章 27-12】把 byte[] 规范成 String、List 递归规范，其余（Long/String/null）原样返回。 */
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