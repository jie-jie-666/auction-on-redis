package com.example.gavel.demo.lua;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.Collections;

/**
 * 【文章 29-2】【文章 27-12】Lua 语法速成（一）：变量、类型、运算符与多赋值。
 *
 * <p>为什么需要这些语法：Redis 脚本就是用 Lua 写的，读者完全不会 Lua 也能上手——
 * 但必须先认识它的变量声明、八种基本类型里最常用的几种、以及和 Java 截然不同的
 * 运算符规则。不认识这些，后面任何一条生产脚本（解锁、限流、扣库存）都读不懂，
 * 更谈不上改。本类把"读懂脚本"所需的最小语法集合逐条跑通。
 *
 * <p>机制：每个方法把一段 Lua 文本交给 {@link DefaultRedisScript} 包装，再通过
 * {@link StringRedisTemplate#execute} 发送到 Redis 服务端执行。Redis 单线程串行
 * 执行脚本，脚本在服务端就地算完只回传一个结果，省去"读→客户端算→写"的多次往返。
 * DefaultRedisScript 构造时传入的 Class（String/Long）就是 ReturnType——它告诉
 * 客户端把 Redis 协议回复反序列化成哪种 Java 类型；KEYS 走 keys 列表、ARGV 走
 * 可变参数，本类纯语法演示不碰键，故 keys 传空列表。
 *
 * <p>怎么实现：每个方法聚焦一个语法点，脚本内每行都有 -- 注释说明"这是什么语法、
 * 干什么、为什么、不这么写会怎样"，返回值用 | 或 , 拼成字符串便于逐项断言。
 *
 * <p>同等或更优替代：语法本身是 Lua 语言基础，没有"替代"可言——它是写 Redis 脚本
 * 的前置知识。若只想验证某条表达式，也可用 redis-cli 的 EVAL 直接试，但 EVAL 正是
 * 本类走的同一条服务端通道，没有更优路径。
 */
@Component
public class LuaSyntaxDemo {

    private final StringRedisTemplate stringRedisTemplate;

    /**
     * 【文章 29-2】【文章 27-12】构造器注入字符串模板。
     * 纯语法演示的返回值都是字符串或整数，StringRedisTemplate 键值全用
     * StringRedisSerializer，不会给 ARGV 裹上 JSON 引号（序列化陷阱见
     * LuaSpringSerializerTrapDemo），最适合做语法实验。
     */
    public LuaSyntaxDemo(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 29-2】【文章 27-12】local 与全局变量、块级作用域与遮蔽。
     *
     * <p>Lua 的 local 是词法作用域：从声明处到所在块结束可见；内层块可以声明
     * 同名 local 遮蔽外层。Redis 沙箱禁止脚本创建全局变量（写全局直接报错，
     * 详见 LuaSandboxDemo），所以脚本里一律用 local——这既是语法习惯也是硬约束。
     *
     * @return 外层 x 的值 "outer"，证明内层遮蔽不会污染外层
     */
    public String localVsGlobal() {
        String lua = """
                local x = 'outer'      -- local 声明局部变量 x，作用域到本块结束；不写 local 就是全局赋值，Redis 沙箱会直接报错
                do                     -- do...end 开一个独立块，用来演示作用域边界
                  local x = 'inner'    -- 内层同名 local 遮蔽外层 x，只在本块内有效；去掉 local 会变成全局写而报错
                end                    -- 块结束，内层 x 随之销毁
                return x               -- 回到外层 x，仍是 'outer'；若内层没写 local，这里读到的就会被改写
                """;
        return evalString(lua);
    }

    /**
     * 【文章 29-2】【文章 27-12】八种类型里最常用的六种：nil/boolean/number/string/table/function。
     *
     * <p>type(x) 返回类型名字符串。Lua 是动态类型，变量本身无类型，值才有。
     * number 不分整型浮点（内部都是双精度），这点和 Java 的 int/long/double 不同，
     * 也是返回值转换时"小数被截断"的根源（见 LuaReturnConversionDemo）。
     *
     * @return 六种类型名用 | 拼接："nil|boolean|number|string|table|function"
     */
    public String typeTour() {
        String lua = """
                local n = nil                  -- nil 表示"没有值"，是独立类型而非空指针；未初始化的 local 默认就是 nil
                local b = true                 -- boolean 只有 true/false 两个值
                local num = 42                 -- number：整数与小数统一为 number，内部双精度浮点
                local s = 'gavel'              -- string：单引号双引号等价，不可变字节序列
                local t = {}                   -- table：唯一的复合结构，数组与哈希都靠它
                local f = function() end       -- function：函数是一等值，可赋给变量
                return type(n) .. '|' .. type(b) .. '|' .. type(num) .. '|' .. type(s) .. '|' .. type(t) .. '|' .. type(f)  -- type 返回类型名，.. 把结果拼成一行便于断言
                """;
        return evalString(lua);
    }

    /**
     * 【文章 29-2】【文章 27-12】真值规则：只有 nil 和 false 为假，0 与空串都是真。
     *
     * <p>这是和 Java/C 最大的差异之一：很多语言把 0、""、空集合当假，Lua 不。
     * 写条件判断时若沿用"0 即假"的直觉，会把合法的 0 价格、0 库存误判为缺失，
     * 造成业务漏洞。not 取反、and/or 短路都建立在这条真值规则上。
     *
     * @return "true|true|false|false"：not nil、not false 为真；not 0、not '' 为假
     */
    public String truthiness() {
        String lua = """
                local r = {}                       -- 用 table 当动态数组收集每步结果
                r[#r + 1] = tostring(not nil)      -- not nil = true；#r 取当前长度，+1 即追加到末尾（table 数组部分 1-based）
                r[#r + 1] = tostring(not false)    -- not false = true
                r[#r + 1] = tostring(not 0)        -- not 0 = false！0 是真值，这是 Lua 与多数语言的关键差异
                r[#r + 1] = tostring(not '')       -- not '' = false！空串也是真值
                return table.concat(r, '|')        -- 把数组用 | 连成字符串返回；concat 只接受字符串/数字元素
                """;
        return evalString(lua);
    }

    /**
     * 【文章 29-2】【文章 27-12】and/or 返回操作数本身而非布尔，短路求值与默认值惯用法。
     *
     * <p>Lua 的 a and b：a 为假返回 a，否则返回 b；a or b：a 为真返回 a，否则返回 b。
     * 因此 "x = x or 默认值" 是补默认值的惯用法，"a and a.b" 是 nil 安全导航。
     * 短路意味着右侧可能根本不执行——把 error() 放在 and 右侧可验证它没被触发。
     * 注意 false or nil 返回 nil（false 为假故取右侧），这类边界容易踩坑。
     *
     * @return "fallback|set|nil|nil"
     */
    public String andOrShortCircuit() {
        String lua = """
                local a = nil                      -- 故意置 nil，演示 or 补默认值
                local b = a or 'fallback'          -- a 为假 → 取右侧 'fallback'；这是补默认值惯用法
                local c = 'set' or 'fallback'      -- 'set' 为真 → 短路取左侧，右侧根本不求值
                local d = nil and error('never')   -- nil 为假 → and 短路返回 nil，error 不会执行（否则脚本就中断了）
                local e = false or nil             -- false 为假 → 取右侧 nil；说明 or 不保证返回非 nil
                return b .. '|' .. c .. '|' .. tostring(d) .. '|' .. tostring(e)  -- tostring 把 nil 转成 'nil' 字符串，避免 .. 拼接 nil 报错
                """;
        return evalString(lua);
    }

    /**
     * 【文章 29-2】【文章 27-12】拼接运算符 ..、长度运算符 #、字符串与数字的自动转换。
     *
     * <p>.. 把两侧转成字符串再拼接（数字自动转字符串）；# 对字符串返回字节数、
     * 对 table 返回数组部分长度。算术运算里字符串会自动转数字（'10'+5=15），
     * 但比较运算里字符串与数字绝不互转（'1'==1 为 false，见 comparisonRules）。
     * 拼接 nil 会直接报错，所以拼未知值前要先 tostring 或补默认值。
     *
     * @return "lot-42|15|5"
     */
    public String concatAndLength() {
        String lua = """
                local s = 'lot-' .. 42             -- .. 拼接：数字 42 自动转字符串 '42'，结果 'lot-42'；若右侧是 nil 会报 concatenate a nil value
                local n = '10' + 5                 -- 算术里字符串自动转数字：'10'→10，结果 15；这是 Lua 少有的隐式转换
                local len = #'gavel'               -- # 对字符串返回字节长度 5（注意是字节不是字符，中文见 LuaStringDemo）
                return s .. '|' .. n .. '|' .. len  -- n、len 是数字，.. 再次自动转字符串拼成一行
                """;
        return evalString(lua);
    }

    /**
     * 【文章 29-2】【文章 27-12】比较规则：跨类型不互转、字符串按字典序、~= 表示不等。
     *
     * <p>== 比较时类型不同直接 false（'1'==1 为 false），不会像算术那样隐式转换；
     * 两个字符串比较按字节字典序，所以 '10'<'9' 为 true（首字符 '1'<'9'），
     * 这与数值大小直觉相反，拿字符串当数字比大小是常见 bug。1==1.0 为 true
     * 因为 number 内部统一双精度。不等于写作 ~=（不是 != 或 <>）。
     *
     * @return "false|true|true|true"
     */
    public String comparisonRules() {
        String lua = """
                local r = {}                       -- 收集四个比较结果
                r[#r + 1] = tostring('1' == 1)     -- false：字符串与数字类型不同，== 不互转直接假
                r[#r + 1] = tostring('10' < '9')   -- true：两个字符串按字典序，'1'<'9'，与数值 10>9 相反
                r[#r + 1] = tostring(1 == 1.0)     -- true：number 不分整浮，1 与 1.0 是同一个双精度值
                r[#r + 1] = tostring(1 ~= 2)       -- true：~= 是 Lua 的不等于运算符
                return table.concat(r, '|')        -- 拼成一行返回
                """;
        return evalString(lua);
    }

    /**
     * 【文章 29-2】【文章 27-12】没有 ++/--/+= 这类复合赋值运算符（编译期就报错）。
     *
     * <p>Lua 5.1（Redis 内嵌版本）不支持 x++、x+=1、位运算符 & 等。自增只能写
     * x = x + 1。本方法故意执行含 x++ 的脚本，它在编译阶段就失败（整段脚本一行
     * 都不会执行），调用方会收到异常。测试据此断言错误文案，提醒读者别把 Java
     * 习惯带进 Lua。
     *
     * @return 正常情况下不会返回——脚本编译失败抛出异常
     */
    public Long noIncrementOperator() {
        String lua = """
                local x = 1                        -- 声明局部变量
                x++                                -- 非法：Lua 没有 ++ 运算符，编译期报 "'=' expected near '+'"，必须写 x = x + 1
                return x                           -- 这行永远到不了，因为上一行编译就失败
                """;
        return evalLong(lua);
    }

    /**
     * 【文章 29-2】【文章 27-12】多重赋值与交换：右侧先整体求值，多余丢弃、不足补 nil。
     *
     * <p>Lua 支持 a,b = b,a 一行交换，因为右侧表达式先用旧值全部算完再依次赋给
     * 左侧。据此 a,b = b,a+1 得到的是旧 b 与旧 a+1。右侧值多于左侧变量则多余丢弃，
     * 少于则缺的补 nil。这条规则是读多返回值函数（见 LuaFunctionDemo）的基础。
     *
     * @return "2,1|nil|2|2,2"：交换后 a=2,b=1；d 补 nil；f 取第二个值 2；g,h=b,a+1 得 2,2
     */
    public String multipleAssignmentAndSwap() {
        String lua = """
                local a, b = 1, 2                  -- 多重赋值：a=1, b=2
                a, b = b, a                        -- 交换：右侧先用旧值算出 (2,1) 再赋回，无需临时变量
                local c, d = 5                     -- 右侧只有一个值：c=5，d 不足补 nil
                local e, f = 1, 2, 3               -- 右侧三个值：e=1, f=2，多余的 3 被丢弃
                local g, h = 1, 2                  -- 先置 g=1, h=2
                g, h = h, g + 1                    -- 右侧用旧值：h=2, g+1=2 → g=2, h=2（不是 3，因为右侧先整体求值）
                return a .. ',' .. b .. '|' .. tostring(d) .. '|' .. f .. '|' .. g .. ',' .. h  -- 拼成一行；d 是 nil 故用 tostring
                """;
        return evalString(lua);
    }

    /**
     * 【文章 29-2】【文章 27-12】把 Lua 文本包装成返回字符串的脚本并执行。
     *
     * <p>DefaultRedisScript(lua, String.class) 第二参即 ReturnType.VALUE 的语义：
     * 期望 Redis 回传 bulk string，客户端反序列化为 Java String。execute 第二参
     * keys 列表对应脚本里的 KEYS 数组（集群路由依据），本类不碰键故传空列表；
     * 没有 ARGV 故不传可变参数。首次执行走 EVAL，之后客户端自动改走 EVALSHA。
     */
    private String evalString(String lua) {
        DefaultRedisScript<String> script = new DefaultRedisScript<>(lua, String.class);
        return stringRedisTemplate.execute(script, Collections.emptyList());
    }

    /**
     * 【文章 29-2】【文章 27-12】把 Lua 文本包装成返回整数的脚本并执行。
     *
     * <p>Long.class 对应 ReturnType.INTEGER：期望 Redis 回传整数回复。
     * 注意 Lua number 是双精度，回传整数时向零截断（见 LuaReturnConversionDemo），
     * 本类仅 noIncrementOperator 用到且它必然编译失败，故截断问题不影响这里。
     */
    private Long evalLong(String lua) {
        DefaultRedisScript<Long> script = new DefaultRedisScript<>(lua, Long.class);
        return stringRedisTemplate.execute(script, Collections.emptyList());
    }
}