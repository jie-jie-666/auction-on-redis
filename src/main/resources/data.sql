-- ============================================================
-- 【文章 27-16】种子数据：3 竞买人 / 4 分类 / 2 场次 / 8 拍品 / 4 场馆
-- 全部为虚构数据（云江市为虚构城市），与任何真实业务无关。
-- 场次时间窗固定在未来（2027 年），保证"预展中"语义长期稳定。
-- ============================================================

-- 竞买人：password_hash 由 BCryptPasswordEncoder 对演示密码 123456 真实生成
-- （BCrypt 强度 10，已用 checkpw 验证匹配）。
-- 演示密码 123456 仅演示用，生产必须强随机。
INSERT INTO gavel_user (username, password_hash, nickname) VALUES
    ('bidder_a', '$2a$10$c5zyMP8O2OWOR4F.mJPn7ePs8HYK/kVkSGhnUVFOL.pp2H5Lha.2W', '竞买人甲'),
    ('bidder_b', '$2a$10$c5zyMP8O2OWOR4F.mJPn7ePs8HYK/kVkSGhnUVFOL.pp2H5Lha.2W', '竞买人乙'),
    ('bidder_c', '$2a$10$c5zyMP8O2OWOR4F.mJPn7ePs8HYK/kVkSGhnUVFOL.pp2H5Lha.2W', '竞买人丙');

-- 四大根分类：parent_id=0，sort_order 决定前台展示顺序
INSERT INTO lot_category (name, parent_id, sort_order) VALUES
    ('瓷器', 0, 1),
    ('书画', 0, 2),
    ('玉器', 0, 3),
    ('杂项', 0, 4);

-- 两个未来场次：春拍瓷玉专场 / 夏拍书画专场，状态 SCHEDULED（待开拍）
INSERT INTO auction_session (title, start_time, end_time, status) VALUES
    ('云江春拍·瓷玉专场', '2027-06-01 10:00:00', '2027-06-01 18:00:00', 'SCHEDULED'),
    ('云江夏拍·书画专场', '2027-06-15 10:00:00', '2027-06-15 18:00:00', 'SCHEDULED');

-- 8 件拍品：两场各 4 件、四类各 2 件；预展期（ON_VIEW）尚无出价，
-- current_price 与 start_price 一致；random_code 为对外防遍历短码
INSERT INTO lot (session_id, category_id, title, description, start_price, current_price, status, random_code) VALUES
    (1, 1, '青釉缠枝莲纹瓶', '仿宋青釉，釉色温润，缠枝莲纹刻花，高 28 厘米', 8000.00, 8000.00, 'ON_VIEW', 'GV270001'),
    (1, 2, '溪山行旅图立轴', '纸本水墨，近代名家仿范宽笔意，画心 120x55 厘米', 30000.00, 30000.00, 'ON_VIEW', 'GV270002'),
    (1, 3, '白玉雕螭龙纹佩', '和田白玉籽料，螭龙镂空雕，玉质细腻油润', 12000.00, 12000.00, 'ON_VIEW', 'GV270003'),
    (1, 4, '铜胎掐丝珐琅香炉', '景泰蓝工艺，缠枝纹饰，双耳三足，高 15 厘米', 6000.00, 6000.00, 'ON_VIEW', 'GV270004'),
    (2, 1, '粉彩花鸟纹盖罐', '清晚期粉彩，花鸟生动，带原盖，高 22 厘米', 15000.00, 15000.00, 'ON_VIEW', 'GV270005'),
    (2, 2, '行书七言联', '纸本行书，笔力遒劲，单联 138x32 厘米', 9000.00, 9000.00, 'ON_VIEW', 'GV270006'),
    (2, 3, '翡翠巧雕白菜摆件', '冰种翡翠，俏色巧雕，寓意百财，高 18 厘米', 50000.00, 50000.00, 'ON_VIEW', 'GV270007'),
    (2, 4, '竹雕留青臂搁', '留青竹刻，山水人物，包浆自然，长 26 厘米', 4000.00, 4000.00, 'ON_VIEW', 'GV270008');

-- 4 个虚构预展场馆（云江市），经纬度集中在 120.1x / 30.2x 一带，
-- 供 GEO"附近预展场馆"检索演示
INSERT INTO venue (name, address, longitude, latitude) VALUES
    ('云江国际会议中心', '云江市滨江大道 88 号', 120.152300, 30.241500),
    ('云江美术馆预展厅', '云江市文三路 12 号', 120.131200, 30.265800),
    ('钱塘江畔拍卖厅', '云江市江南大道 369 号', 120.187600, 30.208900),
    ('西溪湿地预展园', '云江市天目山路 518 号', 120.109800, 30.277100);