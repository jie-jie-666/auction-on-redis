package com.example.gavel.demo.lua;

import org.springframework.data.redis.connection.RedisCommands;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * 【文章 29-5】【文章 27-12】原子性边界：脚本"原子执行"不等于"事务回滚"，
 * 并与 MULTI 的两种错误语义对照。
 *
 * <p>为什么需要厘清原子性边界：很多人以为 Lua 脚本像数据库事务——出错就回滚。
 * 其实 Redis 的"原子"指脚本执行期间不被其他命令插队（单线程串行），但脚本中途
 * 报错时，报错前已执行的写命令不会撤销。把"原子"误解成"回滚"，会在脚本失败后
 * 留下半成品数据，造成库存扣了一半、锁加了一半之类的事故。本类把这条边界实测
 * 钉死，并与 MULTI 对照，建立准确心智模型。
 *
 * <p>机制：脚本经 DefaultRedisScript 由 execute 发到服务端单线程执行；MULTI 对照
 * 走 execute(RedisCallback) 拿底层连接的 commands().multi()/exec()。四种情形：
 * (1) Lua 运行时错误——报错前的写已生效，不回滚；(2) Lua 编译错误——整段一行都
 * 不执行；(3) MULTI 执行期错误——exec 抛错但其余命令已生效，不回滚；(4) MULTI
 * 队列期错误（服务端在入队时拒绝未知命令）——EXECABORT 整笔丢弃，全不执行。
 * (2) 与 (4) 同类（全不执行），(1) 与 (3) 同类（部分生效不回滚）。
 *
 * <p>怎么实现：每个方法构造一种情形，测试断言异常文案与键的最终状态。队列期错误
 * 用未知命令名 GAVELNOTACMD 触发——因为 Lettuce 对已知命令做客户端参数校验，
 * 未知命令名才会被原样发到服务端、在入队阶段被拒，从而产生真正的 EXECABORT。
 *
 * <p>同等或更优替代：Redis 不提供脚本/事务回滚，无替代。需要"要么全成要么全不成"
 * 时，应在脚本内先做完所有校验再集中写（把可能失败的步骤前置），或靠业务幂等与
 * 补偿。MULTI+WATCH 提供乐观锁隔离但同样不回滚执行期错误。云侧事实：该语义跨
 * 版本稳定，Redis 7+ 的 Functions 同样原子执行但无回滚。
 */
@Component
public class LuaAtomicityDemo {

    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 29-5】【文章 27-12】构造器注入字符串模板：原子性演示涉及键与底层事务，模板提供两类 execute 入口。 */
    public LuaAtomicityDemo(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 29-5】【文章 27-12】Lua 运行时错误不回滚：SET 之后 error，键仍保留。
     *
     * <p>脚本先 SET 写入，再 error 主动抛错。脚本中断、客户端收到异常，但报错前
     * 的 SET 已生效——Redis 不回滚。这证明"原子执行"不含"失败撤销"。
     *
     * @param key 测试键
     * @return 正常情况下不会返回——error 使脚本中断抛异常
     */
    public Long runtimeErrorAfterWrite(String key) {
        String lua = """
                redis.call('set', KEYS[1], 'written')  -- 先写入：这条会生效
                error('boom-after-write')              -- 再主动抛错：脚本中断，但上面的 SET 不回滚
                """;
        DefaultRedisScript<Long> script = new DefaultRedisScript<>(lua, Long.class);
        return stringRedisTemplate.execute(script, List.of(key));
    }

    /**
     * 【文章 29-5】【文章 27-12】Lua 编译错误全不执行：含 SET 的脚本编译失败，键不存在。
     *
     * <p>脚本里既有 SET 又有语法错误（local x = = 1）。编译发生在执行前，整段
     * 一行都不跑，SET 根本没执行，键不存在。与运行时错误"部分生效"形成对照。
     *
     * @param key 测试键
     * @return 正常情况下不会返回——编译失败抛异常
     */
    public Long compileErrorExecutesNothing(String key) {
        String lua = """
                redis.call('set', KEYS[1], 'should-not-exist')  -- 看似会写入，但整段编译失败故根本不执行
                local x = = 1                                  -- 语法错误（双等号）：编译期报错，全段不执行
                """;
        DefaultRedisScript<Long> script = new DefaultRedisScript<>(lua, Long.class);
        return stringRedisTemplate.execute(script, List.of(key));
    }

    /**
     * 【文章 29-5】【文章 27-12】MULTI 执行期错误不回滚：INCR 失败但同笔 SET 已生效。
     *
     * <p>先把 badKey 置为非整数，再 MULTI 入队 SET goodKey 与 INCR badKey。EXEC
     * 逐条执行：SET 成功，INCR 对非整数报错使 exec 抛异常，但已执行的 SET 不回滚。
     * 这与 Lua 运行时错误同类——部分生效、无撤销。
     *
     * @param badKey  预先置为非整数的键（INCR 会失败）
     * @param goodKey 同笔事务里正常 SET 的键（会生效）
     */
    public void multiRuntimeErrorNoRollback(String badKey, String goodKey) {
        stringRedisTemplate.opsForValue().set(badKey, "not-a-number");
        stringRedisTemplate.execute((RedisCallback<Void>) conn -> {
            RedisCommands c = conn.commands();
            c.multi();                                       // 开启事务
            c.set(b(goodKey), b("set-in-multi"));            // 入队 SET：执行期会成功
            c.incr(b(badKey));                               // 入队 INCR：执行期对非整数报错
            c.exec();                                        // 执行：INCR 报错使 exec 抛异常，但 SET 已生效不回滚
            return null;
        });
    }

    /**
     * 【文章 29-5】【文章 27-12】MULTI 队列期错误 EXECABORT：整笔丢弃，全不执行。
     *
     * <p>MULTI 入队 SET 后再入队一个未知命令 GAVELNOTACMD。服务端在入队阶段就拒绝
     * 未知命令并标记事务脏，EXEC 返回 EXECABORT 整笔丢弃——连先入队的 SET 也不执行。
     * 这与 Lua 编译错误同类（全不执行），与执行期错误（部分生效）相反。用未知命令名
     * 是因为 Lettuce 对已知命令做客户端校验，未知命令才会被原样发到服务端入队被拒。
     *
     * @param key 同笔事务里入队 SET 的键（EXECABORT 后不存在）
     */
    public void multiQueueErrorAbortsAll(String key) {
        stringRedisTemplate.execute((RedisCallback<Void>) conn -> {
            RedisCommands c = conn.commands();
            c.multi();                                       // 开启事务
            c.set(b(key), b("v"));                           // 入队 SET：本该写入
            c.execute("GAVELNOTACMD", b("x"));               // 入队未知命令：服务端入队阶段拒绝，事务被标记脏
            c.exec();                                        // EXECABORT：整笔丢弃，上面的 SET 也不执行
            return null;
        });
    }

    /** 【文章 29-5】【文章 27-12】字符串转 UTF-8 字节，供底层命令使用。 */
    private static byte[] b(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }
}