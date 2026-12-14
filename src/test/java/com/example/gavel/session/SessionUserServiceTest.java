package com.example.gavel.session;

import com.example.gavel.common.RedisKeyConstants;
import com.example.gavel.support.AbstractEmbeddedRedisTest;
import com.example.gavel.support.TestKeyCleanup;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 【文章 27-16】【复杂】SessionUserService 镜像测试：会话轨 Cookie/Hash 三键/固定防护实证。
 *
 * <p>验证什么：①登录响应 Set-Cookie 契约（GAVELSESSION/HttpOnly/
 * SameSite=Lax）；②Redis Hash 会话结构——sessions:{id} 的 field 清单
 * （creationTime/lastAccessedTime/maxInactiveInterval=1800（Spring Session
 * 3.x field 名，2.x 旧版叫 maxInactiveIntervalInSeconds）/
 * sessionAttr:loginUser），loginUser 值 JSON 带 @class 且无 BCrypt 摘要；
 * ③expires:{id} 哨兵键 TTL≈30 分钟；④expirations:{分钟桶} Set 含
 * 本会话的 expires 键名成员；⑤me 往返/未登录 401 且不产生会话；
 * ⑥二次登录必换会话 id（会话固定攻击防护），旧会话逻辑销毁
 * （★3.5.7：哨兵 DEL + 本体 maxInactiveInterval 置 0/300s TTL 兜底，非立即物理 DEL）；
 * ⑦logout 闭环（哨兵 DEL/本体逻辑销毁/成员迁出过期桶），旧 Cookie 即未登录；幂等。
 *
 * <p>清理纪律：会话键走冻结命名空间 gavel:session:*（TestKeyCleanup
 * 扫不到）——自追踪会话 id 列表，@AfterAll 显式删本体+哨兵，
 * SCAN 分钟桶 SREM 含本 id 的成员（成员经 JSON 序列化带双引号，
 * 剥引号后 endsWith 匹配，不硬编码前缀，跨版本稳健）。多数测试末尾已 logout
 * （框架逻辑销毁+物理兜底），@AfterAll 是兜底防线。SCAN 用 Cursor（严禁 KEYS）。
 *
 * <p>语法机制：Cookie 值是会话 id 的 Base64（DefaultCookieSerializer
 * 默认 useBase64Encoding），解码得原始 id 才能拼 Redis 键。
 * MockHttpServletResponse.getCookie 取回 Cookie 对象；Set-Cookie 头
 * 原文断言 HttpOnly/SameSite 属性。分钟桶 SCAN 用 ScanOptions.match，
 * try-with-resources 关 Cursor（游标服务端资源）。
 *
 * <p>【复杂】复杂点：①跨版本语义修复类——★3.5.7 影子本体销毁语义
 * （字节码+实测校准：invalidate 同步 DEL 哨兵 + 本体 maxInactiveInterval
 * 置 0 逻辑销毁 + 300s TTL 物理兜底，非立即物理 DEL），断言「旧键
 * 物理消失」是旧版本行为，本版本断言逻辑销毁证据；②codec 陷阱——
 * 分钟桶成员经 JSON 序列化带双引号，直接 endsWith 因尾部引号恒 false，
 * 剥引号后匹配（SREM 则必须传原始带引号成员按字节精确删）；③冻结
 * 命名空间 gavel:session:* 的自追踪清场（本体+哨兵显式删、SCAN 桶
 * SREM 追踪成员）。读者需注意：既有根因注释（field 名/桶键层级/影子
 * 本体）均为实测校准结论，升级 Spring Session 版本时须重新校准而非
 * 直接改断言碰绿。
 *
 * <p>═══ 测试三层说明 ═══
 * <ul>
 *   <li><b>①测什么</b>：会话轨全契约——Cookie 三属性（GAVELSESSION/
 *       HttpOnly/SameSite=Lax）、Hash 三键结构（本体 field 清单/哨兵
 *       TTL≈30min/分钟桶成员）、me 往返与未登录 401 不建会话、二次
 *       登录必换 id（会话固定攻击防护）、logout 三键闭环且幂等。</li>
 *   <li><b>②怎么测</b>：@AutoConfigureMockMvc 叠加继承基类（完整容器+
 *       真实内嵌 Redis，timeout=30s 基类继承）；Cookie 值 Base64 解码
 *       得原始 id 拼 Redis 键；字符串模板直查 Hash field/哨兵 TTL 窗口
 *       (1700,1800]/桶成员剥引号 endsWith；自追踪 TRACKED_SESSION_IDS，
 *       @AfterAll 显式删本体+哨兵、SCAN 桶 SREM 追踪成员（严禁 KEYS）。</li>
 *   <li><b>③为什么可以这样测</b>：TTL 窗口上界钉死契约下界容忍执行
 *       耗时（合法宽容非掩盖）；会话键走冻结命名空间不带测试前缀，
 *       自追踪+显式删是唯一零残留途径，多数测试末尾已 logout（框架
 *       逻辑销毁+物理兜底），@AfterAll 是兜底防线；桶成员匹配不硬编码
 *       前缀而用 endsWith（跨序列化器/跨版本稳健）；3.5.7 语义断言以
 *       字节码+实测为据——真实版本行为差异修断言口径而非碰绿，逻辑
 *       销毁证据（置 0+旧 Cookie 立即 401）与物理 DEL 同样钉死撤销闭环。</li>
 * </ul>
 */
@AutoConfigureMockMvc
class SessionUserServiceTest extends AbstractEmbeddedRedisTest {

    private static final TestKeyCleanup CLEANUP = new TestKeyCleanup();

    /** 自追踪会话 id：冻结命名空间键显式删（类头清理纪律） */
    private static final List<String> TRACKED_SESSION_IDS = new ArrayList<>();

    /** @AfterAll 静态清理的模板桥接（构造器赋值） */
    private static StringRedisTemplate cleanupTemplate;

    /** 会话键前缀：namespace + ":sessions:"（Spring Session 固定键形） */
    private static final String SESSION_KEY_PREFIX = RedisKeyConstants.SESSION_NAMESPACE + ":sessions:";

    private final MockMvc mockMvc;
    private final StringRedisTemplate stringRedisTemplate;

    /** 【文章 27-16】构造器注入：@Autowired 显式标注，@Qualifier 消歧字符串模板 */
    @Autowired
    SessionUserServiceTest(MockMvc mockMvc,
                           @Qualifier("stringRedisTemplate") StringRedisTemplate stringRedisTemplate) {
        this.mockMvc = mockMvc;
        this.stringRedisTemplate = stringRedisTemplate;
        cleanupTemplate = stringRedisTemplate;
    }

    /**
     * 【文章 27-16】登录全结构：Cookie 三属性 + Hash field 清单 + 哨兵 TTL + 分钟桶成员。
     *
     * <p>业务作用：SessionConfig 装配的每一项定制都在这里落到可观察的
     * Redis 证据——GAVELSESSION 名/HttpOnly/SameSite=Lax 防 XSS 窃取与
     * CSRF；1800 秒不活动过期；loginUser 脱敏 JSON。三键协作结构
     * （本体 Hash/哨兵 TTL/分钟桶 Set）逐一断言。
     */
    @Test
    void loginWritesCookieContractAndThreeKeyStructure() throws Exception {
        MvcResult result = doLogin("bidder_a");
        String sessionId = decodeSessionId(result.getResponse().getCookie("GAVELSESSION"));

        // Cookie 契约：名字 + HttpOnly + SameSite=Lax（Set-Cookie 头原文）
        String setCookie = result.getResponse().getHeader("Set-Cookie");
        assertThat(setCookie).contains("GAVELSESSION=").contains("HttpOnly").contains("SameSite=Lax");

        // ①会话本体 Hash：field 清单 + loginUser 脱敏 JSON + 1800 秒
        // （maxInactiveInterval 是 Spring Session 3.x 的 field 名，实测校准）
        String sessionKey = SESSION_KEY_PREFIX + sessionId;
        assertThat(stringRedisTemplate.hasKey(sessionKey)).isTrue();
        Set<Object> fields = stringRedisTemplate.opsForHash().keys(sessionKey);
        assertThat(fields).contains(
                "creationTime", "lastAccessedTime",
                "maxInactiveInterval", "sessionAttr:loginUser");
        assertThat(stringRedisTemplate.opsForHash().get(sessionKey, "maxInactiveInterval"))
                .isEqualTo("1800");
        String loginUserJson = (String) stringRedisTemplate.opsForHash().get(sessionKey, "sessionAttr:loginUser");
        assertThat(loginUserJson)
                .contains("@class")
                .contains("com.example.gavel.entity.GavelUser")
                .contains("bidder_a")
                .doesNotContain("$2a$");

        // ②expires 哨兵键：存在 + TTL≈30 分钟（Hash 本体不设 TTL，过期语义在哨兵）
        String expiresKey = SESSION_KEY_PREFIX + "expires:" + sessionId;
        assertThat(stringRedisTemplate.hasKey(expiresKey)).isTrue();
        Long ttl = stringRedisTemplate.getExpire(expiresKey, TimeUnit.SECONDS);
        assertThat(ttl).isNotNull().isGreaterThan(1700L).isLessThanOrEqualTo(1800L);

        // ③分钟桶 Set：成员含本会话 expires 键名（成员经 JSON 序列化带双引号，
        // 剥引号后 endsWith 匹配——3.5.7 实测校准）
        assertThat(bucketContainsSession(sessionId)).isTrue();

        // 收尾 logout：框架逻辑销毁+物理兜底（清理纪律，@AfterAll 仍兜底）
        mockMvc.perform(post("/api/auth/session/logout").cookie(result.getResponse().getCookie("GAVELSESSION")))
                .andExpect(jsonPath("$.code").value(200));
    }

    /**
     * 【文章 27-16】me 往返：Cookie 携带会话 id，读回 loginUser 脱敏用户。
     */
    @Test
    void meRoundTripWithCookie() throws Exception {
        MvcResult login = doLogin("bidder_b");
        Cookie cookie = login.getResponse().getCookie("GAVELSESSION");

        mockMvc.perform(get("/api/auth/session/me").cookie(cookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.username").value("bidder_b"))
                .andExpect(jsonPath("$.data.nickname").value("竞买人乙"))
                .andExpect(jsonPath("$.data.passwordHash").doesNotExist());

        mockMvc.perform(post("/api/auth/session/logout").cookie(cookie))
                .andExpect(jsonPath("$.code").value(200));
    }

    /**
     * 【文章 27-16】未登录 me：401 且不产生会话（getSession(false) 不建空会话）。
     *
     * <p>业务作用：未登录访客不应产生会话键（省键空间）——
     * 响应无 Set-Cookie 即未创建会话的出网证据。
     */
    @Test
    void meWithoutSessionRejectedAndNoSessionCreated() throws Exception {
        MvcResult result = mockMvc.perform(get("/api/auth/session/me"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(401))
                .andExpect(jsonPath("$.message").value("会话未登录"))
                .andReturn();
        assertThat(result.getResponse().getCookie("GAVELSESSION")).isNull();
    }

    /**
     * 【文章 27-16】会话固定攻击防护：二次登录必换 id，旧会话键销毁。
     *
     * <p>业务作用：攻击者预置的会话 id 在受害者登录后作废——
     * invalidate 旧会话 + getSession(true) 新 id。断言：新旧 id 不同、
     * 旧会话逻辑销毁（哨兵 DEL + 本体置 0 + 旧 Cookie 401）、
     * 新本体键存在且 loginUser 是新身份。
     */
    @Test
    void secondLoginRotatesSessionId() throws Exception {
        MvcResult first = doLogin("bidder_a");
        Cookie cookie1 = first.getResponse().getCookie("GAVELSESSION");
        String id1 = decodeSessionId(cookie1);

        MvcResult second = doLogin("bidder_c", cookie1);
        Cookie cookie2 = second.getResponse().getCookie("GAVELSESSION");
        String id2 = decodeSessionId(cookie2);

        assertThat(id2).isNotEqualTo(id1);
        // ★3.5.7 影子本体语义（字节码+实测校准）：invalidate 同步调 deleteById——
        // DEL 哨兵 + 本体 maxInactiveInterval 置 0（findById 立即 null，逻辑销毁），
        // 本体 Hash 不立即 DEL 而是给 300s TTL 物理兜底。断言"旧键物理消失"
        // 是旧版本行为；本版本断言逻辑销毁证据 + 旧 Cookie 立即未登录。
        assertThat(stringRedisTemplate.hasKey(SESSION_KEY_PREFIX + "expires:" + id1)).isFalse();
        assertThat(stringRedisTemplate.opsForHash().get(SESSION_KEY_PREFIX + id1, "maxInactiveInterval"))
                .isEqualTo("0");
        assertThat(stringRedisTemplate.getExpire(SESSION_KEY_PREFIX + id1, TimeUnit.SECONDS))
                .isLessThanOrEqualTo(300L);
        mockMvc.perform(get("/api/auth/session/me").cookie(cookie1))
                .andExpect(jsonPath("$.code").value(401));
        assertThat(stringRedisTemplate.hasKey(SESSION_KEY_PREFIX + id2)).isTrue();
        String json = (String) stringRedisTemplate.opsForHash()
                .get(SESSION_KEY_PREFIX + id2, "sessionAttr:loginUser");
        assertThat(json).contains("bidder_c");

        mockMvc.perform(post("/api/auth/session/logout").cookie(cookie2))
                .andExpect(jsonPath("$.code").value(200));
    }

    /**
     * 【文章 27-16】logout 闭环：哨兵 DEL/本体逻辑销毁/成员迁出过期桶，旧 Cookie 即未登录。
     *
     * <p>业务作用：invalidate 同步触发框架 deleteById（★3.5.7 实测语义）：
     * DEL expires 哨兵；本体 maxInactiveInterval 置 0（读路径立即判过期）
     * + 300s TTL 物理兜底；成员从过期桶 SREM 后迁入当前分钟清理桶
     * 待定时任务 touch。旧 Cookie 里的 id 查无会话，me 回 401——撤销闭环。
     */
    @Test
    void logoutClearsAllThreeKeys() throws Exception {
        MvcResult login = doLogin("bidder_a");
        Cookie cookie = login.getResponse().getCookie("GAVELSESSION");
        String sessionId = decodeSessionId(cookie);
        // logout 前：成员在"登录时刻+30min"的过期桶里，记录桶键供 logout 后对照
        String expirationBucket = findBucketContaining(sessionId);
        assertThat(expirationBucket).isNotNull();

        mockMvc.perform(post("/api/auth/session/logout").cookie(cookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));

        // 哨兵 DEL；本体逻辑销毁（maxInactiveInterval=0）+ 300s 物理兜底 TTL
        assertThat(stringRedisTemplate.hasKey(SESSION_KEY_PREFIX + "expires:" + sessionId)).isFalse();
        assertThat(stringRedisTemplate.opsForHash().get(SESSION_KEY_PREFIX + sessionId, "maxInactiveInterval"))
                .isEqualTo("0");
        assertThat(stringRedisTemplate.getExpire(SESSION_KEY_PREFIX + sessionId, TimeUnit.SECONDS))
                .isLessThanOrEqualTo(300L);
        // 成员已从原过期桶移除（迁入当前分钟清理桶，不再属于过期桶）
        assertThat(bucketHasMember(expirationBucket, sessionId)).isFalse();

        mockMvc.perform(get("/api/auth/session/me").cookie(cookie))
                .andExpect(jsonPath("$.code").value(401));
    }

    /**
     * 【文章 27-16】logout 幂等：无会话/重复退出都安静成功。
     */
    @Test
    void logoutIsIdempotent() throws Exception {
        mockMvc.perform(post("/api/auth/session/logout"))
                .andExpect(jsonPath("$.code").value(200));
        MvcResult login = doLogin("bidder_b");
        Cookie cookie = login.getResponse().getCookie("GAVELSESSION");
        mockMvc.perform(post("/api/auth/session/logout").cookie(cookie))
                .andExpect(jsonPath("$.code").value(200));
        mockMvc.perform(post("/api/auth/session/logout").cookie(cookie))
                .andExpect(jsonPath("$.code").value(200));
    }

    /**
     * 【文章 27-16】未知账号会话登录：404（仓储 Optional 空分支翻译）。
     */
    @Test
    void unknownUsernameRejected() throws Exception {
        mockMvc.perform(post("/api/auth/session/login").param("username", "ghost_unknown"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(404))
                .andExpect(jsonPath("$.message").value("账号不存在"));
    }

    /**
     * 【文章 27-16】登录辅助：perform + 断言 200 + 登记会话 id（清理纪律）。
     * 可变参数 cookies 支持"带旧会话二次登录"场景。
     */
    private MvcResult doLogin(String username, Cookie... cookies) throws Exception {
        MockHttpServletRequestBuilder builder = post("/api/auth/session/login").param("username", username);
        if (cookies.length > 0) {
            builder.cookie(cookies);
        }
        MvcResult result = mockMvc.perform(builder)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andReturn();
        Cookie cookie = result.getResponse().getCookie("GAVELSESSION");
        assertThat(cookie).isNotNull();
        TRACKED_SESSION_IDS.add(decodeSessionId(cookie));
        return result;
    }

    /** 【文章 27-16】Cookie 值 Base64 解码得原始会话 id（DefaultCookieSerializer 默认编码） */
    private static String decodeSessionId(Cookie cookie) {
        return new String(Base64.getDecoder().decode(cookie.getValue()), StandardCharsets.UTF_8);
    }

    /**
     * 【文章 27-16】分钟桶 SCAN：游标遍历 expirations:*（严禁 KEYS），
     * try-with-resources 关闭 Cursor 释放服务端游标。
     * ★桶键直接在 namespace 下（{namespace}:expirations:{分钟}），
     * 与本体/哨兵的 sessions: 前缀不同层——模式用
     * SESSION_NAMESPACE+":expirations:*"（实测校准：3.5.7 桶键无 sessions: 层）。
     */
    private List<String> expirationBuckets() {
        List<String> buckets = new ArrayList<>();
        ScanOptions options = ScanOptions.scanOptions()
                .match(RedisKeyConstants.SESSION_NAMESPACE + ":expirations:*").count(100).build();
        try (Cursor<String> cursor = stringRedisTemplate.scan(options)) {
            cursor.forEachRemaining(buckets::add);
        }
        return buckets;
    }

    /** 【文章 27-16】桶成员检查：任一桶含剥引号后 endsWith("expires:"+id) 的成员即真 */
    private boolean bucketContainsSession(String sessionId) {
        return findBucketContaining(sessionId) != null;
    }

    /** 【文章 27-16】定位含本会话成员的过期桶：返回桶键，无则 null（logout 前后对照用） */
    private String findBucketContaining(String sessionId) {
        for (String bucket : expirationBuckets()) {
            if (bucketHasMember(bucket, sessionId)) {
                return bucket;
            }
        }
        return null;
    }

    /** 【文章 27-16】指定桶是否含本会话成员（SMEMBERS 对不存在键回空集，天然 false） */
    private boolean bucketHasMember(String bucket, String sessionId) {
        Set<String> members = stringRedisTemplate.opsForSet().members(bucket);
        return members != null && members.stream()
                .anyMatch(m -> normalizeMember(m).endsWith("expires:" + sessionId));
    }

    /**
     * 【文章 27-16】成员剥一层双引号：桶成员是 String，经
     * springSessionDefaultRedisSerializer（JSON）写入——GenericJackson2JsonRedisSerializer
     * 把 String 序列化成带双引号的 JSON 字符串（"expires:{id}"），字符串模板
     * SMEMBERS 读回带引号，直接 endsWith 因尾部引号恒 false（3.5.7 实测踩坑）。
     * 剥引号后匹配，同时兼容无引号裸格式（跨序列化器稳健）。
     */
    private static String normalizeMember(String member) {
        if (member.length() >= 2 && member.startsWith("\"") && member.endsWith("\"")) {
            return member.substring(1, member.length() - 1);
        }
        return member;
    }

    /**
     * 【文章 27-16】类级清场：显式删本体+哨兵，SCAN 桶 SREM 含追踪 id 的成员，
     * CLEANUP 兜底测试前缀——共享内嵌实例零残留。
     */
    @AfterAll
    static void cleanupKeys() {
        for (String id : TRACKED_SESSION_IDS) {
            cleanupTemplate.delete(SESSION_KEY_PREFIX + id);
            cleanupTemplate.delete(SESSION_KEY_PREFIX + "expires:" + id);
        }
        ScanOptions options = ScanOptions.scanOptions()
                .match(RedisKeyConstants.SESSION_NAMESPACE + ":expirations:*").count(100).build();
        try (Cursor<String> cursor = cleanupTemplate.scan(options)) {
            while (cursor.hasNext()) {
                String bucket = cursor.next();
                Set<String> members = cleanupTemplate.opsForSet().members(bucket);
                if (members == null) {
                    continue;
                }
                for (String member : members) {
                    String raw = normalizeMember(member);
                    boolean tracked = TRACKED_SESSION_IDS.stream()
                            .anyMatch(id -> raw.endsWith("expires:" + id));
                    if (tracked) {
                        // SREM 传原始成员（带引号）——按字节精确匹配才能删掉
                        cleanupTemplate.opsForSet().remove(bucket, member);
                    }
                }
            }
        }
        TRACKED_SESSION_IDS.clear();
        CLEANUP.cleanup();
    }
}