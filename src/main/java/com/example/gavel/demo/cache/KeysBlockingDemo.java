package com.example.gavel.demo.cache;

import org.springframework.stereotype.Component;

/**
 * 【文章 27-10】反例讲解：KEYS 命令为什么是生产禁手（仅注释推演，绝不真调）。
 *
 * <p>★纪律：本类<b>没有任何一行代码真正执行 KEYS</b>——云侧 Redis 已禁用
 * KEYS 命令，测试也绝不触发。反例的价值在"讲透阻塞原理"，
 * 正例（SCAN 渐进遍历）见 ScanIteratorDemo 与 util.ScanCleanupUtil。
 *
 * <p>四问框架：
 * <ul>
 *   <li><b>为什么绕着 Redis 的命令特性做文章</b>：Redis 快的根基是
 *       "单线程执行命令 + 纯内存操作"——单线程意味着<b>任何一条慢命令
 *       都会让所有其他请求排队</b>。KEYS pattern 是 O(N) 全量遍历：
 *       服务端必须一口气扫完整个键空间才能回复，期间 GET/SET/出价/落槌
 *       全部卡住。百万键规模下一次 KEYS 卡数百毫秒，等于自造一次故障。</li>
 *   <li><b>利用 Redis 的什么性质（反面教材利用的正是同一性质）</b>：
 *       单线程模型给了每条命令原子性与无锁高性能，代价是命令耗时
 *       直接转化为全局停顿。KEYS/FLUSHALL/大 key DEL/无 LIMIT 的
 *       SMEMBERS 都是同一类"单命令长耗时"禁手——理解了一个就理解了一类。</li>
 *   <li><b>怎么实现（本类的讲解形态）</b>：① estimateKeysBlockingMillis
 *       用数量级模型推演 KEYS 的阻塞时长（纯算术，零 Redis 交互）；
 *       ② keysCommandIsForbidden 以抛异常的形式演示平台禁手纪律——
 *       真调 KEYS 的代码在评审就该被拒，这里把"拒绝"本身做成可测行为。
 *       测试只断言推演与拒绝，绝不发起 KEYS。</li>
 *   <li><b>同等或更优替代</b>：SCAN 游标渐进遍历是唯一正解——
 *       每次只遍历一小批（COUNT 提示），命令间隙其他请求正常执行；
 *       游标回 0 即完成，全程存在的键至少返回一次（可能重复，按需去重）。
 *       更优方向是键设计期就带业务批次/日期段，清理按已知键名直接 DEL，
 *       连遍历都省掉。没有任何场景值得用 KEYS 换"代码少一行"。</li>
 * </ul>
 *
 * <p>阻塞时长推演模型（数量级估算，不是基准测试）：KEYS 对每个键做
 * 一次 glob 匹配 + 回复数组装配，经验量级约每键 0.2 微秒
 * （含模式匹配与内存分配，随模式复杂度上浮）。10 万键 ≈ 20ms、
 * 100 万键 ≈ 200ms、1000 万键 ≈ 2s——对"平均命令耗时微秒级"的 Redis，
 * 200ms 的全局停顿意味着数万条排队请求超时。模型刻意保守：
 * 真实耗时只多不少，结论方向恒成立。
 *
 * <p>语法机制：本类零 Redis 依赖（构造器无参）——反例讲解不需要
 * 真实连接，这本身就是纪律的体现：危险命令连客户端句柄都不该拿到。
 */
@Component
public class KeysBlockingDemo {

    /**
     * 每键处理耗时估算：0.2 微秒 = 每秒约 500 万键。
     * 为什么用"每秒键数"而非"每键纳秒"做常量：整除运算直接得毫秒，
     * 避免浮点换算（估算模型不需要小数精度，整数算术更直白）。
     */
    private static final long KEYS_PER_MILLI = 5_000L;

    /**
     * 【文章 27-10】无参构造：本类不持有任何 Redis 客户端——
     * 危险命令的讲解组件连发起命令的能力都不配备，纪律落在结构上。
     */
    public KeysBlockingDemo() {
    }

    /**
     * 【文章 27-10】推演 KEYS 的全局阻塞时长（毫秒，向上取整，纯算术）。
     *
     * <p>业务作用：让"KEYS 会卡多久"从模糊恐惧变成可计算的数量级——
     * 评审时一句"百万键卡 200ms"比"KEYS 不好"有说服力得多。
     * 入参 keyCount 是键空间规模假设，非实测；负数按 0 处理（防御分支）。
     *
     * <p>向上取整的意义：不足 1ms 也按 1ms 报——阻塞不存在"零成本"，
     * 模型宁可高估不可低估（安全估算的通用纪律）。
     */
    public long estimateKeysBlockingMillis(long keyCount) {
        if (keyCount <= 0) {
            return 0;
        }
        // 向上取整整除：(n + d - 1) / d 是整数.ceil 的标准写法，免浮点
        return (keyCount + KEYS_PER_MILLI - 1) / KEYS_PER_MILLI;
    }

    /**
     * 【文章 27-10】平台禁手演示：任何试图走 KEYS 的调用在此被拒。
     *
     * <p>业务作用：把"KEYS 禁用"从文档约定变成代码行为——
     * 抛 UnsupportedOperationException 并指路 SCAN，调用方在开发期
     * 就撞墙，而不是上线后才发现云侧命令被禁导致功能瘫痪。
     * 测试断言异常类型与提示文案，全程零 Redis 交互。
     */
    public String keysCommandIsForbidden() {
        throw new UnsupportedOperationException(
                "KEYS 是平台禁手：O(N) 全量遍历阻塞单线程服务端，云侧已禁用。请改用 SCAN 游标渐进遍历（见 ScanIteratorDemo）");
    }
}