package com.example.gavel.controller;

import com.example.gavel.cache.LotCacheService;
import com.example.gavel.common.BusinessException;
import com.example.gavel.common.Result;
import com.example.gavel.entity.Lot;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Optional;

/**
 * 【文章 27-16】拍品读接口：详情（Cache-Aside 缓存路径）与场次清单。
 *
 * <p>四问框架：
 * <ul>
 *   <li><b>为什么用 Redis</b>：详情是全站读 QPS 之最，控制器背后的
 *       LotCacheService 用 Redis 承接绝大多数读（布隆拦截+哨兵防穿透+
 *       随机 TTL 防雪崩），DB 只接首次回源。控制器本身不碰 Redis——
 *       分层纪律：Web 层只做参数绑定/响应组装，缓存策略收敛在服务层。</li>
 *   <li><b>利用 Redis 的什么性质</b>：间接利用内存速度与 TTL（经服务层）；
 *       控制器层的职责是把"缓存可能查无"翻译成明确的业务码。</li>
 *   <li><b>怎么实现</b>：GET /api/lots/{id} → Result&lt;Lot&gt;（跨模块冻结契约，
 *       M5 流水线冒烟依赖）；查无抛 BusinessException(404)，由
 *       GlobalExceptionHandler 统一翻译成 Result.fail——控制器零 try/catch。
 *       ★randomCode 抹除：返回前 setRandomCode(null)（见方法注释论证）。</li>
 *   <li><b>同等或更优替代</b>：DTO 投影（LotView）能在类型层面杜绝短码泄露，
 *       但跨模块契约冻结返回 Result&lt;Lot&gt;，故用"实体+置 null"等效方案
 *       （JSON 呈现 "randomCode":null，值为 null 不构成泄露）；
 *       实体加 @JsonIgnore 更彻底但实体契约冻结禁改。
 *       出价端点归 M2、排行归 M3，本控制器不重复实现（模块边界）。</li>
 * </ul>
 *
 * <p>语法机制：@RestController = @Controller + @ResponseBody，返回值直接
 * 经 Jackson 序列化为 JSON；@PathVariable 把 URL 段绑定为 long——
 * 非数字路径段触发类型转换异常，由全局兜底翻译成 500（参数校验演进位）。
 * 本控制器全部公开读，无需用户身份；如需身份从 request 属性
 * "gavelUserId"（Long）取（M4 拦截器写入，字符串契约禁 Java 依赖 auth 包）。
 */
@RestController
@RequestMapping("/api/lots")
public class LotController {

    /** 拍品缓存服务：详情读路径唯一入口（布隆+哨兵+Cache-Aside 全在服务层） */
    private final LotCacheService lotCacheService;

    /** 【文章 27-16】构造器注入：单依赖 final 不可变，禁字段注入 */
    public LotController(LotCacheService lotCacheService) {
        this.lotCacheService = lotCacheService;
    }

    /**
     * 【文章 27-16】拍品详情：GET /api/lots/{id} → Result&lt;Lot&gt;。
     *
     * <p>★randomCode 抹除的原因（短码安全边界）：random_code 是防遍历的
     * 对外短码，只作 URL 标识与反查凭证。若详情响应体携带真实短码，
     * 任何拿到详情 JSON 的人/脚本都同时拿到了反查凭证——短码的
     * "不可枚举"防线被响应体二次泄露击穿（爬取者无需猜码，直接读响应）。
     * 实体冻结禁改（不能加 @JsonIgnore），故返回前置 null：
     * Jackson 默认输出 "randomCode":null，值为 null 不构成泄露。
     * 缓存里存的是完整 Lot（含码，预热/反查内部要用），抹除只发生在
     * 响应组装这一步——内部数据完整性与对外最小暴露面两全。
     *
     * <p>查无分支：Optional 空是正常业务分支（布隆拦截/哨兵/真不存在），
     * 抛 404 业务异常而非返回 null data——前端按码差异化提示，
     * 全局异常处理器保证 HTTP 200 + Result.code=404 的既定外壳契约。
     */
    @GetMapping("/{id}")
    public Result<Lot> detail(@PathVariable long id) {
        Optional<Lot> lot = lotCacheService.getLotDetail(id);
        if (lot.isEmpty()) {
            throw new BusinessException(404, "拍品不存在: " + id);
        }
        Lot body = lot.get();
        // 响应组装最后一步抹除短码：缓存/内部链路保留完整值，出口最小暴露
        body.setRandomCode(null);
        return Result.success(body);
    }

    /**
     * 【文章 27-16】场次拍品清单：GET /api/lots/session/{sessionId}。
     *
     * <p>业务作用：场次详情页"本场拍品"列表。当前直查仓储
     * （findBySessionId 走 idx_lot_session 索引）；SESSION_INDEX 缓存
     * 由 WarmupService 预热写入，供需要纯 id 列表的高频路径
     * （如 M3 落槌遍历）直接 LRANGE，免回源。
     *
     * <p>清单同样抹除短码：列表页是爬虫最爱的批量入口，
     * 逐件抹除与详情同一纪律。空场次返回空列表（正常分支，不抛异常）。
     */
    @GetMapping("/session/{sessionId}")
    public Result<List<Lot>> bySession(@PathVariable long sessionId) {
        List<Lot> lots = lotCacheService.listBySession(sessionId);
        lots.forEach(lot -> lot.setRandomCode(null));
        return Result.success(lots);
    }
}