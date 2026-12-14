package com.example.gavel.controller;

import com.example.gavel.common.Result;
import com.example.gavel.repository.UserRepository;
import com.example.gavel.scenario.RankEntry;
import com.example.gavel.scenario.RankService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 【文章 27-6】出价排行榜控制器：竞价页实时榜单的 HTTP 入口。
 *
 * <p>四问框架：
 * <ol>
 *   <li><b>解决什么问题</b>：把 RankService 的 ZSet 读端投影组装成
 *       前端可直接渲染的视图——补 username（DB 回查）、补 1 起名次、
 *       包 Result 统一外壳。榜单数据在 Redis（读 O(logN)），
 *       用户名在 MySQL（低频小表主键查），各取所长。</li>
 *   <li><b>不用会怎样</b>：前端拿裸 userId 展示"用户 1001 领先"——
 *       体验差；或把 username 冗余进 ZSet member——改名要重建
 *       整个榜单（派生数据与源数据耦合）。</li>
 *   <li><b>替代方案（只列同等或更优）</b>：Elasticsearch 在"搜索+
 *       多维聚合排行"上更优（见 RankService 类头选型论证）；
 *       用户名补全走 M1 用户缓存更优（高频回查省 DB 往返）——
 *       本平台榜单 TopN 规模小（≤10 次主键查），直查 DB 足够，
 *       注释留缓存升级接缝。</li>
 *   <li><b>利用 Redis 什么性质 / 适用边界</b>：ZREVRANGE 降序切片
 *       （skiplist O(logN+M)）一次拿 TopN 带分数；同分按 member
 *       字典序（确定性展示序，业务先后以流水 id 为准——M2 职责）。
 *       边界：本控制器★只读——BID_RANK/BID_HISTORY 写入归 M2，
 *       读端绝不推进分数（读写分工契约）。</li>
 * </ol>
 *
 * <p>★认证契约（leader 冻结）：本组端点放行认证——公开榜单
 * 无需登录即可看（拍卖围观是获客入口）。M4 认证拦截器落地时
 * 须把 /api/lots/** 的 GET 榜单路径加入放行清单（本控制器
 * 无任何认证注解，拦截器白名单是唯一闸门）。
 */
@RestController
@RequestMapping("/api/lots")
public class RankController {

    /** 默认榜单长度：竞价页"当前领先"区块通常展示前 10 名 */
    private static final int DEFAULT_LIMIT = 10;

    /** 排行榜读端：ZSet TopN/排名/分数/历史（绝不写入） */
    private final RankService rankService;

    /** 用户仓储：username 补全（主键查，Optional 空是正常分支） */
    private final UserRepository userRepository;

    /** 【文章 27-6】构造器注入：读端 + 回查仓储，final 不可变 */
    public RankController(RankService rankService, UserRepository userRepository) {
        this.rankService = rankService;
        this.userRepository = userRepository;
    }

    /**
     * 【文章 27-6】榜单契约端点：GET /api/lots/{lotId}/rank。
     * 响应：Result.success → code=200，data 数组元素
     * {userId, username, amount, rank}（冻结契约四字段）。
     * 组装逐行：top(lotId, limit) 拿降序 RankEntry 列表 →
     * 遍历序 i+1 即 1 起名次 → userRepository.findById 补
     * username，★用户不存在置 "unknown"（契约：榜单成员可能
     * 是被清理的测试用户/注销用户，缺名不炸榜单）→ BigDecimal
     * 金额直达视图（不经 double）。
     * limit 防御：≤0 时服务层返回空列表（正常分支不报错）。
     */
    @GetMapping("/{lotId}/rank")
    public Result<List<RankView>> rank(@PathVariable long lotId,
                                       @RequestParam(defaultValue = "10") int limit) {
        int effective = limit <= 0 ? DEFAULT_LIMIT : limit;
        List<RankEntry> entries = rankService.top(lotId, effective);
        List<RankView> views = new ArrayList<>();
        for (int i = 0; i < entries.size(); i++) {
            RankEntry entry = entries.get(i);
            String username = userRepository.findById(entry.getUserId())
                    .map(user -> user.getUsername())
                    .orElse("unknown"); // 契约：用户不存在置 unknown，注释留痕
            views.add(new RankView(entry.getUserId(), username, entry.getAmount(), i + 1));
        }
        return Result.success(views);
    }

    /**
     * 【文章 27-6】我的排名：GET /api/lots/{lotId}/rank/me?userId=。
     * ZREVRANK（0 起）+1 转人类名次；ZSCORE 取我的最高出价。
     * 未出价（不在榜）：onBoard=false、rank/amount 为 null——
     * Optional 空是正常分支，页面显示"未出价"而非报错。
     * userId 显式传参（演示口径）：生产从登录上下文取（M4 会话），
     * 防越权查他人出价——注释留接缝。
     */
    @GetMapping("/{lotId}/rank/me")
    public Result<Map<String, Object>> myRank(@PathVariable long lotId,
                                              @RequestParam long userId) {
        Map<String, Object> data = new LinkedHashMap<>();
        Long zeroBased = rankService.rankOf(lotId, userId).orElse(null);
        BigDecimal amount = rankService.scoreOf(lotId, userId).orElse(null);
        data.put("onBoard", zeroBased != null);
        data.put("rank", zeroBased == null ? null : zeroBased + 1);
        data.put("amount", amount);
        return Result.success(data);
    }

    /**
     * 【文章 27-6】上榜人数：GET /api/lots/{lotId}/rank/count。
     * ZCARD O(1)——"已有 N 人出价"徽标；无人出价返回 0。
     */
    @GetMapping("/{lotId}/rank/count")
    public Result<Long> bidderCount(@PathVariable long lotId) {
        return Result.success(rankService.bidderCount(lotId));
    }

    /**
     * 【文章 27-6】出价历史：GET /api/lots/{lotId}/rank/history。
     * BID_HISTORY List 整表（LRANGE 0 -1），成员是 M2 写入的
     * JSON 流水文本——本端点原样透传（解析归前端展示层，
     * 服务/控制器不掺业务反序列化，读端纯粹纪律）。
     */
    @GetMapping("/{lotId}/rank/history")
    public Result<List<String>> bidHistory(@PathVariable long lotId) {
        return Result.success(rankService.bidHistory(lotId));
    }
}