package com.example.gavel.util;

import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * 【文章 27-16】缓存操作封装：set/get/delete + 滑动 TTL 变体的统一入口。
 *
 * <p>四问框架：
 * <ul>
 *   <li><b>为什么用 Redis</b>：业务代码直接散用 RedisTemplate 会把
 *       "键怎么拼、TTL 给多少、序列化用哪个模板"散落各处。本封装把
 *       通用读写收敛为四个方法，配合 RedisCacheSwitchAspect 的 AOP 总开关，
 *       一处切换即可让全部封装路径降级——这是 renren 系脚手架
 *       "缓存开关 + 工具类"模式的生产化实现。</li>
 *   <li><b>利用 Redis 的什么性质</b>：① SET EX 原子写值+过期——
 *       不存在"写了值忘了设 TTL"的中间态（分两步 SET+EXPIRE 时进程崩溃
 *       会留下永不过期的键）；② EXPIRE 重置 TTL——滑动过期的基础，
 *       活跃键持续续命、冷键自然淘汰。</li>
 *   <li><b>怎么实现</b>：set 带 Duration 重载直达 opsForValue().set(key,value,ttl)；
 *       get 纯读；slidingGet 读后顺带 expire 刷新（活跃键永不过期，
 *       冷键到期清理——适合会话型/榜单型缓存）；delete 幂等删。
 *       AOP 开关切面拦截本类全部 public 方法：gavel.cache.enabled=false 时
 *       get 短路返回 null（调用方自然降级查库），set/delete 空操作。</li>
 *   <li><b>同等或更优替代</b>：Spring Cache 注解（CategoryService 模式）
 *       在"方法结果缓存"场景更省代码，但无法表达滑动 TTL 这类自定义策略；
 *       直接用 RedisTemplate 控制力同等但失去统一开关切点。
 *       静默降级风险必须讲透：开关关闭后系统"看起来正常"（功能不报错），
 *       但每个请求都打到 DB——洪峰下 DB 被打穿而无人察觉。
 *       生产必须配套命中率监控与开关变更告警，降级只能是应急手段，
 *       不能当常态运行（切面注释有完整论证）。</li>
 * </ul>
 *
 * <p>语法机制：@Component 注册 + 构造器注入 final 模板；
 * 本类方法全部经 Spring AOP 代理调用才受开关控制——同类自调用绕过代理
 * （所以 slidingGet 内部直接用模板 expire，不再调本类 get，避免语义嵌套）。
 */
@Component
public class RedisCacheUtil {

    /** 主力模板：JSON 值序列化（@class 指纹），与全平台对象缓存同一键空间 */
    private final RedisTemplate<String, Object> redisTemplate;

    /** 【文章 27-16】构造器注入：单依赖 final 不可变 */
    public RedisCacheUtil(RedisTemplate<String, Object> redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    /**
     * 【文章 27-16】写缓存（带 TTL）：SET key value EX ttl 一条命令原子完成。
     *
     * <p>为什么必须带 TTL：无过期键永久驻留，内存只增不减，
     * 且脏数据没有存活上界。TTL 是缓存一致性的最后防线——
     * 主动失效遗漏时，脏数据最多活一个 TTL 周期。
     * 语法点：Duration 类型安全，模板内部换算秒/毫秒，无单位混淆。
     */
    public void set(String key, Object value, Duration ttl) {
        redisTemplate.opsForValue().set(key, value, ttl);
    }

    /**
     * 【文章 27-16】读缓存：GET，键不存在返回 null。
     * 调用方必须把 null 当"未命中"处理（回源查库），绝不能当"值为空"——
     * 两者语义完全不同，混淆会把穿透当命中。
     */
    public Object get(String key) {
        return redisTemplate.opsForValue().get(key);
    }

    /**
     * 【文章 27-16】滑动 TTL 读：GET 顺带 EXPIRE 刷新——活跃键持续续命。
     *
     * <p>业务作用：会话型/榜单型缓存"越活跃越该留着"。固定 TTL 下
     * 热键也会到点消失引发回源；滑动 TTL 让每次访问重置倒计时，
     * 只有真正冷下来的键才过期清理。
     *
     * <p>边界讲透：① 键不存在时 expire 返回 false，不产生副作用；
     * ② 滑动 TTL 不能让键永生——值本身陈旧仍需业务失效，
     * 它只解决"冷键清理"，不解决"一致性"；③ 读+续期是两条命令，
     * 非原子——并发下 TTL 可能被别的读再刷新，语义上无害（都是续命）。
     */
    public Object slidingGet(String key, Duration ttl) {
        Object value = redisTemplate.opsForValue().get(key);
        if (value != null) {
            redisTemplate.expire(key, ttl);
        }
        return value;
    }

    /**
     * 【文章 27-16】删缓存：DEL 幂等——键不存在返回 false 也正常。
     * 写路径"先更库再删缓存"的删除半步可复用本方法（经开关统一管控）。
     */
    public boolean delete(String key) {
        return Boolean.TRUE.equals(redisTemplate.delete(key));
    }
}