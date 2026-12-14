package com.example.gavel.demo.lua;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.Collections;

/**
 * 【文章 29-2】【文章 27-12】Lua 语法速成（五）：函数——多返回值、变长参数、闭包与递归。
 *
 * <p>为什么需要函数：脚本里把逻辑封装成函数才能复用与递归；多返回值是 Lua 的特色
 * （redis.pcall 的 ok,err 双返回、string.gsub 的串+次数都靠它）；变长参数 ... 与
 * select 是写通用工具函数的基础；闭包让函数携带状态。不认识这些，读不懂
 * redis.pcall 的返回模式，也写不出可复用的脚本逻辑。
 *
 * <p>机制：脚本经 DefaultRedisScript 包装由 StringRedisTemplate.execute 发到服务端
 * 单线程执行，结果就地算完回传，省往返。ReturnType 由构造第二参（String/Long）声明。
 * 不碰键故 keys 传空列表。
 *
 * <p>怎么实现：每个方法聚焦一个函数知识点，逐行 -- 注释，返回值用 | 或 , 拼接
 * 便于逐项断言。
 *
 * <p>同等或更优替代：函数是 Lua 语言基础，无替代。需注意 local function f 等价于
 * local f; f=function...，递归必须用 local function 形式（否则函数体内引用不到
 * 尚未赋值的名字）；多返回值在表达式中间位置只取第一个，要全取须放在末尾或用括号控制。
 */
@Component
public class LuaFunctionDemo {

    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 29-2】【文章 27-12】构造器注入字符串模板：函数演示返回字符串或整数。 */
    public LuaFunctionDemo(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 29-2】【文章 27-12】多返回值：一次返回多个值，调用方按需接收。
     *
     * <p>return a,b 返回两个值。调用方 local lo,hi=f() 全取；local only=f() 只取
     * 第一个（其余丢弃）。这是 redis.pcall 返回 ok,err、string.gsub 返回串+次数
     * 的底层机制。多返回值放在表达式中间位置时只取第一个。
     *
     * @return "3,9|3"：minmax(9,3) 全取得 3,9；只接收一个得 3
     */
    public String multipleReturns() {
        String lua = """
                local function minmax(a, b)        -- 返回较小值与较大值两个结果
                  if a < b then return a, b else return b, a end  -- return 后可跟多个值，用逗号分隔
                end
                local lo, hi = minmax(9, 3)        -- 全取：lo=3, hi=9
                local only = minmax(9, 3)          -- 只声明一个变量：只取第一个返回值 3，第二个丢弃
                return lo .. ',' .. hi .. '|' .. only  -- 拼成一行
                """;
        return evalString(lua);
    }

    /**
     * 【文章 29-2】【文章 27-12】变长参数 ... 与 select：select('#',...) 数个数、select(i,...) 取第 i 起。
     *
     * <p>... 收集所有实参。select('#',...) 返回实参个数（含 nil，比 # 可靠）；
     * select(i,...) 返回从第 i 个起的所有值，用括号 (select(i,...)) 强制只取第一个。
     * 这里用它们写一个求和函数。
     *
     * @return "6|3"：1+2+3=6，共 3 个参数
     */
    public String varargsSum() {
        String lua = """
                local function sum(...)            -- ... 收集所有实参
                  local n = select('#', ...)       -- select('#',...) 返回实参个数（含 nil，比 # 可靠）
                  local total = 0                  -- 累加器
                  for i = 1, n do                  -- 逐个取出
                    total = total + (select(i, ...))  -- select(i,...) 返回第 i 起所有值，括号强制只取第一个参与加法
                  end
                  return total .. '|' .. n         -- 返回和与个数
                end
                return sum(1, 2, 3)                -- 调用：和 6，个数 3
                """;
        return evalString(lua);
    }

    /**
     * 【文章 29-2】【文章 27-12】select('#',...) 精确计数：即使含 nil 也不漏。
     *
     * <p>#{...} 遇 nil 空洞会少算（长度未定义），而 select('#',...) 按实际传入
     * 个数计，含 nil 也准确。这是变长参数计数的可靠方式。
     *
     * @return 3：传入 1,nil,3 共三个参数
     */
    public Long varargsCount() {
        String lua = """
                local function count(...)          -- 变长参数
                  return select('#', ...)          -- 精确计数：1,nil,3 共 3 个（# 遇 nil 会少算，select 不会）
                end
                return count(1, nil, 3)            -- 调用返回 3
                """;
        return evalLong(lua);
    }

    /**
     * 【文章 29-2】【文章 27-12】闭包与 upvalue：内层函数捕获外层局部变量，各实例独立。
     *
     * <p>makeCounter 返回一个内层函数，它捕获外层的 local n（称 upvalue）。每次
     * 调用 makeCounter 产生独立的 n，故两个计数器互不影响。闭包让函数携带私有状态，
     * 是写"有记忆的函数"的标准手法。
     *
     * @return "3|1"：c1 调三次得 3，c2 调一次得 1（各自独立）
     */
    public String closureUpvalue() {
        String lua = """
                local function makeCounter()       -- 计数器工厂
                  local n = 0                      -- 外层局部变量，将被内层函数捕获为 upvalue
                  return function()                -- 返回内层函数（闭包）
                    n = n + 1                      -- 修改捕获的 upvalue，状态在多次调用间保留
                    return n
                  end
                end
                local c1 = makeCounter()           -- 第一个计数器，持有独立的 n
                local c2 = makeCounter()           -- 第二个计数器，n 与 c1 互不影响
                c1()                               -- c1 第一次调用：n=1（作为语句调用，丢弃返回值）
                c1()                               -- c1 第二次调用：n=2
                return c1() .. '|' .. c2()         -- c1 第三次得 3；c2 第一次得 1
                """;
        return evalString(lua);
    }

    /**
     * 【文章 29-2】【文章 27-12】函数是一等值：可作参数传递、存进 table、匿名定义。
     *
     * <p>函数可以像普通值一样赋给变量、存进 table、作为参数传给别的函数（高阶函数）。
     * apply(f,x) 接收函数并调用；handlers 表把函数当值存；匿名 function(x)...end
     * 直接作值。这是 Lua 函数式写法的基础。
     *
     * @return "10|8|-3"
     */
    public String functionAsValue() {
        String lua = """
                local function apply(f, x) return f(x) end  -- 高阶函数：接收函数 f 并调用
                local function double(x) return x * 2 end   -- 普通函数，将作为值传递
                local handlers = {                          -- table 把函数当值存
                  double = double,                          -- 存入已命名函数
                  neg = function(x) return -x end,          -- 匿名函数直接作值（尾逗号合法）
                }
                return apply(double, 5) .. '|' .. handlers.double(4) .. '|' .. handlers.neg(3)  -- 10 | 8 | -3
                """;
        return evalString(lua);
    }

    /**
     * 【文章 29-2】【文章 27-12】递归：local function 形式让函数体内能引用自身。
     *
     * <p>local function fact(n) 等价于 local fact; fact=function(n)...，关键在于
     * 先声明 local 名字再赋值，使函数体内的 fact 引用到自身。若写成
     * local fact=function(n)... fact(n-1) ... 则函数体里的 fact 在定义时还未赋值，
     * 递归会失败。这里算 6 的阶乘。
     *
     * @return 720：6! = 720
     */
    public Long recursion() {
        String lua = """
                local function fact(n)             -- local function 形式：先声明 local 名再赋值，函数体内可引用自身
                  if n <= 1 then return 1 end      -- 递归基：0! 与 1! 都是 1
                  return n * fact(n - 1)           -- 递归步：n! = n * (n-1)!
                end
                return fact(6)                     -- 6! = 720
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