-- ============================================================
-- 【文章 27-16】落槌拍卖行表结构（H2 MySQL 兼容模式可直接执行）
-- 约定：SQL 注释一律 -- 单独成行；主键 BIGINT AUTO_INCREMENT；
-- 金额 DECIMAL(12,2) 精确十进制（浮点会丢分，拍卖金额不可接受）；
-- 时间 TIMESTAMP；状态用 VARCHAR(16) 存枚举名（可读、可演进）。
-- 幂等重建：每个 CREATE 前先 DROP IF EXISTS。原因：命名内存库
-- jdbc:h2:mem:gavel;DB_CLOSE_DELAY=-1 在同一 JVM 的多个测试上下文间共享
-- （@JdbcTest 切片与 @SpringBootTest 全量容器各起一次 sql.init），
-- 不先 DROP 则第二个上下文重跑本脚本必报 Table already exists（实测踩坑）。
-- DROP 后 data.sql 随之重新灌种子，行数契约不受影响。
-- ============================================================

-- 竞买人账号：password_hash 存 BCrypt 摘要，绝不明文
DROP TABLE IF EXISTS gavel_user;
CREATE TABLE gavel_user (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    username VARCHAR(64) UNIQUE NOT NULL,
    password_hash VARCHAR(128) NOT NULL,
    nickname VARCHAR(64),
    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

-- 拍品分类树：parent_id=0 表示根分类，sort_order 控制展示顺序
DROP TABLE IF EXISTS lot_category;
CREATE TABLE lot_category (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    name VARCHAR(64),
    parent_id BIGINT DEFAULT 0,
    sort_order INT DEFAULT 0,
    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

-- 拍卖场次：一批拍品在统一时间窗内预展与竞价
DROP TABLE IF EXISTS auction_session;
CREATE TABLE auction_session (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    title VARCHAR(128),
    start_time TIMESTAMP,
    end_time TIMESTAMP,
    status VARCHAR(16) DEFAULT 'SCHEDULED',
    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

-- 拍品：current_price 随出价推进，random_code 是防遍历的对外短码
DROP TABLE IF EXISTS lot;
CREATE TABLE lot (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    session_id BIGINT,
    category_id BIGINT,
    title VARCHAR(128),
    description VARCHAR(512),
    start_price DECIMAL(12,2),
    current_price DECIMAL(12,2),
    status VARCHAR(16) DEFAULT 'ON_VIEW',
    random_code VARCHAR(32),
    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

-- 出价流水：只增不改，排行榜/历史缓存都由它派生
DROP TABLE IF EXISTS bid_record;
CREATE TABLE bid_record (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    lot_id BIGINT,
    user_id BIGINT,
    amount DECIMAL(12,2),
    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

-- 成交订单：order_no 对外唯一，pay_deadline 驱动延时队列超时关闭
DROP TABLE IF EXISTS deal_order;
CREATE TABLE deal_order (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    order_no VARCHAR(32) UNIQUE,
    lot_id BIGINT,
    user_id BIGINT,
    amount DECIMAL(12,2),
    status VARCHAR(16) DEFAULT 'UNPAID',
    pay_deadline TIMESTAMP,
    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

-- 预展场馆：经纬度供 GEO 附近检索
DROP TABLE IF EXISTS venue;
CREATE TABLE venue (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    name VARCHAR(128),
    address VARCHAR(256),
    longitude DECIMAL(10,6),
    latitude DECIMAL(10,6)
);

-- 高频查询路径索引：按拍品查出价、按场次查拍品、按用户查订单
CREATE INDEX idx_bid_record_lot ON bid_record (lot_id);
CREATE INDEX idx_lot_session ON lot (session_id);
CREATE INDEX idx_deal_order_user ON deal_order (user_id);