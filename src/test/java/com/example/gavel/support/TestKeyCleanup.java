package com.example.gavel.support;

import com.example.gavel.common.RedisKeyConstants;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * 【文章 27-16】测试键定向清理：只删自己 runId 的键，绝不越界。
 *
 * <p>业务作用：共享 Redis（内嵌单例/云端 db15）上跑测试，残留键会污染
 * 后续断言（如排行榜多出上一轮成员）。每个测试类持有一个本工具实例，
 * 键名一律 keyPrefix() + 业务名，@AfterAll 调 cleanup() 定向清场。
 *
 * <p>清理算法（生产纪律同款）：
 * <ol>
 *   <li>SCAN MATCH gavel:test:&lt;runId&gt;:* COUNT 500 游标分批——
 *       O(1) 渐进遍历，不阻塞服务端；严禁 KEYS *（O(N) 全量阻塞）；</li>
 *   <li>每批 UNLINK 异步释放内存——比 DEL 同步释放大对象更平滑；</li>
 *   <li>游标回到 "0" 即遍历完成。严禁 FLUSHDB/FLUSHALL：会清掉别人的数据。</li>
 * </ol>
 *
 * <p>语法机制：runId 用 UUID 随机生成，天然保证多人/多次运行互不踩踏；
 * SCAN 回复是二元数组 [游标, 键数组]，用 RespClient 的 List 回复直接解构。
 */
public final class TestKeyCleanup {

    /** 本次运行唯一标识：拼进键名与 MATCH 模式，实现"只清自己" */
    private final String runId = UUID.randomUUID().toString();

    /** 【文章 27-16】取 runId：需要把标识写进日志/断言消息时使用 */
    public String getRunId() {
        return runId;
    }

    /**
     * 【文章 27-16】本实例的键前缀：TEST_PREFIX + runId + ":"。
     * 测试里所有键都必须以它开头，否则 cleanup 扫不到（残留即事故）。
     */
    public String keyPrefix() {
        return RedisKeyConstants.TEST_PREFIX + runId + ":";
    }

    /**
     * 【文章 27-16】按解析坐标清理（内嵌场景默认入口）。
     * 坐标来自 RedisCoordinates：系统属性 → 环境变量 → 缺省。
     */
    public long cleanup() {
        return cleanup(RedisCoordinates.host(), RedisCoordinates.port(),
                RedisCoordinates.password(), RedisCoordinates.database());
    }

    /**
     * 【文章 27-16】指定库号清理：external 实测固定 db15 时用 cleanup(15)。
     * 返回实际删除的键数，测试可断言"清理彻底"（再扫一遍应为 0）。
     */
    public long cleanup(int database) {
        return cleanup(RedisCoordinates.host(), RedisCoordinates.port(),
                RedisCoordinates.password(), database);
    }

    /**
     * 【文章 27-16】全坐标清理主逻辑：SCAN 游标循环 + UNLINK 批删。
     * IOException 包装上抛——清理失败必须让测试红掉，
     * 静默吞掉会把污染留给下一轮，属于更隐蔽的故障。
     */
    public long cleanup(String host, int port, String password, int database) {
        String pattern = keyPrefix() + "*";
        long deleted = 0;
        try (RespClient client = new RespClient(host, port, password, database)) {
            String cursor = "0";
            do {
                // SCAN 回复：[新游标, 本批键数组]；COUNT 500 是每批工作量提示
                List<?> reply = (List<?>) client.command(
                        "SCAN", cursor, "MATCH", pattern, "COUNT", "500");
                cursor = (String) reply.get(0);
                List<?> keys = (List<?>) reply.get(1);
                if (!keys.isEmpty()) {
                    List<String> args = new ArrayList<>();
                    args.add("UNLINK");
                    for (Object key : keys) {
                        args.add((String) key);
                    }
                    deleted += (Long) client.command(args.toArray(new String[0]));
                }
            } while (!"0".equals(cursor));
            return deleted;
        } catch (IOException e) {
            throw new UncheckedIOException("测试键清理失败（" + host + ":" + port
                    + " db" + database + "，模式 " + pattern + "）", e);
        }
    }
}