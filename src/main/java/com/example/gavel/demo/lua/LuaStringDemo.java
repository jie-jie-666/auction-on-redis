package com.example.gavel.demo.lua;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.Collections;

/**
 * 【文章 29-2】【文章 27-12】Lua 语法速成（三）：string 库与模式匹配。
 *
 * <p>为什么需要 string 库：脚本里解析 ARGV、格式化日志、从键名提取业务字段、
 * 校验值格式，都要用 string 库。Lua 的模式匹配（不是正则）用 %d %a %s 等字符类
 * 与 . * + - 量词，写法与 Java 正则不同；量词 - 是惰性匹配更是 Lua 独有。不认识
 * 这些，解析逻辑要么写不出要么匹配错。
 *
 * <p>机制：脚本经 DefaultRedisScript 包装由 StringRedisTemplate.execute 发到服务端
 * 单线程执行，结果就地算完回传，省往返。ReturnType 由 String.class 声明。不碰键
 * 故 keys 传空列表。
 *
 * <p>怎么实现：每个方法聚焦一组 string 函数或一个模式知识点，逐行 -- 注释，
 * 返回值用 | 拼接便于逐项断言。
 *
 * <p>同等或更优替代：string 库是 Lua 内置，无替代。需注意 Redis 内嵌的是 Lua 5.1，
 * string.rep 的第三参分隔符是 5.2+ 特性、5.1 会忽略；utf8 库也是 5.3+ 才有，
 * 故 string.len 返回字节数而非字符数（中文按 UTF-8 字节计）。
 */
@Component
public class LuaStringDemo {

    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 29-2】【文章 27-12】构造器注入字符串模板：string 演示返回字符串，StringRedisTemplate 最合适。 */
    public LuaStringDemo(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 29-2】【文章 27-12】string.format：占位符、精度、十六进制、%% 转义、宽度对齐。
     *
     * <p>format 按格式串拼装字符串：%s 字符串、%d 整数、%.2f 保留两位小数、
     * %x 十六进制、%% 输出字面百分号。%5d 右对齐宽 5、%-5d 左对齐、%05d 补零。
     * 这是脚本里生成日志与规范化输出最常用的函数。
     *
     * @return "lot-42-3.14|ff|100%|[   42][42   ][00042]"
     */
    public String formatBasics() {
        String lua = """
                local s = string.format('%s-%d-%.2f', 'lot', 42, 3.14159)  -- %s 填字符串、%d 填整数、%.2f 保留两位小数 → lot-42-3.14
                local hex = string.format('%x', 255)                       -- %x 转十六进制 → ff
                local pct = string.format('100%%')                         -- %% 转义成字面 % → 100%（单个 % 会被当占位符起始而报错）
                local pad = string.format('[%5d][%-5d][%05d]', 42, 42, 42) -- %5d 右对齐宽5、%-5d 左对齐、%05d 补零 → [   42][42   ][00042]
                return s .. '|' .. hex .. '|' .. pct .. '|' .. pad         -- 拼成一行返回
                """;
        return evalString(lua);
    }

    /**
     * 【文章 29-2】【文章 27-12】len/sub/byte/char：字节长度、子串（含负下标）、字节与字符互转。
     *
     * <p>string.len 返回字节数不是字符数——'落槌' 两个汉字 UTF-8 各 3 字节共 6。
     * sub(s,i,j) 取子串，下标 1-based，负数从末尾倒数（-2 即倒数第二个到末尾）。
     * byte 返回字符的字节值，char 把字节值转回字符，可一次处理多个。
     *
     * @return "5|6|ave|el|65,66|HI"
     */
    public String lenSubByteChar() {
        String lua = """
                local len = string.len('gavel')                -- ASCII 字符串字节长 5
                local utf8len = string.len('落槌')             -- 两个汉字 UTF-8 各 3 字节，共 6（len 数字节不数字符）
                local sub = string.sub('gavel', 2, 4)          -- 取下标 2..4 → 'ave'（1-based）
                local tail = string.sub('gavel', -2)           -- 负下标从末尾倒数：-2 到末尾 → 'el'
                local a, b = string.byte('AB', 1, 2)           -- 取第 1、2 字符的字节值 → 65,66（多返回值）
                local hi = string.char(72, 73)                 -- 字节值转字符 → 'HI'
                return len .. '|' .. utf8len .. '|' .. sub .. '|' .. tail .. '|' .. a .. ',' .. b .. '|' .. hi  -- 拼成一行
                """;
        return evalString(lua);
    }

    /**
     * 【文章 29-2】【文章 27-12】string.find：返回起止下标，plain=true 关闭模式按字面匹配。
     *
     * <p>find(s,pattern,init,plain) 返回匹配的起止下标（1-based），找不到返回 nil。
     * 第四参 plain=true 时把 pattern 当纯文本（'.' 就是点号而非"任意字符"）。
     * 默认 plain=false 走模式匹配，'.' 匹配任意单字符。区分这两者是避免"点号被
     * 当通配符"这类匹配错误的关键。
     *
     * @return "2,2|1,1|nil"
     */
    public String findPlainVsPattern() {
        String lua = """
                local s1, e1 = string.find('a.b', '.', 1, true)  -- plain=true：'.' 按字面点号匹配，命中下标 2 → 2,2
                local s2, e2 = string.find('a.b', '.')           -- 默认模式：'.' 匹配任意字符，命中首字符 a → 1,1
                local s3 = string.find('gavel', 'xyz')           -- 找不到返回 nil（不是 0 也不是 false）
                return s1 .. ',' .. e1 .. '|' .. s2 .. ',' .. e2 .. '|' .. tostring(s3)  -- nil 用 tostring 转 'nil' 避免拼接报错
                """;
        return evalString(lua);
    }

    /**
     * 【文章 29-2】【文章 27-12】字符类 %d %a 与 match/gsub：提取数字、字母、替换计数。
     *
     * <p>%d 匹配数字、%a 匹配字母、%s 匹配空白，大写取反（%D 非数字）。+ 表示
     * 一个或多个。match 返回首个匹配（带捕获则返回捕获组）；gsub 全局替换并返回
     * 替换后字符串与替换次数两个值。^ 锚定串首。
     *
     * @return "123|lot|aXbX|2"
     */
    public String patternClasses() {
        String lua = """
                local digits = string.match('lot123', '%d+')      -- %d+ 匹配连续数字 → '123'
                local letters = string.match('lot123', '^%a+')    -- ^ 锚定串首，%a+ 匹配开头字母 → 'lot'
                local masked, n = string.gsub('a1b2', '%d', 'X')  -- 把每个数字替换成 X → 'aXbX'，替换次数 2（双返回值）
                return digits .. '|' .. letters .. '|' .. masked .. '|' .. n  -- 拼成一行
                """;
        return evalString(lua);
    }

    /**
     * 【文章 29-2】【文章 27-12】量词：. 任意字符、* 贪婪零或多、+ 一或多、- 惰性零或多。
     *
     * <p>.* 贪婪匹配尽可能长，.- 惰性匹配尽可能短（Lua 独有，正则里是 *?）。
     * 对 '&lt;a&gt;&lt;b&gt;' 用 '&lt;(.-)&gt;' 取到最短的 'a'，用 '&lt;(.*)&gt;' 取到最长的
     * 'a&gt;&lt;b'。括号是捕获组，match 返回捕获内容。选错量词会多吞或少吞字符。
     *
     * @return "a|a><b|price"
     */
    public String quantifiersLazyGreedy() {
        String lua = """
                local lazy = string.match('<a><b>', '<(.-)>')   -- .- 惰性：匹配到第一个 > 就停，捕获 'a'
                local greedy = string.match('<a><b>', '<(.*)>') -- .* 贪婪：匹配到最后一个 >，捕获 'a><b'
                local plus = string.match('price100', '%a+')    -- %a+ 一个或多个字母 → 'price'（+ 至少一个，* 可为零）
                return lazy .. '|' .. greedy .. '|' .. plus     -- 对比惰性与贪婪的捕获差异
                """;
        return evalString(lua);
    }

    /**
     * 【文章 29-2】【文章 27-12】string.gmatch：返回迭代器，配合 generic for 逐段提取。
     *
     * <p>gmatch(s,pattern) 返回一个迭代器，每次产出下一个匹配，配合 for...in
     * 遍历所有匹配。这里用 %a+ 把句子拆成单词。它是脚本里"拆分字符串"的标准写法，
     * 比反复 find+sub 简洁。
     *
     * @return "hammer,price"（数字 100 不含字母故不被 %a+ 匹配）
     */
    public String gmatchIteration() {
        String lua = """
                local words = {}                                       -- 收集提取出的单词
                for w in string.gmatch('hammer price 100', '%a+') do   -- gmatch 返回迭代器，每次产出一段连续字母
                  words[#words + 1] = w                                -- 追加到数组末尾（1-based）
                end                                                    -- 数字 100 不含字母，不被 %a+ 匹配，故只有两个单词
                return table.concat(words, ',')                        -- 连成 'hammer,price'
                """;
        return evalString(lua);
    }

    /**
     * 【文章 29-2】【文章 27-12】rep 重复与大小写/反转：注意 rep 第三参在 5.1 被忽略。
     *
     * <p>rep(s,n) 把 s 重复 n 次；upper/lower 转大小写；reverse 反转。rep 的第三参
     * 分隔符是 Lua 5.2+ 特性，Redis 内嵌 5.1 会忽略它（rep('ab',3,',') 仍得 'ababab'
     * 而非 'ab,ab,ab'），需要分隔就自己 concat。
     *
     * @return "ababab|GAVEL|gavel|levag"
     */
    public String repAndCase() {
        String lua = """
                local r = string.rep('ab', 3)          -- 重复 3 次 → 'ababab'（第三参分隔符是 5.2+ 特性，5.1 忽略）
                local u = string.upper('gavel')        -- 转大写 → 'GAVEL'
                local l = string.lower('GAVEL')        -- 转小写 → 'gavel'
                local rv = string.reverse('gavel')     -- 反转 → 'levag'
                return r .. '|' .. u .. '|' .. l .. '|' .. rv  -- 拼成一行
                """;
        return evalString(lua);
    }

    /**
     * 【文章 29-2】【文章 27-12】把 Lua 文本包装成返回字符串的脚本并执行。
     * DefaultRedisScript 第二参 String.class 即 ReturnType.VALUE 语义；
     * keys 传空列表（不碰键），无 ARGV。首次 EVAL，之后自动 EVALSHA。
     */
    private String evalString(String lua) {
        DefaultRedisScript<String> script = new DefaultRedisScript<>(lua, String.class);
        return stringRedisTemplate.execute(script, Collections.emptyList());
    }
}