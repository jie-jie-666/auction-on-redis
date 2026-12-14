package com.example.gavel.settlement;

import com.example.gavel.auth.UserContext;
import com.example.gavel.common.BusinessException;
import com.example.gavel.common.RedisKeyConstants;
import com.example.gavel.common.RedisScripts;
import com.example.gavel.common.TtlConstants;
import com.example.gavel.entity.DealOrder;
import com.example.gavel.entity.GavelUser;
import com.example.gavel.entity.Lot;
import com.example.gavel.repository.DealOrderRepository;
import com.example.gavel.repository.LotRepository;
import com.example.gavel.repository.UserRepository;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

/**
 * 【文章 27-16】结算服务：结算页异步编排组装 + 一次性令牌支付闭环。
 *
 * <p>【四问·是什么】落槌之后、付款之前的两个动作的服务端实现：
 * ①confirmSettlement——竞得人打开结算页，并行查订单/拍品/买家三源数据
 * 组装 SettlementVO，同时签发一次性支付令牌（ORDER_TOKEN，TTL 30 分钟）；
 * ②payOrder——提交支付，以 COMPARE_AND_DEL 原子脚本"校验即消费"令牌，
 * 过状态门禁后把订单 UNPAID→PAID，重复请求幂等返回。
 * ★本服务不创建订单：落槌建单归 M3（延时队列/Stream 编排），
 * 这里只消费已存在的订单——模块边界冻结，越界建单会产生双写冲突。
 *
 * <p>【四问·为什么需要它】结算页要展示订单+拍品+买家三块数据，
 * 串行查库三次延迟叠加（每次几毫秒到几十毫秒）；三源互不依赖的部分
 * 并行查，总延迟≈最慢一路。支付则是资金敏感写操作：没有防重令牌，
 * 网络重试/双击会重复推进状态；没有幂等语义，重复请求要么报错吓到用户、
 * 要么静默重复记账。利用的 Redis 性质：<b>原子令牌消费</b>（Lua 脚本
 * 比较+删除不可分割，校验即消费防重放）、<b>TTL 过期</b>（令牌 30 分钟
 * 未用自动作废，无需清理任务）、<b>内存速度</b>（令牌校验不打数据库）。
 *
 * <p>【四问·替代方案】只列同等或更优：
 * <ol>
 *   <li><b>同步串行查库</b>（同等正确性）：三次 findById 顺序执行，
 *       代码更简单、无线程上下文陷阱；代价是延迟叠加。本页数据量小，
 *       串行也完全可用——并行编排的价值在演示 CompletableFuture 组合子
 *       与跨线程上下文传递这两个生产必修课题，延迟收益是附带品。</li>
 *   <li><b>数据库条件更新 CAS + 唯一约束</b>（支付幂等的更优替代，必须讲清）：
 *       UPDATE deal_order SET status='PAID' WHERE id=? AND status='UNPAID'，
 *       影响行数 1=本次支付成功、0=已被并发处理——状态判定与推进在
 *       数据库一条语句内原子完成，不存在"读-比-写"竞态窗口，且正确性
 *       持久（重启不丢）；配合支付流水表 UNIQUE(orderId) 可做到严格一次。
 *       本平台冻结仓储的 updateStatus 是无条件单列更新（签名不可改），
 *       故用"令牌原子消费 + 状态门禁 + 行数检查"三层组合逼近同等语义，
 *       残余窗口如实注释在 payOrder 内——生产演进应换条件更新。</li>
 *   <li><b>Redisson 分布式锁包住支付</b>（同等）：LOCK+"order:"+orderId
 *       互斥后读-比-写，窗口被锁消除；代价是每次支付多两次 Redis 往返
 *       且锁本身有过期/续期边界。令牌方案把"防重"前移到凭证层，
 *       无锁路径更短，两者都正确。</li>
 * </ol>
 *
 * <p>【四问·边界与代价】
 * <ol>
 *   <li><b>跨线程上下文不共享（本服务最重要的纪律）</b>：UserContext 是
 *       ThreadLocal，RequestContextHolder 也是 ThreadLocal——supplyAsync
 *       把任务丢进 gavelAsyncExecutor 的池线程后，那些线程的副本是空的。
 *       必须在请求线程上先取出 userId，以 effectively-final 局部变量被
 *       lambda 捕获显式带进异步任务。InheritableThreadLocal 救不了：
 *       它只在"父线程创建子线程"瞬间复制，池线程预先创建反复复用，
 *       提交任务时没有创建动作，值传不过去还会串到上一个任务的用户。</li>
 *   <li>令牌键含 userId 命名空间（ORDER_TOKEN+userId+":"+token）：
 *       即便令牌串泄露，他人也无法消费——键里的 userId 是操作者自己的，
 *       拼出来的键不存在，脚本返回 0 拒绝。消费失败不区分"过期/已用/伪造"
 *       （统一 409），不给攻击者探测信息。</li>
 *   <li>令牌在归属校验之前消费：校验失败令牌也已作废（防拿他人订单
 *       反复试探重放），用户刷新结算页即得新令牌——体验损失一次刷新，
 *       换来凭证不可探测。这是"校验即消费"的固有代价，如实接受。</li>
 *   <li>exceptionally 归一化只包 BusinessException 之外的意外异常；
 *       业务异常（404/403）原样穿过，GlobalExceptionHandler 才能回
 *       用户可读的原始码值——包一层 RuntimeException 会丢码变 500。</li>
 * </ol>
 *
 * <p>语法机制（CompletableFuture 组合子逐个讲）：
 * <ul>
 *   <li>supplyAsync(supplier, executor)：有返回值异步任务，指定业务池
 *       （不传 executor 则用 ForkJoinPool.commonPool，全 JVM 共享，
 *       阻塞 IO 会拖慢所有并行流——AsyncConfig 类头已讲）。</li>
 *   <li>thenApplyAsync(fn, executor)：依赖前序结果的异步扇出——
 *       lotFuture 必须等 orderFuture 给出 lotId 才能查拍品，
 *       依赖关系由组合子表达而非手动 get 阻塞。</li>
 *   <li>allOf(futures...)：全部完成才完成的汇聚future（返回 Void，
 *       取值仍从各自 future join）；任一失败则 allOf 以该异常完成。</li>
 *   <li>exceptionally(fn)：异常分支回调，正常完成时不执行；
 *       回调里抛出的异常会成为结果 future 的失败原因。</li>
 *   <li>join()：阻塞取结果，失败抛 CompletionException（包装原因）；
 *       与 get() 的区别是不抛受检 InterruptedException/ExecutionException，
 *       编排代码更干净。解包 getCause 才能拿到原始 BusinessException。</li>
 * </ul>
 */
@Service
public class SettlementService {

    /** 订单状态常量：与 schema.sql DEFAULT 'UNPAID' 及 M3 关单语义对齐（VARCHAR 存枚举名） */
    private static final String STATUS_UNPAID = "UNPAID";
    private static final String STATUS_PAID = "PAID";
    private static final String STATUS_CLOSED = "CLOSED";

    /** 订单仓储：findById 查单 / updateStatus 推进状态（冻结签名，int 返回必查） */
    private final DealOrderRepository dealOrderRepository;

    /** 拍品仓储：结算页展示拍品标题/描述（randomCode 严禁出网，VO 白名单没有它） */
    private final LotRepository lotRepository;

    /** 账号仓储：并行查买家昵称（令牌里的 userId 可能已失效，Optional 空是正常分支） */
    private final UserRepository userRepository;

    /** 字符串模板：令牌 SET/脚本执行——令牌值是纯字符串，无需 JSON 序列化器 */
    private final StringRedisTemplate stringRedisTemplate;

    /** 业务异步池：Bean 名 gavelAsyncExecutor（AsyncConfig 装配），@Qualifier 消歧 */
    private final ThreadPoolTaskExecutor gavelAsyncExecutor;

    /**
     * 【文章 27-16】构造器注入五依赖：final 不可变，单构造器自动装配。
     * 两个 @Qualifier 各消一类歧义：stringRedisTemplate 对 redisTemplate
     * （双模板共存冻结契约），gavelAsyncExecutor 对 Boot 自动装配的
     * applicationTaskExecutor（容器里 Executor 类型 Bean 不止一个）。
     */
    public SettlementService(DealOrderRepository dealOrderRepository,
                             LotRepository lotRepository,
                             UserRepository userRepository,
                             @Qualifier("stringRedisTemplate") StringRedisTemplate stringRedisTemplate,
                             @Qualifier("gavelAsyncExecutor") ThreadPoolTaskExecutor gavelAsyncExecutor) {
        this.dealOrderRepository = dealOrderRepository;
        this.lotRepository = lotRepository;
        this.userRepository = userRepository;
        this.stringRedisTemplate = stringRedisTemplate;
        this.gavelAsyncExecutor = gavelAsyncExecutor;
    }

    /**
     * 【文章 27-16】结算页组装：三源并行查询 → 归属校验 → 签发支付令牌 → VO。
     *
     * <p>业务作用：GET /api/settlement/confirm/{orderId} 的实现。
     * 竞得人落槌后打开结算页，一次拿到订单/拍品/买家全部展示数据
     * 与一次性支付令牌。★只读订单不创建订单（建单归 M3）。
     *
     * <p>编排结构（依赖图决定组合子）：
     * <pre>
     * orderFuture  = supplyAsync(查订单)          ── 无依赖，立即并行
     * buyerFuture  = supplyAsync(查买家)          ── 无依赖，立即并行
     * lotFuture    = orderFuture.thenApplyAsync(查拍品) ── 依赖 order.lotId
     * allOf(三者).exceptionally(归一化).join()     ── 汇聚 + 异常收口
     * </pre>
     * 订单与买家互不依赖故 supplyAsync 并行；拍品必须等订单给出 lotId，
     * 用 thenApplyAsync 表达依赖——若把查拍品也写成独立 supplyAsync，
     * 就得先 join 订单（阻塞请求线程），并行度反而丢失。
     *
     * <p>跨线程上下文（关键纪律）：UserContext.get() 必须在请求线程上
     * 先调用，userId 存进 effectively-final 局部变量后被 lambda 捕获。
     * 异步线程里调 UserContext.get() 只会拿到 null（ThreadLocal 不跨线程，
     * RequestContextHolder 同理）——把取上下文写进 supplyAsync 内部是
     * 本类最容易犯的错，测试以 401 分支实证门禁在请求线程生效。
     *
     * <p>令牌签发：UUID.randomUUID（SecureRandom 强随机不可猜）；
     * 键=ORDER_TOKEN+userId+":"+token（userId 命名空间隔离，见类头边界），
     * 值=token 本身（COMPARE_AND_DEL 以它为 ARGV 比对）；
     * SET 带 TTL 一条命令原子完成"写值+设过期"（不存在写了值没设 TTL
     * 的中间态），30 分钟覆盖"打开结算页→确认支付"的正常决策时长。
     *
     * <p>语法点：归属校验用 Long.equals 而非 ==——包装类型 == 比较引用，
     * 超出 [-128,127] 缓存范围的 id 即便数值相等也判不等（经典陷阱）。
     * orElseThrow 把仓储 Optional 空值翻译成业务异常（404），
     * 与"空是正常分支"的冻结仓储契约衔接。
     */
    public SettlementVO confirmSettlement(long orderId) {
        GavelUser current = UserContext.get();
        if (current == null) {
            throw new BusinessException(401, "未登录或令牌缺失");
        }
        // ★请求线程上捕获身份：effectively-final 局部变量被下方 lambda 捕获带进池线程
        final long userId = current.getId();

        CompletableFuture<DealOrder> orderFuture = CompletableFuture.supplyAsync(
                () -> dealOrderRepository.findById(orderId)
                        .orElseThrow(() -> new BusinessException(404, "订单不存在")),
                gavelAsyncExecutor);
        CompletableFuture<GavelUser> buyerFuture = CompletableFuture.supplyAsync(
                () -> userRepository.findById(userId)
                        .orElseThrow(() -> new BusinessException(404, "买家账号不存在")),
                gavelAsyncExecutor);
        // 拍品查询依赖订单结果：thenApplyAsync 扇出，不阻塞请求线程等订单
        CompletableFuture<Lot> lotFuture = orderFuture.thenApplyAsync(
                order -> lotRepository.findById(order.getLotId())
                        .orElseThrow(() -> new BusinessException(404, "拍品不存在")),
                gavelAsyncExecutor);

        try {
            CompletableFuture.allOf(orderFuture, buyerFuture, lotFuture)
                    .exceptionally(ex -> {
                        // 归一化：业务异常原样重抛（保码值），意外异常统一 500 文案
                        throw asBusinessException(ex);
                    })
                    .join();
        } catch (CompletionException ex) {
            // join 失败抛 CompletionException 包装原因；解包还原业务码值
            throw asBusinessException(ex);
        }

        // 汇聚完成后各 future join 立即返回（不再阻塞）
        DealOrder order = orderFuture.join();
        GavelUser buyer = buyerFuture.join();
        Lot lot = lotFuture.join();

        // 归属校验：只能结算本人订单（Long.equals 数值比较，== 是引用比较陷阱）
        if (!order.getUserId().equals(userId)) {
            throw new BusinessException(403, "无权操作他人订单");
        }

        String orderToken = UUID.randomUUID().toString();
        String tokenKey = RedisKeyConstants.ORDER_TOKEN + userId + ":" + orderToken;
        // SET key value EX：写值+设 TTL 一条命令原子完成；值=token 本身供脚本比对
        stringRedisTemplate.opsForValue().set(tokenKey, orderToken, TtlConstants.ORDER_TOKEN);

        SettlementVO vo = new SettlementVO();
        vo.setOrderId(order.getId());
        vo.setOrderNo(order.getOrderNo());
        vo.setLotId(lot.getId());
        vo.setLotTitle(lot.getTitle());
        vo.setLotDescription(lot.getDescription());
        vo.setAmount(order.getAmount());
        vo.setStatus(order.getStatus());
        vo.setPayDeadline(order.getPayDeadline());
        vo.setBuyerId(buyer.getId());
        vo.setBuyerNickname(buyer.getNickname());
        vo.setOrderToken(orderToken);
        // randomCode 刻意不进 VO：防遍历短码只作 URL 标识与出价凭证（冻结契约）
        return vo;
    }

    /**
     * 【文章 27-16】支付：令牌校验即消费 → 查单 → 归属 → 状态门禁 → 推进 PAID。
     *
     * <p>业务作用：POST /api/settlement/pay 的实现。资金敏感写操作，
     * 四层防线顺序执行：
     * ①COMPARE_AND_DEL 原子消费令牌（返回 0=过期/已用/伪造，统一 409）；
     * ②订单存在性（404）与归属（403）；
     * ③状态门禁：PAID→幂等返回 alreadyProcessed=true；CLOSED→409 拒绝；
     * ④UNPAID→updateStatus("PAID")，影响行数 0→幂等返回，1→支付成功。
     *
     * <p>为什么令牌消费放第一层（校验即消费，防重放核心）：
     * Lua 脚本内 GET 比对+DEL 不可分割（Redis 单线程执行脚本期间不插队），
     * 同一令牌并发双提交只有一个返回 1。若只 GET 校验存在性不删
     * （反例 TokenCheckOnlyDemo 有测试实证），TTL 窗口内可重放任意多次；
     * 若先 GET 后 DEL 两步走，两请求可同时通过 GET 校验双双推进——
     * 竞态窗口与 M2 锁释放"删掉别人的锁"是同构缺陷。
     * 消费在归属校验之前：失败也作废令牌，防拿他人订单反复试探（类头边界）。
     *
     * <p>幂等语义（重复请求与执行一次效果相同）：
     * 同一令牌重放→第①层 409（令牌已消费，这是"拒绝"不是"幂等成功"——
     * 凭证层防重放语义）；换新令牌对已 PAID 订单再付→第③层幂等成功返回
     * alreadyProcessed=true（用户刷新结算页后重复点击的正常路径）。
     * 两条路径语义不同，测试分别实证。
     *
     * <p>残余竞态窗口（如实注释，冻结仓储的边界）：updateStatus 是无条件
     * 单列更新，"findById 读状态→比对 UNPAID→updateStatus"三步之间，
     * 并发请求可能同时读到 UNPAID 双双更新——令牌层已把同一凭证的并发
     * 堵死，但两个不同令牌（用户开了两个结算页）仍有窗口。更优替代是
     * 数据库条件更新 CAS（WHERE status='UNPAID'，行数判定原子推进）
     * 或支付流水唯一约束（类头替代方案第 2 条）；冻结签名不可改，
     * 此处行数 0 按"订单已被并发处理/删除"幂等返回，不报错。
     *
     * <p>语法机制：stringRedisTemplate.execute(script, List.of(key), argv...)
     * 首次 EVAL 之后自动 EVALSHA（脚本 SHA 服务端缓存）；返回 Long
     * 可能为 null（连接异常等），null 与 0 同判拒绝——防御式读取。
     * List.of 不可变列表传 KEYS：键必须走 KEYS 而非拼进脚本文本
     * （Redis Cluster 靠 KEYS 路由槽位，RedisScripts 类头已讲）。
     */
    public PayResult payOrder(long orderId, String orderToken) {
        GavelUser current = UserContext.get();
        if (current == null) {
            throw new BusinessException(401, "未登录或令牌缺失");
        }
        long userId = current.getId();
        if (orderToken == null || orderToken.isBlank()) {
            throw new BusinessException(400, "支付令牌不能为空");
        }

        // ①校验即消费：值匹配→删键返回 1；不匹配/不存在→返回 0（原子，无竞态窗口）
        String tokenKey = RedisKeyConstants.ORDER_TOKEN + userId + ":" + orderToken;
        Long consumed = stringRedisTemplate.execute(
                RedisScripts.COMPARE_AND_DEL_SCRIPT, List.of(tokenKey), orderToken);
        if (consumed == null || consumed == 0L) {
            throw new BusinessException(409, "支付令牌无效或已使用，请刷新结算页");
        }

        // ②存在性与归属（令牌已消费，失败也不留可重放的活凭证）
        DealOrder order = dealOrderRepository.findById(orderId)
                .orElseThrow(() -> new BusinessException(404, "订单不存在"));
        if (!order.getUserId().equals(userId)) {
            throw new BusinessException(403, "无权操作他人订单");
        }

        // ③状态门禁：PAID 幂等成功 / CLOSED 拒绝 / UNPAID 放行推进
        if (STATUS_PAID.equals(order.getStatus())) {
            return new PayResult(orderId, STATUS_PAID, true, "订单已支付，无需重复操作");
        }
        if (STATUS_CLOSED.equals(order.getStatus())) {
            throw new BusinessException(409, "订单已关闭，无法支付");
        }
        if (!STATUS_UNPAID.equals(order.getStatus())) {
            // 防御分支：状态机之外的未知值（脏数据/未来新增状态）一律拒绝，绝不盲目推进
            throw new BusinessException(409, "订单状态异常，无法支付");
        }

        // ④推进状态：冻结仓储无条件更新，影响行数必查（0=窗口内已被并发处理/删除）
        int rows = dealOrderRepository.updateStatus(orderId, STATUS_PAID);
        if (rows == 0) {
            return new PayResult(orderId, STATUS_PAID, true, "订单已处理，请勿重复支付");
        }
        return new PayResult(orderId, STATUS_PAID, false, "支付成功");
    }

    /**
     * 【文章 27-16】异常归一化：解包 CompletionException，业务异常保码值原样返回，
     * 意外异常统一包 500 文案（内部细节只进日志不出接口，与全局兜底同一纪律）。
     *
     * <p>语法机制：allOf 失败时 exceptionally 收到的 ex 是 CompletionException
     * 包装原始原因；join 失败抛的也是 CompletionException。getCause 可能为 null
     * （直接以 CompletionException 完成的罕见路径），判空防 NPE。
     * instanceof 模式匹配（Java 16+）判断同时绑定，省一次强转。
     * 返回而非抛出的设计：调用方 throw asBusinessException(ex) 一处收口，
     * 编译器也能识别"此后不可达"（方法声明返回 RuntimeException 子类）。
     */
    private BusinessException asBusinessException(Throwable ex) {
        Throwable cause = (ex instanceof CompletionException && ex.getCause() != null)
                ? ex.getCause() : ex;
        if (cause instanceof BusinessException business) {
            return business;
        }
        return new BusinessException(500, "结算信息加载失败，请稍后重试");
    }
}