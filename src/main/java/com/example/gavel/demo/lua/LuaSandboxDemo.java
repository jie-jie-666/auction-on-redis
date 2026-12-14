package com.example.gavel.demo.lua;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.Collections;

/**
 * 【文章 29-3】【文章 27-12】运行环境（二）：脚本沙箱——全局变量限制、危险库移除、
 * 确定性随机数。
 *
 * <p>为什么需要沙箱：Redis 脚本在服务端单线程里跑，若允许脚本随意创建全局变量、
 * 读写文件、访问网络或产生不可复现的随机数，就会污染后续脚本、危及服务器安全、
 * 或让主从复制不一致。因此 Redis 把 Lua 关进沙箱：禁止创建全局变量、移除 io/
 * require 等危险库（os 库 7.4 起只保留 os.clock）、限制随机数。理解这些限制，才知道
 * 脚本里能用什么、不能用什么，以及为什么"在脚本里读时间要用 redis.call('TIME')"。
 *
 * <p>★跨版本语义演进（任务28 云 8.2 实测）：沙箱的"形状"随版本收紧，
 * 断言应钉"性质"而非旧版本的具体值/文案：
 * ① 随机种子：5.0 给每次脚本执行固定 PRNG 种子（math.random 序列天然可复现）；
 * 7.0 起默认效果复制、每次调用随机重新播种（序列每次都变）——需要确定性
 * 必须显式 math.randomseed（官方文档推荐手法，两代都可用）。
 * ② 全局写错误文案：5.0 报 "Script attempted to create global variable"；
 * 7.0+ 改用只读表保护，报 "Attempt to modify a readonly table"——
 * "全局写被拒"的性质不变，文案随实现演进。
 * ③ os 库：5.0 整体移除；7.4+ 保留受限表只暴露 os.clock，
 * os.execute/os.getenv 等危险函数两代都缺席。
 *
 * <p>机制：脚本经 DefaultRedisScript 包装由 StringRedisTemplate.execute 发到服务端
 * 单线程执行，结果就地算完回传，省往返。ReturnType 由构造第二参声明。不碰键故
 * keys 传空列表。
 *
 * <p>怎么实现：每个方法聚焦一个沙箱限制，逐行 -- 注释。探测危险库是否存在时用
 * rawget(_G,名) 而非直接读全局——因为本内嵌构建开启了严格 Lua 模式，直接读未声明
 * 全局会报错（标准 Redis 返回 nil），rawget 绕过严格检查、跨环境都确定返回 nil。
 *
 * <p>同等或更优替代：沙箱是 Redis 强制的安全边界，无替代也不应绕过。需要时间就用
 * redis.call('TIME')（服务端时钟，复制安全）；需要哈希就用 redis.sha1hex。云侧
 * 补充：Redis 7.0（#10651）起移除 Lua print、7.0.1（#10744）起只读脚本禁
 * PFCOUNT/PUBLISH/SPUBLISH；这些限制随版本收紧，写脚本应以"最小可用能力"为准。
 */
@Component
public class LuaSandboxDemo {

    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 29-3】【文章 27-12】构造器注入字符串模板：沙箱演示返回字符串或整数。 */
    public LuaSandboxDemo(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 29-3】【文章 27-12】禁止创建全局变量：写全局被沙箱拒绝，pcall 可捕获该错误。
     *
     * <p>脚本里给未声明的名字赋值（counter=1）会被沙箱拒绝，防止污染共享的
     * Lua 状态。用 pcall 包裹可捕获该错误并继续，便于演示。正确做法是一律用 local。
     *
     * <p>★错误文案随版本演进（任务28 云实测）：5.0 的全局保护报
     * "Script attempted to create global variable 'counter'"；7.0+ 改用
     * 只读全局表保护，报 "Attempt to modify a readonly table"。两代都回
     * "false|错误消息"——"全局写被拒"的性质不变，测试断言两代文案之一。
     *
     * @return "false|user_script:N: 错误消息"（文案随版本，见上）
     */
    public String globalWriteRejected() {
        String lua = """
                local ok, e = pcall(function()     -- 保护调用，捕获沙箱抛出的错误
                  counter = 1                      -- 故意创建全局变量：沙箱拒绝，报 create global variable 错误
                end)                               -- pcall 返回 ok=false 与错误消息
                return tostring(ok) .. '|' .. e    -- false|错误消息（含位置前缀）
                """;
        return evalString(lua);
    }

    /**
     * 【文章 29-3】【文章 27-12】危险能力缺席：io/require/os.execute/os.getenv 全 nil。
     *
     * <p>用 rawget(_G,名) 探测——它绕过严格模式的全局读检查，跨环境都确定。
     * ★探测"危险能力"而非"库表是否存在"（任务28 云实测修正）：
     * 5.0 把 os 整体移除（type(os)==nil）；7.4+ 保留受限 os 表只暴露
     * os.clock（type(os)==table）——钉死 type(os)=="nil" 会在新版本误红。
     * 但 io（读写文件）、require（加载模块）、os.execute（执行系统命令）、
     * os.getenv（读环境变量）四个危险能力两代都缺席（nil）——这才是
     * 沙箱的安全性质。os 本身为 nil 时用 and 短路取 nil，不报错。
     *
     * @return "nil|nil|nil|nil"（io|require|os.execute|os.getenv）
     */
    public String dangerousLibsAbsent() {
        String lua = """
                local io = rawget(_G, 'io')            -- io 库：两代都被移除（读写文件是危险能力）
                local req = rawget(_G, 'require')      -- require：两代都被移除（加载外部模块是危险能力）
                local os = rawget(_G, 'os')            -- os：5.0 整体 nil；7.4+ 受限表（只暴露 os.clock）
                local exec = os and rawget(os, 'execute')  -- 执行系统命令：两代都缺席；os 为 nil 时短路取 nil
                local env = os and rawget(os, 'getenv')    -- 读环境变量：两代都缺席；os 为 nil 时短路取 nil
                return type(io) .. '|' .. type(req) .. '|' .. type(exec) .. '|' .. type(env)  -- 四个 nil
                """;
        return evalString(lua);
    }

    /**
     * 【文章 29-3】【文章 27-12】math.random 确定性：显式播种，跨运行跨版本序列一致。
     *
     * <p>★版本语义（任务28 云实测修正）：5.0 给每次脚本执行固定 PRNG 种子，
     * 序列天然可复现；7.0 起默认效果复制、每次调用随机重新播种——不显式
     * 播种则每次序列都不同（云 8.2 实测）。显式 math.randomseed(42) 把种子
     * 钉死，两代都恢复"同脚本同序列"（官方文档推荐的确定性手法）。
     * 本方法返回前三个随机数，测试连续调用两次断言相等，证明确定性。
     *
     * @return 形如 "0.xxx,0.xxx,0.xxx" 的固定序列（由种子 42 决定，跨运行不变）
     */
    public String randomDeterministicAcrossRuns() {
        String lua = """
                math.randomseed(42)                            -- 显式播种：7.0+ 每次调用随机重播种，只有显式播种才跨版本确定
                local t = {}                                   -- 收集随机数
                for i = 1, 3 do                                -- 取前三个
                  t[i] = string.format('%.6f', math.random())  -- math.random() 返回 [0,1) 小数；同种子同序列
                end
                return table.concat(t, ',')                    -- 连成字符串返回
                """;
        return evalString(lua);
    }

    /**
     * 【文章 29-3】【文章 27-12】math.random(m,n) 整数随机同样确定：显式播种跨运行同值。
     *
     * <p>math.random(1,100) 返回 [1,100] 整数。与序列演示同理：5.0 天然固定
     * 种子，7.0+ 每次随机重播种（云实测 45→36 漂移）——显式 math.randomseed(42)
     * 后两代都跨运行同值。测试断言两次调用相等且落在区间内（不钉死具体值）。
     *
     * @return [1,100] 内的固定整数（由种子 42 决定）
     */
    public Long randomIntDeterministic() {
        String lua = """
                math.randomseed(42)                -- 显式播种：同序列演示，跨版本钉死 PRNG 起点
                return math.random(1, 100)         -- 返回 [1,100] 整数；同种子跨运行可复现
                """;
        return evalLong(lua);
    }

    /**
     * 【文章 29-3】【文章 27-12】取时间用 redis.call('TIME')：os 被移除后的复制安全替代。
     *
     * <p>os.time 不可用（os 库被移除）。需要服务端时间就用 TIME 命令，它返回含
     * 两个元素的 table：秒与微秒。这是沙箱内取时间的标准做法。
     *
     * @return "table|2"
     */
    public String timeViaRedisCommand() {
        String lua = """
                local t = redis.call('TIME')       -- TIME 命令返回 {秒, 微秒} 两个元素的 table（os.time 不可用时的替代）
                return type(t) .. '|' .. #t        -- table|2
                """;
        return evalString(lua);
    }

    /**
     * 【文章 29-3】【文章 27-12】redis.sha1hex：沙箱内可用的哈希工具。
     *
     * <p>redis.sha1hex(s) 返回 s 的 SHA1 十六进制串，是沙箱提供的安全哈希工具，
     * 常用于在脚本里计算指纹。'abc' 的 SHA1 是公开已知的固定值，便于断言。
     *
     * @return "a9993e364706816aba3e25717850c26c9cd0d89d"
     */
    public String sha1hexAvailable() {
        String lua = """
                return redis.sha1hex('abc')        -- 计算 'abc' 的 SHA1 十六进制串（沙箱内置工具）
                """;
        return evalString(lua);
    }

    /**
     * 【文章 29-3】【文章 27-12】把 Lua 文本包装成返回字符串的脚本并执行。
     * DefaultRedisScript 第二参 String.class 即 ReturnType.VALUE 语义；keys 传空列表。
     */
    private String evalString(String lua) {
        DefaultRedisScript<String> script = new DefaultRedisScript<>(lua, String.class);
        return stringRedisTemplate.execute(script, Collections.emptyList());
    }

    /**
     * 【文章 29-3】【文章 27-12】把 Lua 文本包装成返回整数的脚本并执行。
     * DefaultRedisScript 第二参 Long.class 即 ReturnType.INTEGER 语义；keys 传空列表。
     */
    private Long evalLong(String lua) {
        DefaultRedisScript<Long> script = new DefaultRedisScript<>(lua, Long.class);
        return stringRedisTemplate.execute(script, Collections.emptyList());
    }
}