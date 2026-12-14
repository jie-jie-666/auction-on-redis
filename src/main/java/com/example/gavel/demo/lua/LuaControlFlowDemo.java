package com.example.gavel.demo.lua;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.Collections;

/**
 * 【文章 29-2】【文章 27-12】Lua 语法速成（四）：控制流——分支与四种循环。
 *
 * <p>为什么需要控制流：脚本里的条件判断（价格分级、库存是否充足）、批量处理
 * （遍历多个键累加）、重试与查找（循环到命中即止）都靠控制流。Lua 的循环有四种
 * 且各有适用场景，repeat-until 的"至少执行一次"、Lua 5.1 没有 continue/goto，
 * 都是和 Java 不同、容易写错的点。
 *
 * <p>机制：脚本经 DefaultRedisScript 包装由 StringRedisTemplate.execute 发到服务端
 * 单线程执行，结果就地算完回传，省往返。ReturnType 由构造第二参（String/Long）声明。
 * 不碰键故 keys 传空列表。
 *
 * <p>怎么实现：每个方法聚焦一种控制流结构，逐行 -- 注释，返回值用 | 拼接或单值
 * 便于断言。
 *
 * <p>同等或更优替代：控制流是 Lua 语言基础，无替代。需特别注意 Redis 内嵌 Lua 5.1
 * 没有 goto（5.2+ 才引入）也没有 continue，跳过本次迭代只能用 if 包裹循环体，
 * 提前退出用 break。
 */
@Component
public class LuaControlFlowDemo {

    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 29-2】【文章 27-12】构造器注入字符串模板：控制流演示返回字符串或整数。 */
    public LuaControlFlowDemo(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 29-2】【文章 27-12】if/elseif/else：多分支条件判断（按价格分级）。
     *
     * <p>if 条件 then ... elseif 条件 then ... else ... end。条件按真值规则判断
     * （只有 nil/false 为假）。elseif 可多个，自上而下命中第一个为真的分支。
     * 注意 end 收尾，漏写 end 是编译错误。
     *
     * @return "high|mid|low"：1500→high、500→mid、50→low
     */
    public String ifElseifElse() {
        String lua = """
                local function grade(price)        -- local function 定义局部函数（递归与闭包见 LuaFunctionDemo）
                  if price >= 1000 then            -- 第一分支：价格 >= 1000
                    return 'high'                  -- 命中即返回，后续分支不再判断
                  elseif price >= 100 then         -- 第二分支：100 <= 价格 < 1000
                    return 'mid'
                  else                             -- 兜底分支：价格 < 100
                    return 'low'
                  end                              -- if 结构必须以 end 收尾，漏写会编译失败
                end
                return grade(1500) .. '|' .. grade(500) .. '|' .. grade(50)  -- 三次调用覆盖三个分支
                """;
        return evalString(lua);
    }

    /**
     * 【文章 29-2】【文章 27-12】numeric for：计数循环，可指定步长（含负步长倒序）。
     *
     * <p>for i=初值,终值[,步长] do ... end。步长默认 1；负步长可倒序遍历。
     * 循环变量 i 是局部的，循环结束后不可见。这是按固定次数迭代的标准写法。
     *
     * @return "15|10,8,6,4,2"：1..5 累加 15；步长 -2 从 10 倒序到 2
     */
    public String numericFor() {
        String lua = """
                local sum = 0                      -- 累加器
                for i = 1, 5 do sum = sum + i end  -- 计数循环 i=1..5 步长默认 1，累加得 15
                local down = {}                    -- 收集倒序序列
                for i = 10, 1, -2 do down[#down + 1] = i end  -- 步长 -2：i=10,8,6,4,2（到小于终值 1 停）
                return sum .. '|' .. table.concat(down, ',')  -- 拼成一行
                """;
        return evalString(lua);
    }

    /**
     * 【文章 29-2】【文章 27-12】generic for：配合 pairs 迭代器遍历 table 所有键值。
     *
     * <p>for k,v in 迭代器 do ... end。pairs(t) 返回遍历所有键的迭代器，ipairs(t)
     * 返回按序遍历数组部分的迭代器（见 LuaTableDemo）。这里用 pairs 把哈希表的值
     * 累加。generic for 是遍历集合的统一写法。
     *
     * @return 60：10+20+30
     */
    public Long genericFor() {
        String lua = """
                local prices = {a = 10, b = 20, c = 30}  -- 哈希表：三个键值对
                local total = 0                          -- 累加器
                for k, v in pairs(prices) do total = total + v end  -- generic for 配合 pairs 遍历每个键值，累加值（顺序不保证但和确定）
                return total                             -- 返回整数 60
                """;
        return evalLong(lua);
    }

    /**
     * 【文章 29-2】【文章 27-12】while：先判条件再执行，条件为假一次都不执行。
     *
     * <p>while 条件 do ... end。每轮先判条件，为真才执行循环体。与 repeat-until
     * 相反（后者先执行再判）。条件初始即假时循环体一次都不跑。
     *
     * @return "5|0"：循环 5 次后 n 减到 0
     */
    public String whileLoop() {
        String lua = """
                local n = 5                        -- 倒计时初值
                local steps = 0                    -- 记录循环次数
                while n > 0 do                     -- 先判条件：n>0 才执行
                  n = n - 1                        -- 每轮减 1
                  steps = steps + 1                -- 计数加 1
                end                                -- 回到 while 重新判条件，n=0 时退出
                return steps .. '|' .. n           -- 共 5 次，n 终值 0
                """;
        return evalString(lua);
    }

    /**
     * 【文章 29-2】【文章 27-12】repeat-until：先执行再判条件，至少执行一次。
     *
     * <p>repeat ... until 条件。每轮先执行循环体再判条件，条件为真时退出——
     * 与 while 的判断时机相反，故循环体至少执行一次。即使 until 条件恒真，
     *  body 也已跑过一遍。适合"先做再检查"的场景。
     *
     * @return "3|11"：n 累加到 3 退出；m 即便 until true 也已执行一次变 11
     */
    public String repeatUntil() {
        String lua = """
                local n = 0                        -- 初值 0
                repeat                             -- 先执行循环体
                  n = n + 1                        -- 每轮加 1
                until n >= 3                       -- 再判条件：n>=3 为真时退出，故 n 终值 3
                local m = 10                       -- 初值 10
                repeat m = m + 1 until true        -- until 恒真，但 body 已先执行一次 → m=11（证明至少执行一次）
                return n .. '|' .. m               -- 拼成一行
                """;
        return evalString(lua);
    }

    /**
     * 【文章 29-2】【文章 27-12】break 提前退出循环；Lua 5.1 没有 continue/goto。
     *
     * <p>break 立即跳出当前循环。Lua 5.1 没有 continue（跳过本次迭代）也没有
     * goto（5.2+ 才引入），要跳过某次迭代只能用 if 把循环体包起来。这里演示
     * 查找到目标即 break，避免无谓的后续迭代。
     *
     * @return 7：命中 i==7 即 break
     */
    public Long breakExample() {
        String lua = """
                local found = 0                    -- 记录命中值
                for i = 1, 100 do                  -- 最多迭代 100 次
                  if i == 7 then                   -- 命中目标
                    found = i                      -- 记录
                    break                          -- 立即跳出循环，不再迭代 8..100
                  end                              -- if 收尾
                end                                -- for 收尾
                return found                       -- 返回 7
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