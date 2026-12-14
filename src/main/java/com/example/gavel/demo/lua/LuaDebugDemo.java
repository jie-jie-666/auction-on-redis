package com.example.gavel.demo.lua;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.Collections;
import java.util.List;

/**
 * 【文章 29-11】【文章 27-12】调试排错：脚本在服务端黑盒执行，如何把诊断信息捞出来。
 *
 * <p>为什么需要专门的调试手段：Lua 脚本经 EVAL 发到服务端单线程执行，出错只回一行文案，
 * 不像 Java 能打断点、看变量、打日志到控制台。脚本里的中间值、键状态、被吞掉的错误，默认
 * 全都看不见。不懂调试手段，脚本 bug 只能靠猜，定位成本极高。
 *
 * <p>机制：(1) redis.log(级别, 消息) 把诊断写进"服务端日志"（不是客户端返回值），四级别
 * LOG_DEBUG/LOG_VERBOSE/LOG_NOTICE/LOG_WARNING，受服务端 loglevel 配置过滤（默认 notice，
 * 故 debug/verbose 默认不输出）。(2) redis.pcall 包裹命令，出错返回错误表 {err=...} 而非中断，
 * 可把错误记录下来继续执行。(3) type/exists/strlen 等命令在脚本内探测键状态，拼成诊断串返回。
 * (4) 单步调试用 LDB：EVAL --ldb 进入调试模式，配合 redis.breakpoint()/redis.debug()（本类不
 * 演示，需调试模式且会阻塞服务端，仅排障时临时用）。
 *
 * <p>怎么实现：三个方法——logAtFourLevels 打四级别日志、diagnoseKeyState 返回键的类型/存在/长度、
 * logCaughtError 用 pcall 捕获错误并记录后继续。返回值都是可断言的诊断串。
 *
 * <p>同等或更优替代：生产排错优先 redis.log + pcall 兜底记录；复杂逻辑应在客户端拆成可单测的
 * 小步，而不是塞进长脚本黑盒调试（长脚本还会阻塞整个服务端）。云侧事实：早期可用 Lua print()
 * 输出到日志，7.0（#10651）起 print 被移除，统一用 redis.log；8.2.13 同样只认 redis.log。
 */
@Component
public class LuaDebugDemo {

    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 29-11】【文章 27-12】构造器注入字符串模板：调试脚本经 execute(script, keys) 执行，返回诊断串。 */
    public LuaDebugDemo(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 29-11】【文章 27-12】四级别日志：redis.log 写服务端日志，不影响脚本返回值。
     *
     * <p>DEBUG/VERBOSE 最细，默认 loglevel=notice 下不输出；NOTICE 是默认阈值；WARNING 一定输出。
     * 日志落到服务端日志文件而非客户端，故脚本仍返回标记串证明四条日志语句都执行了。排错时把
     * 服务端 loglevel 调到 debug 即可看到全部。
     *
     * @return 标记串 logged-4
     */
    public String logAtFourLevels() {
        String lua = """
                redis.log(redis.LOG_DEBUG, '调试级：最细粒度，默认 loglevel 下不输出')   -- redis.log(级别, 消息)：写服务端日志；LOG_DEBUG 最细
                redis.log(redis.LOG_VERBOSE, '详细级：比 debug 略粗，默认也不输出')      -- LOG_VERBOSE 详细级
                redis.log(redis.LOG_NOTICE, '注意级：默认 loglevel=notice 会输出')       -- LOG_NOTICE 注意级，默认阈值
                redis.log(redis.LOG_WARNING, '警告级：高于阈值，一定输出')               -- LOG_WARNING 警告级
                return 'logged-4'                                                       -- 日志写服务端不影响返回值；返回标记证明四条都执行了
                """;
        return eval(lua, Collections.emptyList());
    }

    /**
     * 【文章 29-11】【文章 27-12】键状态诊断：在脚本内探测类型/存在/长度，拼成诊断串返回。
     *
     * <p>TYPE 返回状态回复，在 Lua 里是表 {ok='类型名'}，取 .ok 得字符串；键不存在时类型为 none。
     * EXISTS 返回 1/0，STRLEN 返回字符串长度（键不存在返回 0）。这是"脚本内自查键状态"的常用手法。
     *
     * @param key 待诊断的键
     * @return 形如 string|1|5（类型|存在|长度）；键不存在为 none|0|0
     */
    public String diagnoseKeyState(String key) {
        String lua = """
                local t = redis.call('type', KEYS[1])      -- TYPE 返回状态回复，Lua 里是表 {ok='string'}，取 .ok 得类型名
                local e = redis.call('exists', KEYS[1])    -- EXISTS 返回 1/0：键是否存在
                local l = redis.call('strlen', KEYS[1])    -- STRLEN 返回字符串长度；键不存在返回 0（非字符串类型会报 WRONGTYPE）
                return t.ok .. '|' .. e .. '|' .. l        -- 拼成 类型|存在|长度 诊断串；.. 是拼接，数字自动转字符串
                """;
        return eval(lua, List.of(key));
    }

    /**
     * 【文章 29-11】【文章 27-12】捕获并记录错误：pcall 包裹易错命令，出错记日志后继续，不中断脚本。
     *
     * <p>redis.pcall 出错返回错误表 {err=...} 而非抛断脚本。检测到 err 就 redis.log 记到服务端日志，
     * 同时把错误文案拼进返回值让客户端也能看到——这是"容错 + 留痕"的排错模式。对比 redis.call：
     * 出错直接中断，错误前的写不回滚（见原子性边界）。
     *
     * @param key 目标键（若值非整数，INCR 会失败被 pcall 捕获）
     * @return 失败为 caught|错误文案；成功为 ok|结果
     */
    public String logCaughtError(String key) {
        String lua = """
                local r = redis.pcall('incr', KEYS[1])     -- pcall 包裹 INCR：出错不中断，返回错误表 {err='...'}
                if r.err then                              -- 有 err 字段说明命令失败
                  redis.log(redis.LOG_WARNING, r.err)      -- 把错误文案写进服务端日志便于排错（不影响脚本继续）
                  return 'caught|' .. r.err                -- 返回 caught|错误文案，让客户端也看到诊断
                else
                  return 'ok|' .. r                        -- 成功则返回 ok|结果
                end
                """;
        return eval(lua, List.of(key));
    }

    /** 【文章 29-11】【文章 27-12】执行返回字符串的脚本：DefaultRedisScript 声明 String 结果类型，keys 填进 KEYS。 */
    private String eval(String lua, List<String> keys) {
        DefaultRedisScript<String> script = new DefaultRedisScript<>(lua, String.class);
        return stringRedisTemplate.execute(script, keys);
    }
}