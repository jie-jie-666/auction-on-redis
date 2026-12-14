package com.example.gavel.messaging;

import com.example.gavel.auction.HammerFallService;
import com.example.gavel.entity.DealOrder;
import com.example.gavel.repository.DealOrderRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.Optional;

/**
 * 【文章 27-8】延时任务分派器：双路线延时队列共用的消费终点。
 *
 * <p>四问框架（分派器本身是纯业务编排，Redis 性质体现在上游队列）：
 * <ol>
 *   <li><b>解决什么问题</b>：延时队列到点后"按任务类型做什么"——
 *       ORDER_CLOSE 关超时未付订单、SESSION_END 触发整场落槌。
 *       两条延时路线（ZSet 轮询 / Redisson RDelayedQueue）只负责
 *       "到点把消息交出来"，业务动作收敛到本分派器单点实现，
 *       换队列路线不换业务代码。</li>
 *   <li><b>不用会怎样</b>：每条路线各写一份关单/落槌逻辑——
 *       状态门禁、int 行数检查、日志口径迟早漂移，修一处漏一处。
 *       分派器收敛后，路线差异被隔离在"投递/到点"层。</li>
 *   <li><b>替代方案（只列同等或更优）</b>：RocketMQ/Kafka 的延时消息
 *       在持久可靠性上更优（引擎级承诺不丢 + 死信兜底）；本分派器
 *       与它们对接时只需把"消息体 JSON"换成 MQ 的 Message 解码，
 *       业务分支原样复用——这正是收敛分派层的价值。</li>
 *   <li><b>利用 Redis 什么性质 / 适用边界</b>：上游 ZSet 路线靠
 *       ZREM==1 抢占保证"一条任务只被一个实例处理"（单线程原子），
 *       但抢占后处理失败任务即丢——故业务动作必须幂等
 *       （关单先查状态、落槌先查拍品状态），配合兜底扫描
 *       （DealOrderRepository.findByStatusAndPayDeadlineBefore）双保险
 *       （预留能力，当前无驻留定时调用方）。
 *       边界：未知 type 不抛异常只告警——毒消息不能卡死队列，
 *       跳过并留日志供人工排查是生产纪律。</li>
 * </ol>
 *
 * <p>消息体契约（全字符串 JSON，与落槌产出的 ORDER_CLOSE 一致）：
 * <pre>
 * {"type":"ORDER_CLOSE","orderId":123,"orderNo":"GV1001"}
 * {"type":"SESSION_END","sessionId":1}
 * </pre>
 * orderId/sessionId 是 JSON 数值（long），type 是字符串枚举。
 */
@Component
public class DelayTaskDispatcher {

    /** 日志：消费轨迹是延时队列排查的第一现场，关键分支必留痕 */
    private static final Logger log = LoggerFactory.getLogger(DelayTaskDispatcher.class);

    /** 订单仓储：ORDER_CLOSE 的状态回查与单列更新 */
    private final DealOrderRepository dealOrderRepository;

    /** 落槌服务：SESSION_END 触发整场落槌（事务在落槌服务内声明） */
    private final HammerFallService hammerFallService;

    /** JSON 解析器：消息体是纯文本 JSON，无类型指纹，普通 ObjectMapper 即可 */
    private final ObjectMapper objectMapper = new ObjectMapper();

    /** 【文章 27-8】构造器注入：仓储 + 落槌服务一次给齐，final 不可变 */
    public DelayTaskDispatcher(DealOrderRepository dealOrderRepository,
                               HammerFallService hammerFallService) {
        this.dealOrderRepository = dealOrderRepository;
        this.hammerFallService = hammerFallService;
    }

    /**
     * 【文章 27-8】分派入口：解析 type → 路由业务动作。
     * 返回 true=业务动作执行成功；false=跳过（订单已支付/不存在、
     * 未知类型、解析失败）——调用方（队列路线）据此计数与告警。
     * 解析失败不抛异常：毒消息跳过留日志，队列继续流动。
     */
    public boolean dispatch(String payloadJson) {
        JsonNode node;
        try {
            node = objectMapper.readTree(payloadJson);
        } catch (Exception e) {
            log.warn("延时消息解析失败，跳过（毒消息不卡队列）：{}", payloadJson, e);
            return false;
        }
        String type = node.path("type").asText("");
        return switch (type) {
            case "ORDER_CLOSE" -> closeOrder(node.path("orderId").asLong(-1));
            case "SESSION_END" -> endSession(node.path("sessionId").asLong(-1));
            default -> {
                log.warn("未知延时任务类型 '{}'，跳过：{}", type, payloadJson);
                yield false;
            }
        };
    }

    /**
     * 【文章 27-8】ORDER_CLOSE：超时未付订单关闭。
     * 状态门禁：findById 回查，仍 UNPAID 才关——已 PAID 的订单
     * 绝不能被延时消息误关（支付与关单竞态，支付赢则消息空跑）。
     * 订单不存在（orderId 无效/已被清理）是正常分支，跳过不报错。
     * int 必查：updateStatus 返回影响行数，!=1 说明更新未生效
     * （并发删除等），告警留痕供对账——静默忽略等于状态机空转。
     */
    private boolean closeOrder(long orderId) {
        if (orderId < 0) {
            log.warn("ORDER_CLOSE 缺少有效 orderId，跳过");
            return false;
        }
        Optional<DealOrder> order = dealOrderRepository.findById(orderId);
        if (order.isEmpty()) {
            log.info("ORDER_CLOSE 订单 {} 不存在，跳过（可能已被清理）", orderId);
            return false;
        }
        if (!"UNPAID".equals(order.get().getStatus())) {
            log.info("ORDER_CLOSE 订单 {} 状态 {} 非 UNPAID，跳过（已支付/已关闭）",
                    orderId, order.get().getStatus());
            return false;
        }
        int rows = dealOrderRepository.updateStatus(orderId, "CLOSED");
        if (rows != 1) {
            log.warn("ORDER_CLOSE 订单 {} 关单影响行数 {} != 1，需人工对账", orderId, rows);
            return false;
        }
        log.info("ORDER_CLOSE 订单 {} 超时未支付，已关闭", orderId);
        return true;
    }

    /**
     * 【文章 27-8】SESSION_END：整场落槌。
     * 委托 HammerFallService.hammerFall(sessionId)——逐件拍品
     * "有出价建单、无出价流拍"，事务边界在落槌服务内。
     * 场次不存在等异常由落槌服务抛出，这里不吞：
     * 落槌失败必须暴露（队列侧告警 + 人工介入），静默跳过
     * 会让整场拍品卡在 BIDDING 状态。
     */
    private boolean endSession(long sessionId) {
        if (sessionId < 0) {
            log.warn("SESSION_END 缺少有效 sessionId，跳过");
            return false;
        }
        int dealt = hammerFallService.hammerFall(sessionId);
        log.info("SESSION_END 场次 {} 落槌完成，成交 {} 件", sessionId, dealt);
        return true;
    }
}