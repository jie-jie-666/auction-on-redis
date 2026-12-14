package com.example.gavel.demo.lua;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.Collections;

/**
 * 【文章 29-2】【文章 27-12】Lua 语法速成（二）：table——Lua 唯一的复合数据结构。
 *
 * <p>为什么需要 table：Redis 脚本里凡是要组织"一组数据"都靠 table——它同时充当
 * 数组（连续整数键）和哈希（任意键）。读多键返回值、遍历 KEYS、拼装批量结果、
 * 构造 redis.call 的参数列表，全离不开 table。不认识 table 的数组部分与哈希部分
 * 之别、1-based 下标、# 遇 nil 空洞的不确定性，就会在遍历和取长度时踩坑。
 *
 * <p>机制：脚本经 DefaultRedisScript 包装后由 StringRedisTemplate.execute 发到
 * Redis 服务端单线程执行，结果就地算完只回传一个值，省往返。本类返回值多为
 * 拼接字符串；ReturnType 由构造第二参 String.class 声明。不碰键故 keys 传空列表。
 *
 * <p>怎么实现：每个方法聚焦一个 table 知识点，脚本逐行 -- 注释，返回值用 | 或 ,
 * 拼接便于逐项断言。
 *
 * <p>同等或更优替代：table 是 Lua 语言内置结构，无替代。若只是把一组值回传客户端，
 * 也可在脚本里拼成字符串再返回（本类即如此），但结构化数据仍须先用 table 组织。
 */
@Component
public class LuaTableDemo {

    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 29-2】【文章 27-12】构造器注入字符串模板：table 演示返回字符串，StringRedisTemplate 最合适。 */
    public LuaTableDemo(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 29-2】【文章 27-12】数组部分 1-based：t[1] 是首元素，t[0] 为 nil。
     *
     * <p>这是和 Java 数组 0-based 最大的差异。构造器 {10,20,30} 依次填入下标
     * 1,2,3；#t 返回数组部分长度 3；t[#t] 即末元素。把下标当 0 起会读到 nil，
     * 进而触发"compare nil with number"之类的运行时错误。
     *
     * @return "10|nil|3|30"
     */
    public String oneBasedIndexing() {
        String lua = """
                local t = {10, 20, 30}             -- 构造器列表部分依次填入下标 1,2,3（不是 0,1,2）
                return t[1] .. '|' .. tostring(t[0]) .. '|' .. #t .. '|' .. t[#t]  -- t[1] 首元素 10；t[0] 不存在为 nil；#t 长度 3；t[#t] 末元素 30
                """;
        return evalString(lua);
    }

    /**
     * 【文章 29-2】【文章 27-12】哈希部分与混合表：键值对、点号与方括号访问、# 只数数组部分。
     *
     * <p>table 可同时有数组部分（连续整数键）和哈希部分（其余键）。name='gavel'
     * 是哈希部分，[1]='first' 是数组部分。t.name 与 t['name'] 等价；访问不存在的
     * 键得 nil 而非报错。#t 只统计数组部分，哈希键不计入——这是取长度时的常见误解。
     *
     * @return "gavel|100|1|nil"
     */
    public String hashPartAndMixed() {
        String lua = """
                local t = {name = 'gavel', price = 100, [1] = 'first'}  -- 混合表：name/price 是哈希部分，[1] 显式指定数组部分下标 1
                return t.name .. '|' .. t['price'] .. '|' .. #t .. '|' .. tostring(t.missing)  -- 点号与方括号访问哈希键等价；#t 只数数组部分得 1；不存在的键得 nil
                """;
        return evalString(lua);
    }

    /**
     * 【文章 29-2】【文章 27-12】ipairs 遇 nil 即停，pairs 遍历全部键（含哈希部分）。
     *
     * <p>ipairs 从下标 1 递增遍历数组部分，碰到第一个 nil 就停止——所以带空洞的
     * 数组用 ipairs 会漏掉空洞之后的元素。pairs 遍历所有键（数组+哈希），但顺序
     * 不保证。需要"完整遍历"用 pairs，需要"按序遍历连续数组"用 ipairs。
     *
     * @return "1|3"：ipairs 只数到 1 个（遇 nil 停），pairs 数到 3 个键
     */
    public String ipairsVsPairs() {
        String lua = """
                local t = {1, nil, 3, extra = 4}   -- 数组部分有空洞（下标 2 是 nil），另有一个哈希键 extra
                local ni = 0                       -- ipairs 计数器
                for i, v in ipairs(t) do ni = ni + 1 end  -- ipairs 从 1 递增，遇下标 2 的 nil 立即停，只遍历 1 个
                local np = 0                       -- pairs 计数器
                for k, v in pairs(t) do np = np + 1 end   -- pairs 遍历全部键：1、3、extra 共 3 个（顺序不保证但计数确定）
                return ni .. '|' .. np             -- 对比两种遍历的覆盖范围
                """;
        return evalString(lua);
    }

    /**
     * 【文章 29-2】【文章 27-12】# 遇 nil 空洞时长度未定义：可能返回任意一个边界。
     *
     * <p>Lua 手册规定：数组含 nil 空洞时 #t 的结果是"任意一个边界"（即某个满足
     * t[n]~=nil 且 t[n+1]==nil 的 n），不保证唯一。本构建实测返回 3，但换环境
     * 可能返回 1。因此测试只断言结果落在合法边界集合内，不钉死具体值——这正是
     * "不要对带空洞的数组取长度"这条生产告诫的依据。需要确定长度就自己计数或补全空洞。
     *
     * @return 本构建为 "3"，但语义上 "1" 也合法
     */
    public String lengthWithHole() {
        String lua = """
                local t = {1, nil, 3}              -- 下标 2 是 nil 空洞
                return tostring(#t)                -- 长度未定义：可能返回 1 或 3（任意边界），本构建实测 3；tostring 转字符串以匹配 String 返回类型（裸数字会走整数回复）
                """;
        return evalString(lua);
    }

    /**
     * 【文章 29-2】【文章 27-12】table.insert/remove/concat：追加、指定位置插入、弹出、连接。
     *
     * <p>insert(t,v) 追加到末尾，insert(t,pos,v) 在 pos 处插入并后移元素；
     * remove(t) 弹出末元素并返回它，remove(t,pos) 弹出指定位置；concat(t,sep)
     * 把数组部分用分隔符连成字符串（元素须是字符串或数字，嵌套 table 会报错）。
     * 这四个函数是脚本里拼装批量结果的主力。
     *
     * @return "a,b|c|z"：剩余 a,b；弹出的末元素 c；弹出的首元素 z
     */
    public String insertRemoveConcat() {
        String lua = """
                local t = {'a', 'b'}               -- 初始数组 a,b
                table.insert(t, 'c')               -- 追加 c 到末尾 → a,b,c
                table.insert(t, 1, 'z')            -- 在下标 1 插入 z，其余后移 → z,a,b,c
                local last = table.remove(t)       -- 弹出末元素 c 并返回 → z,a,b
                local first = table.remove(t, 1)   -- 弹出下标 1 的 z 并返回 → a,b
                return table.concat(t, ',') .. '|' .. last .. '|' .. first  -- concat 把剩余 a,b 连成 'a,b'，再拼两个弹出值
                """;
        return evalString(lua);
    }

    /**
     * 【文章 29-2】【文章 27-12】嵌套 table：多层结构用点号与方括号逐级访问。
     *
     * <p>table 的值可以是另一个 table，形成嵌套结构（如拍品→出价列表）。访问
     * t.lot.bids[2] 逐级深入；点号与方括号可混用。嵌套结构让脚本能一次组织复杂
     * 数据，但回传客户端时只有数组部分会被序列化（哈希部分丢弃，见返回值转换）。
     *
     * @return "7|200|2"
     */
    public String nestedTable() {
        String lua = """
                local t = {lot = {id = 7, bids = {100, 200}}}  -- 嵌套：lot 是哈希键，其值又是含 id 与 bids 数组的 table
                return t.lot.id .. '|' .. t['lot']['bids'][2] .. '|' .. #t.lot.bids  -- 逐级访问：id=7；第二个出价 200；出价数组长度 2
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