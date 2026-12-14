package com.example.gavel.demo.lua;

import org.springframework.data.redis.connection.ReturnType;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.Collections;

/**
 * 【文章 29-3】【文章 27-12】运行环境（三）：脚本缓存——SCRIPT LOAD / EVALSHA /
 * SCRIPT EXISTS / SCRIPT FLUSH 与客户端自动回退。
 *
 * <p>为什么需要脚本缓存：每次 EVAL 都把整段脚本文本发到服务端，脚本越大越费带宽。
 * Redis 会把执行过的脚本按 SHA1 缓存起来，之后客户端只需发 40 字符的 SHA（EVALSHA）
 * 就能复用，省去重传脚本。理解 LOAD→EVALSHA→EXISTS→FLUSH→NOSCRIPT→回退 EVAL 这条
 * 链路，才能看懂 Spring 的 DefaultRedisScript 为何"首次 EVAL、之后 EVALSHA"，以及
 * 缓存被清后为何仍能自动恢复。
 *
 * <p>机制：本类用 StringRedisTemplate.execute(RedisCallback) 拿到底层连接，直接调
 * scriptingCommands() 的 scriptLoad/evalSha/scriptExists/scriptFlush 演示裸链路；
 * 另用 DefaultRedisScript + execute 演示客户端封装的自动回退——DefaultRedisScript
 * 客户端先算脚本 SHA1（getSha1()，与服务端 SCRIPT LOAD 结果一致），执行时先试
 * EVALSHA，遇 NOSCRIPT 自动回退 EVAL 并重新缓存。ReturnType 由 evalSha 第二参或
 * DefaultRedisScript 构造第二参声明。
 *
 * <p>怎么实现：每个方法对应链路上一环，测试按顺序驱动并断言。SCRIPT FLUSH 会清空
 * 整个实例的脚本缓存，故测试用专属内嵌实例隔离，避免影响共享实例上的其他测试。
 *
 * <p>同等或更优替代：日常开发直接用 DefaultRedisScript（自动管理 EVAL/EVALSHA 与
 * 回退）即可，无需手动 LOAD/FLUSH；手动链路仅用于理解机制或运维排查。云侧补充：
 * Redis 7.4 起脚本缓存改为 LRU 驱逐（不再是无限保留），长期不用的脚本可能被逐出，
 * 客户端的 NOSCRIPT 回退因此更加必要。
 *
 * <p>★服务器配置（任务23）——busy-reply-threshold（脚本耗时阈值）：
 * EVAL/EVALSHA/SCRIPT LOAD 命令本身开箱即用无需额外配置；服务器侧相关的
 * 行为开关是慢脚本治理阈值。
 * <ul>
 *   <li><b>busy-reply-threshold</b>（毫秒；旧名 lua-time-limit，7.0 更名，旧名
 *       别名兼容）：默认 5000——本工程脚本皆短平快，默认够用，conf 未显式
 *       配置。语义：超阈不杀脚本（原子性契约，中断会留半写数据）——记日志＋
 *       此后普通命令一律报 BUSY，仅 SCRIPT KILL（限尚未写过的脚本）或
 *       SHUTDOWN NOSAVE（已写过只剩此路）能止血；设 0/负值关闭阈值检查，
 *       死循环脚本无法 kill，生产严禁。conf/CONFIG SET 两态皆可（非 immutable）。</li>
 * </ul>
 * 互引：deploy/redis-production.conf 与文章 27 ch18；RedissonConfig 类头同口径
 * （Redisson 锁/限流全由 Lua 实现，同样受此阈值治理）。
 */
@Component
public class LuaScriptCacheDemo {

    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 29-3】【文章 27-12】构造器注入字符串模板：脚本缓存操作走底层连接，模板提供 execute(RedisCallback) 入口。 */
    public LuaScriptCacheDemo(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 29-3】【文章 27-12】SCRIPT LOAD：把脚本载入服务端缓存，返回 SHA1。
     *
     * <p>scriptLoad 只缓存不执行，返回脚本的 SHA1 摘要。之后可用该 SHA 走 EVALSHA。
     *
     * @param lua 脚本文本
     * @return 服务端计算的 SHA1（40 位十六进制）
     */
    public String load(String lua) {
        return stringRedisTemplate.execute((RedisCallback<String>) conn ->
                conn.scriptingCommands().scriptLoad(lua.getBytes(StandardCharsets.UTF_8)));
    }

    /**
     * 【文章 29-3】【文章 27-12】EVALSHA：凭 SHA 执行已缓存脚本，缓存缺失抛 NOSCRIPT。
     *
     * <p>evalSha(sha, ReturnType.INTEGER, 0) 只发 SHA 不发脚本体。若缓存里没有该
     * SHA，服务端返回 NOSCRIPT 错误（客户端包成 RedisNoScriptException）。
     *
     * @param sha 脚本 SHA1
     * @return 脚本返回的整数
     */
    public Long evalSha(String sha) {
        return stringRedisTemplate.execute((RedisCallback<Long>) conn ->
                conn.scriptingCommands().evalSha(sha, ReturnType.INTEGER, 0));
    }

    /**
     * 【文章 29-3】【文章 27-12】SCRIPT EXISTS：查询 SHA 是否仍在缓存中。
     *
     * <p>scriptExists(sha) 返回每个 SHA 的存在性列表，这里取第一个。
     *
     * @param sha 脚本 SHA1
     * @return 是否在缓存中
     */
    public Boolean exists(String sha) {
        return stringRedisTemplate.execute((RedisCallback<Boolean>) conn ->
                conn.scriptingCommands().scriptExists(sha).get(0));
    }

    /**
     * 【文章 29-3】【文章 27-12】SCRIPT FLUSH：清空整个实例的脚本缓存。
     *
     * <p>scriptFlush 清掉所有已缓存脚本，之后任何 EVALSHA 都会 NOSCRIPT。这是运维
     * 操作，测试用专属实例隔离以免波及共享实例。
     */
    public void flush() {
        stringRedisTemplate.execute((RedisCallback<Void>) conn -> {
            conn.scriptingCommands().scriptFlush();
            return null;
        });
    }

    /**
     * 【文章 29-3】【文章 27-12】DefaultRedisScript 自动回退：EVALSHA 失败转 EVAL 并重缓存。
     *
     * <p>execute(DefaultRedisScript, keys) 是客户端封装：先试 EVALSHA，遇 NOSCRIPT
     * 自动回退 EVAL（重传脚本体并重新缓存）。故即便刚 FLUSH 过，本方法仍能成功，
     * 且执行后脚本又回到缓存里。这就是日常开发无需手动管理缓存的原因。
     *
     * @param lua 脚本文本
     * @return 脚本返回的整数
     */
    public Long executeAutoFallback(String lua) {
        DefaultRedisScript<Long> script = new DefaultRedisScript<>(lua, Long.class);
        return stringRedisTemplate.execute(script, Collections.emptyList());
    }

    /**
     * 【文章 29-3】【文章 27-12】客户端 SHA1：DefaultRedisScript.getSha1() 与服务端一致。
     *
     * <p>DefaultRedisScript 在客户端用 SHA1 摘要脚本文本，结果与服务端 SCRIPT LOAD
     * 返回的 SHA 相同——正因如此客户端才能"先猜 SHA 走 EVALSHA"。本方法暴露该值
     * 供测试比对。
     *
     * @param lua 脚本文本
     * @return 客户端计算的 SHA1
     */
    public String clientSha(String lua) {
        return new DefaultRedisScript<>(lua, Long.class).getSha1();
    }
}