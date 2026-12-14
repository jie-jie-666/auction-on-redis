package com.example.gavel.messaging;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/**
 * 【文章 27-8】Pipeline 批量写入服务：一次 RTT 打包 N 条命令。
 *
 * <p>四问框架：
 * <ol>
 *   <li><b>解决什么问题</b>：预热/批量投影要写几百个键（SET 详情 +
 *       ZADD 排行）——逐条执行每条命令一次网络往返（RTT），
 *       跨机房 RTT 1ms 时 500 条 = 500ms 纯等待；Pipeline 把 500 条
 *       命令打包一次发送、一次收齐回复，网络等待摊薄到 1 次 RTT。</li>
 *   <li><b>不用会怎样</b>：预热任务耗时随键数线性放大，开场前预热
 *       窗口被网络等待吃光；逐条写还让连接池高频借还，吞吐上不去。</li>
 *   <li><b>替代方案（只列同等或更优）</b>：Lua 脚本在"原子批量"上
 *       更优——整个脚本作为一条命令执行，中间不被插队（本平台
 *       共享脚本 RedisScripts 即此路线）；MSET/MULTI 在各自语义内
 *       也更紧凑。Pipeline 的定位是"纯吞吐优化、不要求原子"的批量：
 *       预热缓存这类"每条独立成功即可"的场景最合适。</li>
 *   <li><b>利用 Redis 什么性质 / 适用边界</b>：★Pipeline 非原子——
 *       它只是客户端把命令攒起来批量发送（利用 TCP 流式与服务端
 *       输入缓冲），服务端仍逐条执行，命令之间完全可以插入其他
 *       客户端的命令；某条失败也不回滚其余（回复列表里逐条看结果）。
 *       要原子必须 MULTI/EXEC 或 Lua。单线程服务端逐条执行保证
 *       每条命令自身原子，这是"每条独立成功"语义的基础。
 *       边界：单批不宜过大（几千条封顶）——服务端要为整批回复
 *       撑输出缓冲区，客户端也要攒整批回复内存。</li>
 * </ol>
 *
 * <p>键由调用方显式给定（通用批处理工具，不绑定业务前缀）；
 * 演示/测试一律传 TEST_PREFIX 命名空间键，配合 TestKeyCleanup 清场。
 * 生产调用方（预热编排）传各自模块的冻结常量键。
 */
@Service
public class PipelineBatchService {

    /** 字符串模板：executePipelined 是 RedisTemplate 的批处理入口 */
    private final StringRedisTemplate redis;

    /** 【文章 27-8】构造器注入：单依赖单构造器自动装配 */
    @Autowired
    public PipelineBatchService(StringRedisTemplate redis) {
        this.redis = redis;
    }

    /**
     * 【文章 27-8】Pipeline 批量：N 条 SET + M 条 ZADD 一次往返。
     * 语法：executePipelined(RedisCallback)——回调里拿到的 connection
     * 处于 pipeline 模式，每条命令只入队不立即读回复，回调返回后
     * 模板统一 flush 并收齐全部回复（List，顺序与发送一致）。
     * 回调必须 return null：pipeline 模式下逐条回复被延迟，
     * 在回调里读单条结果会拿到 null/错位（经典坑）。
     * stringCommands().set / zSetCommands().zAdd 是 3.x 的命令分组
     * API（connection.set 等旧门面已拆分到命令族接口）。
     * 返回回复列表：SET → true（OK 状态转换），ZADD → 新增成员 Boolean。
     */
    public List<Object> pipelinedBatch(Map<String, String> kvPairs,
                                       String zsetKey, Map<String, Double> scores) {
        return redis.executePipelined((RedisCallback<Object>) connection -> {
            for (Map.Entry<String, String> entry : kvPairs.entrySet()) {
                connection.stringCommands().set(
                        entry.getKey().getBytes(StandardCharsets.UTF_8),
                        entry.getValue().getBytes(StandardCharsets.UTF_8));
            }
            for (Map.Entry<String, Double> entry : scores.entrySet()) {
                connection.zSetCommands().zAdd(
                        zsetKey.getBytes(StandardCharsets.UTF_8),
                        entry.getValue(),
                        entry.getKey().getBytes(StandardCharsets.UTF_8));
            }
            return null; // pipeline 纪律：回调内不读单条回复
        });
    }

    /**
     * 【文章 27-8】对照路线：逐条执行同样的 SET + ZADD（N+M 次 RTT）。
     * 与 pipelinedBatch 写入完全相同的数据——测试并排断言两者
     * 终态一致，而耗时差异即 RTT 摊薄的实证（内嵌本机 RTT 极小，
     * 差异主要体现在命令往返次数；跨机房场景差异放大到数量级）。
     * 逐条路线每条命令独立原子、失败立即抛异常——与 pipeline
     * "收齐回复逐条看结果"的错误形态对照。
     */
    public void sequentialBatch(Map<String, String> kvPairs,
                                String zsetKey, Map<String, Double> scores) {
        for (Map.Entry<String, String> entry : kvPairs.entrySet()) {
            redis.opsForValue().set(entry.getKey(), entry.getValue());
        }
        for (Map.Entry<String, Double> entry : scores.entrySet()) {
            redis.opsForZSet().add(zsetKey, entry.getKey(), entry.getValue());
        }
    }
}