package com.example.gavel.entity;

import java.time.LocalDateTime;

/**
 * 【文章 27-16】拍卖场次实体：与 schema.sql 的 auction_session 表逐列对应。
 *
 * <p>业务作用：一场拍卖是若干拍品共享的时间窗与状态容器——预展、开拍、
 * 落槌都以场次为单位推进。M2 的开拍门闩（LATCH_START）、号牌信号量
 * （SEMAPHORE_PADDLE）都按 sessionId 建键；M1 的场次索引（SESSION_INDEX）
 * 缓存"场次→拍品 id 集合"。没有场次，拍品只是散件，无法组织统一竞价节奏。
 *
 * <p>形态决策（实测记录）：record 隐式 final 与 NON_FINAL 类型指纹不兼容
 * （详见 GavelUser 类注释），故采用非 final POJO。
 *
 * <p>语法机制：状态用 String 存枚举名（实现口径 SCHEDULED/ENDED；ON_AIR/CLOSED 为设计态命名，实现未写入），
 * 与 schema 的 VARCHAR(16) 对应——可读、可演进，新增状态不必改表结构；
 * 状态机流转由业务层单点推进（落槌收官写 ENDED），实体本身不做校验（数据载体与规则分离）。
 */
public class AuctionSession {

    /** 场次主键（BIGINT AUTO_INCREMENT）：各并发对象键的业务后缀，插入前 null 由库生成 */
    private Long id;

    /** 场次标题（VARCHAR(128)）：如"云江春拍·瓷器专场"（虚构场景） */
    private String title;

    /** 开拍时间（TIMESTAMP）：种子固定未来时间窗保证测试可重复；M2 倒计时门闩据此计算等待时长 */
    private LocalDateTime startTime;

    /** 结束时间（TIMESTAMP）：SESSION_END 延时消息的到期依据（到点触发落槌/流拍判定），与 startTime 构成竞价窗口；出价落窗为设计契约，当前出价链路未校验时间窗 */
    private LocalDateTime endTime;

    /** 场次状态（VARCHAR(16) DEFAULT 'SCHEDULED'）：实现口径 SCHEDULED 待开拍 → ENDED 已结束（落槌收官写入）；ON_AIR/CLOSED 为设计态命名，实现未写入；字符串编码在 redis-cli/日志里一眼可读 */
    private String status;

    /** 创建时间（TIMESTAMP DEFAULT CURRENT_TIMESTAMP）：数据库默认值生成，插入时不赋值 */
    private LocalDateTime createdAt;

    /** 【文章 27-16】无参构造：Jackson 反序列化入口，先 new 空对象再逐字段 set */
    public AuctionSession() {
    }

    /** 【文章 27-16】主键访问器：拼 LATCH_START/SEMAPHORE_PADDLE/SESSION_INDEX 键 */
    public Long getId() {
        return id;
    }

    /** 【文章 27-16】主键设置器：RowMapper 回填生成键用 */
    public void setId(Long id) {
        this.id = id;
    }

    /** 【文章 27-16】标题访问器：场次列表/详情展示文本 */
    public String getTitle() {
        return title;
    }

    /** 【文章 27-16】标题设置器：建场次/RowMapper 装配用 */
    public void setTitle(String title) {
        this.title = title;
    }

    /** 【文章 27-16】开拍时间访问器：M2 门闩等待时长 = startTime - now */
    public LocalDateTime getStartTime() {
        return startTime;
    }

    /** 【文章 27-16】开拍时间设置器：排期变更用，开拍后不应再改 */
    public void setStartTime(LocalDateTime startTime) {
        this.startTime = startTime;
    }

    /** 【文章 27-16】结束时间访问器：SESSION_END 落槌延时消息的到期依据 */
    public LocalDateTime getEndTime() {
        return endTime;
    }

    /** 【文章 27-16】结束时间设置器：排期变更用 */
    public void setEndTime(LocalDateTime endTime) {
        this.endTime = endTime;
    }

    /** 【文章 27-16】状态访问器：读回场次状态（实现口径 SCHEDULED→ENDED）；出价主链路当前不校验场次状态——状态门禁为设计契约，实现边界见 DB 文档 §5 说明 */
    public String getStatus() {
        return status;
    }

    /** 【文章 27-16】状态设置器：仅供仓储 updateStatus 之外的装配场景，业务流转走 updateStatus 保证单点更新 */
    public void setStatus(String status) {
        this.status = status;
    }

    /** 【文章 27-16】创建时间访问器：场次审计信息 */
    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    /** 【文章 27-16】创建时间设置器：RowMapper 从数据库默认值列读回 */
    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }
}