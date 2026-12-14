package com.example.gavel.repository;

import com.example.gavel.entity.Venue;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

import java.sql.PreparedStatement;
import java.util.List;
import java.util.Optional;

/**
 * 【文章 27-16】预展场馆仓储：venue 表的唯一数据访问入口。
 *
 * <p>业务作用：M3 启动时 findAll 把全部场馆经纬度写入 GEO 集合
 * （VENUE_GEO 键，member=venueId），之后"附近的预展场馆"检索走
 * GEOSEARCH 纯 Redis 完成；检索结果拿到 venueId 后再 findById 回查
 * 名称/地址补全展示。没有本仓储，GEO 场景既无预热数据源也无详情回源。
 *
 * <p>语法机制：@Repository 注册 Bean 并启用异常翻译（JDBC 受检
 * SQLException 统一转 Spring DataAccessException 体系）；构造器注入
 * final JdbcTemplate；手写 RowMapper 显式映射 5 列——经纬度是
 * DECIMAL(10,6)，必须 getBigDecimal 精确读取，经 double 中转会引入
 * 末位漂移（虽然 GEOADD 底层按 double 计算，存储与回查层保持十进制精确）。
 *
 * <p>本表特殊点：venue 是七表中唯一没有时间戳列的表（场馆是静态资料，
 * 无创建/更新审计需求），因此 insert 显式写入全部业务列，
 * 不存在"交给数据库默认值"的列；生成键列名仍显式指定，与其余六仓储同一纪律。
 */
@Repository
public class VenueRepository {

    /** 查询列清单常量：与 schema.sql 的 5 列一一对应，SELECT 共用防漂移 */
    private static final String COLUMNS = "id, name, address, longitude, latitude";

    /**
     * 【文章 27-16】手写行映射器：ResultSet 一行 → Venue。
     * 语法机制：RowMapper&lt;Venue&gt; 是函数式接口（单抽象方法
     * mapRow(ResultSet, int)），lambda 即实现；static final 无状态，
     * 多线程并发调用安全，全仓储共享一个实例零开销。
     * 经纬度 getBigDecimal：DECIMAL 直达 BigDecimal 零精度损失；
     * getString 对 NULL 列天然返回 null，不会 NPE。
     */
    private static final RowMapper<Venue> ROW_MAPPER = (rs, rowNum) -> {
        Venue venue = new Venue();
        venue.setId(rs.getLong("id"));
        venue.setName(rs.getString("name"));
        venue.setAddress(rs.getString("address"));
        venue.setLongitude(rs.getBigDecimal("longitude"));
        venue.setLatitude(rs.getBigDecimal("latitude"));
        return venue;
    };

    /** 唯一依赖：JDBC 门面。final 保证构造后不可变，线程安全的前提 */
    private final JdbcTemplate jdbc;

    /**
     * 【文章 27-16】构造器注入：Spring 对单构造器类自动装配（无需 @Autowired），
     * 依赖在构造期一次性给齐——不存在"半初始化 Bean"被并发看到的窗口。
     */
    public VenueRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 【文章 27-16】按主键查场馆：GEOSEARCH 命中 venueId 后的详情回查。
     * Optional 显式表达"可能不存在"：GEO 集合与数据库可能短暂不一致
     * （场馆刚删但 GEO 成员未清），调用方必须处理 empty 分支而非裸 get。
     * query 返回 List 再 stream().findFirst()：主键查询至多一行，
     * 用 queryForObject 会在查空时抛 EmptyResultDataAccessException，
     * Optional 语义要求"查空是正常分支不是异常"。
     */
    public Optional<Venue> findById(long id) {
        return jdbc.query("SELECT " + COLUMNS + " FROM venue WHERE id = ?",
                ROW_MAPPER, id).stream().findFirst();
    }

    /**
     * 【文章 27-16】全量场馆：M3 GEO 预热的数据源（场馆总量个位数，全量可接受）。
     * ORDER BY id 保证确定性顺序——没有 ORDER BY 时行序随执行计划漂移，
     * 预热日志/测试断言都会不稳定，列表查询必带排序是公共纪律。
     */
    public List<Venue> findAll() {
        return jdbc.query("SELECT " + COLUMNS + " FROM venue ORDER BY id", ROW_MAPPER);
    }

    /**
     * 【文章 27-16】新建场馆，返回生成主键。
     * 语法机制：jdbc.update(PreparedStatementCreator, KeyHolder) 重载——
     * lambda 拿到原生 Connection 自建 PreparedStatement，第二参
     * new String[]{"id"} 显式声明"只把 id 列当生成键返回"。
     * 为什么必须指定列名：H2 MySQL 兼容模式会把带 DEFAULT 的列一并
     * 塞进生成键结果集（既有实测坑），泛化写法 getKey() 可能取错列；
     * venue 表虽无 DEFAULT 列，仍统一显式指定——七仓储同一纪律，
     * 防将来加列时静默踩坑。
     * 业务约定：插入成功后调用方（M3）应立即 GEOADD 写入 VENUE_GEO，
     * 参数顺序"经度在前纬度在后"（longitude, latitude, member=生成id），
     * 写反会把场馆定位到地球另一侧。
     */
    public long insert(Venue venue) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            PreparedStatement ps = connection.prepareStatement(
                    "INSERT INTO venue (name, address, longitude, latitude) "
                            + "VALUES (?, ?, ?, ?)",
                    new String[]{"id"});
            ps.setString(1, venue.getName());
            ps.setString(2, venue.getAddress());
            ps.setBigDecimal(3, venue.getLongitude());
            ps.setBigDecimal(4, venue.getLatitude());
            return ps;
        }, keyHolder);
        return keyHolder.getKey().longValue();
    }
}