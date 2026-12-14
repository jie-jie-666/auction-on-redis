package com.example.gavel.demo.lua;

import com.example.gavel.support.AbstractEmbeddedRedisTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【文章 29-2】【文章 27-12】LuaTableDemo 的逐项实测：把 table 的每个知识点
 * 钉死成可回归的断言。
 *
 * <p>验证什么：1-based 下标、哈希部分与混合表、ipairs 遇 nil 停 vs pairs 全遍历、
 * # 遇空洞长度未定义、insert/remove/concat、嵌套访问。
 *
 * <p>为什么这样测：table 是脚本组织数据的核心，下标与遍历规则错一点就会漏数据
 * 或读 nil。# 遇空洞一项特意只断言合法边界集合而非具体值，如实反映 Lua 语义的
 * 不确定性，避免把"本构建恰好返回 3"当成普适规律误导读者。
 *
 * <p>接入方式：继承 AbstractEmbeddedRedisTest 获得容器 + 共享内嵌 Redis；
 * 纯语法演示不写键，无需清场；构造器显式 @Autowired 注入被测 Demo。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：table 的每个知识点，对应脚本组织数据的核心
 *       规则：1-based 下标（t[0]=nil）；哈希部分与混合表（# 只数
 *       数组）；ipairs 遇 nil 停 vs pairs 全遍历；# 遇空洞长度未定义；
 *       insert/remove/concat；嵌套访问。</li>
 *   <li><b>②怎么测</b>：真实 Redis 纯语法脚本不写键，无需清场；确定性
 *       精确断言（"10|nil|3|30"、"gavel|100|1|nil"、"1|3"、"a,b|c|z"、
 *       "7|200|2"）；# 空洞项用 isIn("1","3") 断言合法边界集合；
 *       超时预算基类继承。</li>
 *   <li><b>③为什么可以这样测</b>：# 遇空洞长度未定义——只断言合法
 *       边界集合不钉具体值，如实反映 Lua 语义的不确定性，避免把
 *       "本构建恰好返回 3"当成普适规律误导读者（语言级未定义行为
 *       的诚实断言策略，非环境噪声容忍）；下标与遍历规则错一点就
 *       会漏数据或读 nil，其余规则确定性可逐字断言。</li>
 * </ul>
 */
class LuaTableDemoTest extends AbstractEmbeddedRedisTest {

    private final LuaTableDemo demo;

    /** 【文章 29-2】【文章 27-12】构造器注入被测 Demo，@Autowired 必须显式标注。 */
    @Autowired
    LuaTableDemoTest(LuaTableDemo demo) {
        this.demo = demo;
    }

    /**
     * 【文章 29-2】【文章 27-12】数组部分 1-based：t[1]=10、t[0]=nil、#t=3、t[#t]=30。
     */
    @Test
    void arrayPartIsOneBased() {
        assertThat(demo.oneBasedIndexing()).isEqualTo("10|nil|3|30");
    }

    /**
     * 【文章 29-2】【文章 27-12】混合表：点号与方括号访问哈希键等价，# 只数数组部分，
     * 不存在的键得 nil。
     */
    @Test
    void hashPartAndArrayPartCoexist() {
        assertThat(demo.hashPartAndMixed()).isEqualTo("gavel|100|1|nil");
    }

    /**
     * 【文章 29-2】【文章 27-12】ipairs 遇 nil 停（只 1 个），pairs 遍历全部键（3 个）。
     */
    @Test
    void ipairsStopsAtNilPairsCoversAll() {
        assertThat(demo.ipairsVsPairs()).isEqualTo("1|3");
    }

    /**
     * 【文章 29-2】【文章 27-12】# 遇 nil 空洞长度未定义：只断言落在合法边界 {1,3} 内，
     * 不钉死具体值，如实反映 Lua 语义。
     */
    @Test
    void lengthWithHoleIsAnyBorder() {
        assertThat(demo.lengthWithHole()).isIn("1", "3");
    }

    /**
     * 【文章 29-2】【文章 27-12】insert/remove/concat：追加与指定位置插入、弹出末/首元素、
     * 剩余数组连接成字符串。
     */
    @Test
    void insertRemoveConcatBehaveAsDocumented() {
        assertThat(demo.insertRemoveConcat()).isEqualTo("a,b|c|z");
    }

    /**
     * 【文章 29-2】【文章 27-12】嵌套 table 逐级访问：t.lot.id=7、第二个出价 200、出价数组长 2。
     */
    @Test
    void nestedTableAccess() {
        assertThat(demo.nestedTable()).isEqualTo("7|200|2");
    }
}