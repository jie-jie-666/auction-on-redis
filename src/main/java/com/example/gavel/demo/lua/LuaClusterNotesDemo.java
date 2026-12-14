package com.example.gavel.demo.lua;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 【文章 29-6】【文章 27-12】复制与集群：脚本在"多键路由"与"主从复制"下的两条硬约束。
 *
 * <p>为什么需要懂这两条约束：单机上随手写的多键脚本，搬到集群可能直接 CROSSSLOT 报错；
 * 以为"写命令之后不能用随机/时间"的老经验，在 Redis 5+ 其实已经过时。不懂这些，脚本要么
 * 在集群跑不起来，要么被过时的禁忌束缚住手脚。本类把两条约束各用一个可运行脚本钉死。
 *
 * <p>机制：(1) 集群路由——Redis Cluster 把键空间分成 16384 个槽，脚本访问的所有键必须
 * 落在同一槽，否则 CROSSSLOT。键必须经 KEYS 数组显式声明（numkeys 告知个数），集群才能
 * 据此把脚本路由到正确节点；用 hash tag（键名里第一对花括号 {…} 之间的子串）可强制多个键
 * 同槽。(2) 复制——Redis 5+ 默认"效果复制"（effects replication）：主库把脚本实际产生的
 * 写命令（连同具体值）传播给从库/AOF，而不是传播脚本原文。因此写命令之后调用 math.random、
 * TIME 等非确定性命令不再报错；Redis 7.0 更彻底移除了"原文复制"（verbatim）。
 *
 * <p>怎么实现：moveBetweenSameSlotKeys 用两个带 {gavel} hash tag 的键做原子转账，演示
 * "多键同槽 + 全部经 KEYS 声明"；nonDeterministicAfterWrite 先写再取随机再写，演示效果
 * 复制下"写后非确定性命令"被允许。两者都在内嵌单机上真实跑通，集群/复制语义在注释里讲清。
 *
 * <p>同等或更优替代：跨槽多键操作没有脚本级替代——只能业务层拆成单槽操作，或用 hash tag
 * 把相关键归到同槽。只读脚本可用 EVAL_RO/EVALSHA_RO（7.0+）或 FCALL_RO 路由到只读副本分担
 * 读压（本类不演示，内嵌 5.0.14 无此命令）。云侧事实：8.2.13 默认效果复制；7.0 移除原文
 * 复制；7.0.1（#10744）起只读脚本禁止 PFCOUNT/PUBLISH/SPUBLISH 等可能触发写的命令。
 */
@Component
public class LuaClusterNotesDemo {

    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 29-6】【文章 27-12】构造器注入字符串模板：多键脚本经 execute(script, keys, args) 把键填进 KEYS、值填进 ARGV。 */
    public LuaClusterNotesDemo(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 29-6】【文章 27-12】同槽多键原子转账：源键扣、目标键加，余额不足则整体不动。
     *
     * <p>集群要点：fromKey 与 toKey 必须同槽——调用方传入带相同 hash tag（如 {gavel}）的
     * 键名即可保证。两个键都经 KEYS 声明（KEYS[1]/KEYS[2]），转账额走 ARGV[1]。脚本先校验
     * 余额再写，把可能失败的判断前置，避免扣成负数（呼应原子性边界：失败步骤前置）。
     *
     * @param fromKey 源键（须与 toKey 同 hash tag）
     * @param toKey   目标键
     * @param amount  转账额
     * @return 转账后源键余额；余额不足返回 -1（此时两键都不变）
     */
    public Long moveBetweenSameSlotKeys(String fromKey, String toKey, long amount) {
        String lua = """
                local amt = tonumber(ARGV[1])                           -- ARGV[1] 是转账额（字符串），tonumber 转数字；值走 ARGV 不走 KEYS
                local bal = tonumber(redis.call('get', KEYS[1]) or '0')  -- 读源键余额；键不存在时 get 返回 false，or '0' 兜底成 0
                if bal < amt then                                       -- 余额不足：先校验再写，把可能失败的判断前置
                  return -1                                             -- 返回 -1 表示失败；此刻一个写命令都没执行，两键保持原值
                end
                redis.call('decrby', KEYS[1], amt)                      -- 源键扣减：DECRBY 原子减
                redis.call('incrby', KEYS[2], amt)                      -- 目标键增加：INCRBY 原子加；与上一步在同一脚本内原子完成
                return tonumber(redis.call('get', KEYS[1]))             -- 返回扣减后的源键余额（number → 整数回复）
                """;
        DefaultRedisScript<Long> script = new DefaultRedisScript<>(lua, Long.class);
        return stringRedisTemplate.execute(script, List.of(fromKey, toKey), String.valueOf(amount));
    }

    /**
     * 【文章 29-6】【文章 27-12】写后非确定性命令被允许：效果复制（Redis 5+ 默认）的实证。
     *
     * <p>脚本先 SET 写第一个键，再 math.random 取随机数，再 SET 写第二个键。老版本"原文
     * 复制"下，写命令之后调用非确定性命令会报 "Write commands not allowed after non
     * deterministic commands"；Redis 5+ 默认效果复制，传播的是第二条 SET 的具体值而非脚本
     * 原文，故不再报错。math.random 仍被 Redis 确定性播种（同一脚本每次跑得到同值），但效果
     * 复制下即便真随机也不影响从库一致性——因为从库收到的是算好的具体值。
     *
     * @param firstKey  先写入的键
     * @param secondKey 写入随机结果的键（须与 firstKey 同 hash tag 以满足集群同槽）
     * @return 取到的随机整数（[1,1000]）
     */
    public Long nonDeterministicAfterWrite(String firstKey, String secondKey) {
        String lua = """
                redis.call('set', KEYS[1], 'first')        -- 先写第一个键：这是一条写命令
                local r = math.random(1, 1000)             -- 再取随机数：非确定性命令；Redis 5+ 效果复制下，写后调用被允许
                redis.call('set', KEYS[2], tostring(r))    -- 把随机结果写入第二个键：复制传播的是这条 SET 的具体值（effect），不是脚本原文
                return r                                   -- 返回随机整数；math.random 被确定性播种，同一脚本每次跑得到同值
                """;
        DefaultRedisScript<Long> script = new DefaultRedisScript<>(lua, Long.class);
        return stringRedisTemplate.execute(script, List.of(firstKey, secondKey));
    }
}