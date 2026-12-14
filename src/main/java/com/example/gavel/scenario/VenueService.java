package com.example.gavel.scenario;

import com.example.gavel.common.RedisKeyConstants;
import com.example.gavel.entity.Venue;
import com.example.gavel.repository.VenueRepository;
import io.lettuce.core.codec.ByteArrayCodec;
import io.lettuce.core.output.ArrayOutput;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.geo.Circle;
import org.springframework.data.geo.Distance;
import org.springframework.data.geo.GeoResult;
import org.springframework.data.geo.GeoResults;
import org.springframework.data.geo.Metrics;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.connection.DecoratedRedisConnection;
import org.springframework.data.redis.connection.RedisGeoCommands.GeoRadiusCommandArgs;
import org.springframework.data.redis.connection.lettuce.LettuceConnection;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 【文章 27-7】附近预展场馆服务（GEO 结构）：坐标索引 + 半径检索。
 *
 * <p>四问框架：
 * <ol>
 *   <li><b>解决什么问题</b>：竞买人看线上拍品之余想就近实物验看，
 *       "我附近 10 公里有哪些预展场馆、各多远"。核心诉求是
 *       坐标写入 + 半径检索 + 距离排序，数据量小（场馆个位数）但
 *       检索形态是空间查询，普通 KV 无法表达。</li>
 *   <li><b>不用会怎样</b>：MySQL 存经纬度后"附近检索"要全表取出
 *       逐行算 Haversine 公式再排序（无空间索引时），或引入
 *       ST_Distance_Sphere 逐行计算——场馆量小尚可，但每个竞买人
 *       每次打开页面都压一次库；GEO 把空间索引做进内存结构，
 *       检索微秒级且天然支持按距离排序。</li>
 *   <li><b>替代方案（只列同等或更优）</b>：PostGIS 在复杂空间查询上
 *       更优——多边形围栏（"某行政区内的场馆"）、最近邻 KNN、
 *       空间连接、百万级 POI 都是其主场；本场景只有"圆形半径 +
 *       距离排序"这一种固定形态且数据量个位数，Redis GEO 更轻更快，
 *       无需为它引入一套空间数据库。选型论证：检索形态简单 +
 *       数据量小 + 读高频，GEO 是靶心。</li>
 *   <li><b>利用 Redis 什么性质 / 适用边界</b>：GEO 底层就是 ZSet——
 *       经纬度经 geohash 编码成 52 位整数当 score（先经度后纬度
 *       交错位），member 是业务 id。geohash 的关键性质：前缀越长
 *       表示的网格越小，"附近"≈"score 相邻"，于是半径检索转化为
 *       ZSet 的 score 区间扫描（skiplist O(logN)），再对候选集逐个
 *       算精确球面距离过滤。GEOADD/GEOSEARCH 因此复用 ZSet 的全部
 *       基建（ZREM 可删场馆、ZCARD 可数场馆）。边界：52 位编码有
 *       ~0.5% 距离误差；两极/国际日期变更线附近网格退化；
 *       不支持多边形/路径类空间计算——那些交给 PostGIS。</li>
 * </ol>
 *
 * <p>双命令对照（版本演进）：GEORADIUS（≥3.2，embedded 5.0.14 可跑）
 * 与 GEOSEARCH（≥6.2，云端补测）语义等价，后者把"中心点来源"
 * （FROMLONLAT/FROMMEMBER）与"范围形状"（BYRADIUS/BYBOX）拆成正交
 * 选项，语法更清晰且支持 ANY 提前终止。本服务两条路线都实现：
 * nearbyViaRadius 走 GEORADIUS（基线），nearbyViaSearch 走 GEOSEARCH
 * （≥6.2 守卫测试），文章可并排展示命令演进。
 *
 * <p>键名契约：VENUE_GEO 常量按冻结契约直接作完整键使用
 * （"GEOADD VENUE_GEO lon lat venueId"，member=venueId）；
 * 测试构造器注入 TEST_PREFIX 命名空间做定向隔离。
 * GEOADD 参数顺序铁律：经度在前纬度在后（Point 的 x=经度 y=纬度），
 * 写反会把场馆定位到地球另一侧。
 */
@Service
public class VenueService {

    /** 字符串模板：GEO 命令族挂在 opsForGeo，原生 GEOSEARCH 走 execute */
    private final StringRedisTemplate redis;

    /** 场馆仓储：预热数据源（findAll）+ 检索命中后的详情回查（findById） */
    private final VenueRepository venueRepository;

    /** GEO 键：生产 = RedisKeyConstants.VENUE_GEO（冻结契约直接作完整键） */
    private final String geoKey;

    /** 【文章 27-7】生产构造器：键委托冻结常量，仓储构造器注入 */
    @Autowired
    public VenueService(StringRedisTemplate redis, VenueRepository venueRepository) {
        this(redis, venueRepository, RedisKeyConstants.VENUE_GEO);
    }

    /** 【文章 27-7】全参构造器：测试注入 TEST_PREFIX 命名空间 */
    public VenueService(StringRedisTemplate redis, VenueRepository venueRepository, String geoKey) {
        this.redis = redis;
        this.venueRepository = venueRepository;
        this.geoKey = geoKey;
    }

    /**
     * 【文章 27-7】预热：数据库全量场馆 → GEOADD（经度在前纬度在后）。
     * 语法：opsForGeo().add(key, new Point(lon, lat), member)——
     * Point 构造器 x=经度 y=纬度（与数学坐标直觉一致，与"纬度在前"
     * 的口语直觉相反，这正是 GEOADD 的经典翻车点）；member=venueId
     * 字符串。返回新增成员数（已存在的坐标更新不计入）。
     * 业务：应用启动/场馆资料变更后调用；场馆量个位数，全量重建
     * 成本可忽略，幂等可重复执行（GEOADD 对已有 member 是覆盖坐标）。
     */
    public long warmUp() {
        long added = 0;
        for (Venue venue : venueRepository.findAll()) {
            Long n = redis.opsForGeo().add(geoKey,
                    new Point(venue.getLongitude().doubleValue(), venue.getLatitude().doubleValue()),
                    String.valueOf(venue.getId()));
            added += n == null ? 0 : n;
        }
        return added;
    }

    /**
     * 【文章 27-7】附近检索·GEOSEARCH 路线（≥6.2，云端补测）。
     * 原生语法逐段：GEOSEARCH key FROMLONLAT lon lat BYRADIUS radius km
     * ASC WITHDIST COUNT limit——
     * FROMLONLAT：中心点来自显式经纬度（对照 FROMMEMBER 以成员为中心）；
     * BYRADIUS：圆形范围（对照 BYBOX 矩形）；ASC：按距离升序（近的在前）；
     * WITHDIST：每个命中附带距离；COUNT：截断条数。
     * 原生 execute 直发：Spring Data 3.5 的 opsForGeo().search 也封装了
     * GEOSEARCH，这里用 execute 是为了文章逐词展示命令原文。
     * ★输出类型陷阱（云 8.2 首跑 nearby 4→0 的根因）：两参 execute
     * 按命令名查 LettuceConnection$TypeHints 选解码器，GEOSEARCH
     * 未收录 → 落默认 ByteArrayOutput，嵌套数组的 multi() 是空操作
     * ——回复被丢成空 List，本地内嵌恰好同样丢空所以从未暴露。
     * 正解：三参 execute 显式 ArrayOutput（bulk 元素→byte[]、
     * 嵌套→List），与 Redis60Demo.nativeExecute 同款手法。
     * 回复（RESP2）：[[member, dist], ...]，bulk 字符串以 byte[] 回传，
     * str() 统一转文本；命中后 findById 回查名称/地址，查空跳过
     * （GEO 与库短暂不一致是正常分支，不 NPE）。
     */
    public List<NearbyVenue> nearbyViaSearch(double lon, double lat, double km, int limit) {
        // GEOSEARCH WITHDIST 回复嵌套数组 [[member, dist], ...] → ArrayOutput
        Object reply = nativeExecute("GEOSEARCH", new ArrayOutput<>(ByteArrayCodec.INSTANCE),
                geoKey.getBytes(StandardCharsets.UTF_8),
                "FROMLONLAT".getBytes(StandardCharsets.UTF_8),
                String.valueOf(lon).getBytes(StandardCharsets.UTF_8),
                String.valueOf(lat).getBytes(StandardCharsets.UTF_8),
                "BYRADIUS".getBytes(StandardCharsets.UTF_8),
                String.valueOf(km).getBytes(StandardCharsets.UTF_8),
                "km".getBytes(StandardCharsets.UTF_8),
                "ASC".getBytes(StandardCharsets.UTF_8),
                "WITHDIST".getBytes(StandardCharsets.UTF_8),
                "COUNT".getBytes(StandardCharsets.UTF_8),
                String.valueOf(limit).getBytes(StandardCharsets.UTF_8));
        List<NearbyVenue> result = new ArrayList<>();
        if (!(reply instanceof List<?> rows)) {
            return result;
        }
        for (Object row : rows) {
            // 每行 [member, dist]：WITHDIST 把距离附在成员后
            if (!(row instanceof List<?> pair) || pair.size() < 2) {
                continue;
            }
            long venueId = Long.parseLong(str(pair.get(0)));
            BigDecimal dist = new BigDecimal(str(pair.get(1)));
            venueRepository.findById(venueId).ifPresent(venue ->
                    result.add(new NearbyVenue(venueId, venue.getName(), venue.getAddress(), dist)));
        }
        return result;
    }

    /**
     * 【文章 27-7】附近检索·GEORADIUS 路线（≥3.2，embedded 基线可跑）。
     * 语法：opsForGeo().radius(key, Circle, args) 即 GEORADIUS key lon lat
     * radius km WITHDIST ASC COUNT n——Circle = 中心 Point + Distance
     * （公里计量显式 Metrics.KILOMETERS，不写单位默认米是经典坑）；
     * GeoRadiusCommandArgs 链式声明 WITHDIST/ASC/COUNT。
     * 与 GEOSEARCH 的对照：语义等价，GEORADIUS 在 6.2 起被标记 deprecated
     * （仍可用），新代码应优先 GEOSEARCH；本方法保留是为了低版本兼容
     * 与文章演进对照。回查补全逻辑与 search 路线一致。
     */
    public List<NearbyVenue> nearbyViaRadius(double lon, double lat, double km, int limit) {
        Circle circle = new Circle(new Point(lon, lat), new Distance(km, Metrics.KILOMETERS));
        GeoRadiusCommandArgs args = GeoRadiusCommandArgs.newGeoRadiusArgs()
                .includeDistance().sortAscending().limit(limit);
        GeoResults<org.springframework.data.redis.connection.RedisGeoCommands.GeoLocation<String>> results =
                redis.opsForGeo().radius(geoKey, circle, args);
        List<NearbyVenue> result = new ArrayList<>();
        if (results == null) {
            return result;
        }
        for (GeoResult<org.springframework.data.redis.connection.RedisGeoCommands.GeoLocation<String>> geo : results) {
            long venueId = Long.parseLong(geo.getContent().getName());
            BigDecimal dist = BigDecimal.valueOf(geo.getDistance().getValue());
            venueRepository.findById(venueId).ifPresent(venue ->
                    result.add(new NearbyVenue(venueId, venue.getName(), venue.getAddress(), dist)));
        }
        return result;
    }

    /**
     * 【文章 27-7】两场馆间距离（GEODIST key m1 m2 km）。
     * O(logN)：先 ZSCORE 取两成员 geohash 解码回坐标，再算球面距离。
     * 任一成员不存在返回 nil → Optional.empty（"场馆还没预热"是正常分支）。
     * 业务：行程规划"从会议中心到美术馆多远"。
     */
    public Optional<Double> distanceKm(long venueA, long venueB) {
        Distance distance = redis.opsForGeo().distance(geoKey,
                String.valueOf(venueA), String.valueOf(venueB), Metrics.KILOMETERS);
        return distance == null ? Optional.empty() : Optional.of(distance.getValue());
    }

    /**
     * 【文章 27-7】场馆 geohash 字符串（GEOHASH key member）。
     * 返回 11 字符标准 geohash（如 "wtm6dt1b"）——52 位整数编码的
     * base32 文本形态，前缀相同≈地理相邻。业务：分享链接带 geohash
     * 可在地图服务直接定位；也用于文章展示"坐标如何变成字符串"。
     * 成员不存在返回 null 元素（List 占位），调用方判空。
     */
    public Optional<String> geohashOf(long venueId) {
        List<String> hashes = redis.opsForGeo().hash(geoKey, String.valueOf(venueId));
        if (hashes == null || hashes.isEmpty() || hashes.get(0) == null) {
            return Optional.empty();
        }
        return Optional.of(hashes.get(0));
    }

    /**
     * 【文章 27-7】场馆坐标回读（GEOPOS key member）。
     * 返回 Point（x=经度 y=纬度）；GEOPOS 从 geohash 解码，与写入值
     * 有末位漂移（52 位量化误差，约厘米级）——断言用容差比较而非等值。
     * 业务：地图打点/坐标审计。成员不存在返回 empty。
     */
    public Optional<Point> positionOf(long venueId) {
        List<Point> points = redis.opsForGeo().position(geoKey, String.valueOf(venueId));
        if (points == null || points.isEmpty() || points.get(0) == null) {
            return Optional.empty();
        }
        return Optional.of(points.get(0));
    }

    /**
     * 【文章 27-7】原生通道统一入口：取原生 LettuceConnection 三参 execute。
     * 显式 CommandOutput 绕过 TypeHints（陷阱详见 Redis60Demo 类头第四问）；
     * getDelegate() 剥掉 StringRedisTemplate 的装饰器/代理壳。
     */
    private Object nativeExecute(String command, ArrayOutput<byte[], byte[]> output, byte[]... args) {
        return redis.execute((RedisCallback<Object>) connection ->
                ((LettuceConnection) ((DecoratedRedisConnection) connection).getDelegate())
                        .execute(command, output, args));
    }

    /**
     * 【文章 27-7】原生回复转文本：Lettuce 的 execute 对 bulk string
     * 回传 byte[]（不经模板序列化器），对简单状态/整数各有形态——
     * 统一 str() 兜底转换，避免调用点散落 instanceof。
     */
    private static String str(Object raw) {
        if (raw instanceof byte[] bytes) {
            return new String(bytes, StandardCharsets.UTF_8);
        }
        return String.valueOf(raw);
    }
}