package com.example.gavel.demo.lua;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.Collections;

/**
 * 【文章 29-2】【文章 27-12】Lua 语法速成（六）：pcall 与 error——保护调用与错误处理。
 *
 * <p>为什么需要 pcall：脚本里某步可能失败（值格式不对、除零、命令报错），直接调用
 * 会中断整段脚本；用 pcall（protected call）包裹则能捕获错误、拿到错误信息后继续
 * 执行后续逻辑。这是写健壮脚本的基础，也是理解 redis.pcall 与 redis.call 差异
 * （见 RedisCallVsPcallDemo）的前置知识。
 *
 * <p>机制：脚本经 DefaultRedisScript 包装由 StringRedisTemplate.execute 发到服务端
 * 单线程执行，结果就地算完回传，省往返。ReturnType 由构造第二参声明。不碰键故
 * keys 传空列表。
 *
 * <p>怎么实现：每个方法聚焦一个错误处理知识点，逐行 -- 注释，返回值用 | 或 ,
 * 拼接便于逐项断言。
 *
 * <p>同等或更优替代：pcall 是 Lua 内置保护调用，无替代。关键边界：pcall 只能捕获
 * 运行时错误，捕获不了编译错误——脚本编译失败时整段一行都不执行，pcall 根本没机会
 * 运行。error 的级别参数控制错误信息里位置前缀指向哪一层调用（0 无前缀、1 指向
 * error 调用处、2 指向调用者）。
 */
@Component
public class LuaPcallDemo {

    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 29-2】【文章 27-12】构造器注入字符串模板：pcall 演示返回字符串或整数。 */
    public LuaPcallDemo(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 29-2】【文章 27-12】pcall 返回模式：成功 true+结果，失败 false+错误信息。
     *
     * <p>pcall(f) 保护调用 f：成功返回 true 后跟 f 的所有返回值；失败返回
     * false 加错误信息字符串，且不会中断外层脚本。error(msg,0) 主动抛错，级别 0
     * 去掉位置前缀使消息恰为 msg。对比成功与失败两种返回模式。
     *
     * @return "true,42|false,boom"
     */
    public String pcallCatchesRuntimeError() {
        String lua = """
                local ok1, r1 = pcall(function() return 42 end)        -- 保护调用成功：ok1=true，r1=42
                local ok2, r2 = pcall(function() error('boom', 0) end) -- 保护调用内抛错：ok2=false，r2='boom'（级别0去位置前缀），外层不中断
                return tostring(ok1) .. ',' .. r1 .. '|' .. tostring(ok2) .. ',' .. r2  -- 拼成一行对比两种模式
                """;
        return evalString(lua);
    }

    /**
     * 【文章 29-2】【文章 27-12】error 级别参数：0 无位置前缀、1 指向 error 调用处、2 指向调用者。
     *
     * <p>error(msg,level) 的 level 决定错误信息前缀 "chunkname:line:" 指向哪一层：
     * 0 不加前缀；1（默认）指向调用 error 的那行；2 指向调用"调用 error 的函数"
     * 的那行（用于把责任归到上层调用者）。这里用 Lua 调用者确保 level 2 能取到行号。
     *
     * @return "nopos|user_script:N: withpos|user_script:M: blame"（N/M 为行号）
     */
    public String errorLevelControlsPosition() {
        String lua = """
                local ok0, e0 = pcall(function() error('nopos', 0) end)    -- 级别0：错误信息无前缀，恰为 'nopos'
                local ok1, e1 = pcall(function() error('withpos', 1) end)  -- 级别1：前缀指向 error 调用行 → user_script:行号: withpos
                local function inner() error('blame', 2) end               -- 级别2：前缀指向调用 inner 的那行
                local function outer() inner() end                         -- outer 调用 inner，故 blame 的行号落在 outer 内
                local ok2, e2 = pcall(outer)                               -- 保护调用 outer，捕获 level2 错误
                return e0 .. '|' .. e1 .. '|' .. e2                        -- 拼成一行对比三种级别的前缀差异
                """;
        return evalString(lua);
    }

    /**
     * 【文章 29-2】【文章 27-12】pcall 传参与多返回值：pcall(f,a,b) 把参数传给 f。
     *
     * <p>pcall(f, args...) 会把 args 传给 f，成功时返回 true 加 f 的返回值。
     * 这里用除法函数演示：正常除返回商，除零抛错被 pcall 捕获返回 false+消息。
     *
     * @return "true,5|false,divide by zero"
     */
    public String pcallPassesArguments() {
        String lua = """
                local function div(a, b)                       -- 除法函数
                  if b == 0 then error('divide by zero', 0) end -- 除零主动抛错（级别0去前缀）
                  return a / b                                 -- 正常返回商
                end
                local ok1, r1 = pcall(div, 10, 2)              -- 传参 10,2：成功 true,5
                local ok2, r2 = pcall(div, 10, 0)              -- 传参 10,0：除零被捕获 false,'divide by zero'
                return tostring(ok1) .. ',' .. r1 .. '|' .. tostring(ok2) .. ',' .. r2  -- 拼成一行
                """;
        return evalString(lua);
    }

    /**
     * 【文章 29-2】【文章 27-12】pcall 捕获不了编译错误：脚本编译失败时整段不执行。
     *
     * <p>本方法故意让脚本含语法错误（if 缺少 end）。编译发生在执行之前，整段脚本
     * 一行都不会跑，pcall 根本没机会运行，调用方直接收到编译异常。这提醒读者：
     * pcall 只保护运行时错误，语法错误必须在写脚本时就避免。
     *
     * @return 正常情况下不会返回——脚本编译失败抛出异常
     */
    public Long compileErrorBypassesPcall() {
        String lua = """
                local ok = pcall(function()        -- 这行本身合法，但整段脚本因下面缺 end 而编译失败
                  return 1                         -- pcall 内的函数体
                end)                               -- pcall 调用结束
                if true then                       -- 开一个 if 块
                  return 2                         -- if 体
                -- 故意缺少 end：if 块未闭合，编译期报 "'end' expected"，pcall 无法挽救
                """;
        return evalLong(lua);
    }

    /**
     * 【文章 29-2】【文章 27-12】把 Lua 文本包装成返回字符串的脚本并执行。
     * DefaultRedisScript 第二参 String.class 即 ReturnType.VALUE 语义；keys 传空列表。
     */
    private String evalString(String lua) {
        DefaultRedisScript<String> script = new DefaultRedisScript<>(lua, String.class);
        return stringRedisTemplate.execute(script, Collections.emptyList());
    }

    /**
     * 【文章 29-2】【文章 27-12】把 Lua 文本包装成返回整数的脚本并执行。
     * DefaultRedisScript 第二参 Long.class 即 ReturnType.INTEGER 语义；keys 传空列表。
     */
    private Long evalLong(String lua) {
        DefaultRedisScript<Long> script = new DefaultRedisScript<>(lua, Long.class);
        return stringRedisTemplate.execute(script, Collections.emptyList());
    }
}