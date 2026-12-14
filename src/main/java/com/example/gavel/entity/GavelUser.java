package com.example.gavel.entity;

import java.time.LocalDateTime;

/**
 * 【文章 27-16】竞买人账号实体：与 schema.sql 的 gavel_user 表逐列对应。
 *
 * <p>业务作用：拍卖行的参与者账户。出价前必须登录（M4 用 BCrypt 校验
 * passwordHash），出价/下单/关注清单都以本表 id 作为 userId 外键。
 * 没有它，出价无法归属到人，排行榜与订单都无从谈起。
 *
 * <p>形态决策（实测记录）：本任务优先尝试 Java record，但 EntityJacksonRoundTripTest
 * 实测证明 record 与生产序列化策略不兼容——RedisConfig 的 ObjectMapper 用
 * activateDefaultTyping(NON_FINAL) 写 @class 类型指纹，而 record 隐式 final，
 * 指纹被跳过，RedisTemplate 无类型读回直接抛
 * InvalidTypeIdException("missing type id property '@class'")。
 * 故全部实体采用非 final POJO（无参构造 + getter/setter）：
 * 非 final 类才带 @class，缓存读回才能还原具体类型。
 * 这是"缓存往返契约"压倒"语法简洁"的取舍，五个模块统一遵守。
 *
 * <p>语法机制：私有字段 + 公开访问器是 Jackson 的标准绑定形态——
 * 序列化按 getter 推导属性名（getPasswordHash→passwordHash），
 * 反序列化走无参构造 + setter；字段类型与 JDBC 列严格对应：
 * BIGINT→Long、VARCHAR→String、TIMESTAMP→LocalDateTime（JDBC 4.2 原生映射）。
 */
public class GavelUser {

    /** 账号主键（BIGINT AUTO_INCREMENT）：全平台 userId 的唯一来源；插入前为 null，由数据库生成后经仓储回填 */
    private Long id;

    /** 登录名（VARCHAR(64) UNIQUE NOT NULL）：唯一约束防重复注册；种子 bidder_a/b/c 供模块测试直接登录 */
    private String username;

    /** BCrypt 摘要（VARCHAR(128) NOT NULL）：绝不存明文，库被拖走也无法还原密码；演示密码 123456 仅演示用，生产必须强随机 */
    private String passwordHash;

    /** 展示昵称（VARCHAR(64) 可空）：排行榜/出价记录对外显示用；与登录名分离——登录名是凭证，昵称是门面 */
    private String nickname;

    /** 注册时间（TIMESTAMP DEFAULT CURRENT_TIMESTAMP）：插入时不赋值，由数据库默认值生成，时间以服务端为准 */
    private LocalDateTime createdAt;

    /** 【文章 27-16】无参构造：Jackson 反序列化的入口——先 new 空对象再逐字段 set，缺了它 JSON 还原直接失败 */
    public GavelUser() {
    }

    /** 【文章 27-16】主键访问器：插入后由仓储回填的生成键，模块拼缓存/锁键都用它 */
    public Long getId() {
        return id;
    }

    /** 【文章 27-16】主键设置器：仅供 RowMapper/测试装配使用，业务代码不应改已有账号的 id */
    public void setId(Long id) {
        this.id = id;
    }

    /** 【文章 27-16】登录名访问器：M4 认证按 username 查账号 */
    public String getUsername() {
        return username;
    }

    /** 【文章 27-16】登录名设置器：注册/RowMapper 装配用 */
    public void setUsername(String username) {
        this.username = username;
    }

    /** 【文章 27-16】密码摘要访问器：只给 BCrypt matches 校验用，严禁进任何响应体 */
    public String getPasswordHash() {
        return passwordHash;
    }

    /** 【文章 27-16】密码摘要设置器：注册时写入 BCrypt 输出，绝不接收明文 */
    public void setPasswordHash(String passwordHash) {
        this.passwordHash = passwordHash;
    }

    /** 【文章 27-16】昵称访问器：出价排行榜/流水展示竞买人称谓 */
    public String getNickname() {
        return nickname;
    }

    /** 【文章 27-16】昵称设置器：注册/资料修改用，可空 */
    public void setNickname(String nickname) {
        this.nickname = nickname;
    }

    /** 【文章 27-16】注册时间访问器：账号年龄/风控参考 */
    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    /** 【文章 27-16】注册时间设置器：RowMapper 从数据库默认值列读回 */
    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }
}