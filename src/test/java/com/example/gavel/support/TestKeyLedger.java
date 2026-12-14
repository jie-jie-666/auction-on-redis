package com.example.gavel.support;

import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 【文章 27-16】测试键登记清单：业务前缀键的定向清理助手（供各模块测试复用）。
 *
 * <p>═══ 为什么需要它（与 TestKeyCleanup 的分工） ═══
 * TestKeyCleanup 按 "gavel:test:&lt;runId&gt;:*" 前缀 SCAN 清理——只适用于
 * 测试自造前缀键。但域服务测试（出价/幂等/号牌/门闩）必须走<b>真实业务键</b>
 * （BID_DEDUP+lotId、IDEMPOTENT+requestId、SEMAPHORE_PADDLE+sessionId……），
 * 这些键不带测试前缀，SCAN 前缀模式扫不到。 leader 裁定的定向清理纪律：
 * <ol>
 *   <li>测试用唯一业务 id（≥900000 或 nanoTime 派生），避开种子数据 1-8；</li>
 *   <li>每个测试类维护"本类会写入哪些键"的登记清单，写入前 register；</li>
 *   <li>@AfterAll 对登记清单精确 UNLINK——绝不 FLUSHDB/FLUSHALL（会清掉
 *       别人的数据），绝不 KEYS *（O(N) 全量阻塞服务端）。</li>
 * </ol>
 * 本类就是第 2、3 步的载体：登记是 O(1) 内存操作，清理是 O(登记数) 的
 * UNLINK 批删（异步释放内存，比 DEL 同步释放大对象更平滑）。
 *
 * <p>═══ 机制说明（复用者必读） ═══
 * <ul>
 *   <li><b>库号跟随写连接</b>：unlink 走注入的 StringRedisTemplate，
 *       与测试写入用同一连接工厂——内嵌场景落 db0、external 场景落 db15，
 *       清理天然与写入同库，不会删错库（TestKeyCleanup 的 RespClient
 *       则需要显式传库号，这是两者的关键差异）；</li>
 *   <li><b>UNLINK 对不存在的键返回 0 不报错</b>：登记了但实际没写入的键
 *       （如降级路径不建键）无需剔除，清理幂等安全；</li>
 *   <li><b>LinkedHashSet 去重保序</b>：同一键重复登记只删一次，
 *       保序让清理日志可预测；本助手只在测试线程登记（@AfterAll 清理），
 *       无并发写入场景，不需要并发集合；</li>
 *   <li><b>用法</b>：构造注入 StringRedisTemplate 后 new 本助手，
 *       测试方法里 ledger.register(键)，@AfterAll 调 unlinkRegistered()。
 *       登记必须覆盖"可能写入"的全部键（含失败路径残留，如毒值键）。</li>
 * </ul>
 *
 * <p>语法机制：final 类不可继承；构造器注入模板（与主代码同款纪律）；
 * unlink(Collection) 是 RedisTemplate 对 UNLINK 命令的封装，返回删除数。
 */
public final class TestKeyLedger {

    /** 写入与清理共用的字符串模板：库号/坐标跟随连接工厂，两端一致 */
    private final StringRedisTemplate stringRedisTemplate;

    /** 登记清单：本测试类可能写入的全部业务键（去重保序） */
    private final Set<String> keys = new LinkedHashSet<>();

    /** 【文章 27-16】构造器注入：模板由测试类从 Spring 容器取得后传入 */
    public TestKeyLedger(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /** 【文章 27-16】登记一个键：写入前调用，@AfterAll 据此精确清理 */
    public void register(String key) {
        keys.add(key);
    }

    /** 【文章 27-16】批量登记：一次给齐本测试的全部潜在键 */
    public void registerAll(Collection<String> moreKeys) {
        keys.addAll(moreKeys);
    }

    /**
     * 【文章 27-16】精确清场：UNLINK 登记清单内全部键，返回实际删除数。
     * 空清单直接返回 0（不发命令）；清理后清单保留——重复调用幂等。
     */
    public long unlinkRegistered() {
        if (keys.isEmpty()) {
            return 0;
        }
        Long deleted = stringRedisTemplate.unlink(keys);
        return deleted == null ? 0 : deleted;
    }
}