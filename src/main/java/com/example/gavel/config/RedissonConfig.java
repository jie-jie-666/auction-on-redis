package com.example.gavel.config;

import org.redisson.api.RedissonClient;
import org.redisson.spring.starter.RedissonAutoConfigurationCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 【文章 27-16】Redisson 装配策略：优先 starter 自动装配，本类只做微调。
 *
 * <p>业务作用：分布式锁（落槌互斥）、限流器（出价频率）、信号量（号牌发放）、
 * 倒计时门闩（场次开拍）、延时队列（订单超时关闭）等分布式对象都来自
 * {@link RedissonClient}。它是 M2/M3/M4 三个模块的公共依赖。
 *
 * <p>装配决策（实测记录）：redisson-spring-boot-starter 3.52.0 的
 * RedissonAutoConfigurationV2 会读取 spring.data.redis.*（host/port/password/database/timeout）
 * 自动构建 RedissonClient，无需手写 Config——地址密码天然外部化，
 * 切 external/prod profile 零代码改动。因此本类不重复造 Bean，
 * 只注册一个 RedissonAutoConfigurationCustomizer 做参数微调。
 *
 * <p>与 Lettuce 的分工：RedisConfig 显式声明了 LettuceConnectionFactory，
 * Redisson 自动装配中 @ConditionalOnMissingBean(RedisConnectionFactory.class)
 * 的 RedissonConnectionFactory 会退让——模板/会话走 Lettuce，
 * 分布式对象走 Redisson 自有连接（默认 RESP2——Config 构造器字节码实证，
 * 兼容 embedded 5.0.14 与云端 8.2.13）。
 * 若未来需要集群/哨兵，可在 yml 配 spring.redis.redisson.config 指向外部 JSON/YAML，
 * starter 会优先采用该文件，本类定制器仍然生效。
 *
 * <p>★服务器配置（任务23）——Redisson 分布式对象依赖的两个行为开关
 * （互引 deploy/redis-production.conf 与文章 27 ch18；锁/限流/队列命令本身
 * 开箱即用无需额外配置）：
 * <ul>
 *   <li><b>busy-reply-threshold（旧名 lua-time-limit，7.0 更名，旧名别名兼容）</b>：
 *       Redisson 的锁/解锁/限流器全由 Lua 脚本实现。阈值默认 5000ms 够用，
 *       无需显式配置（G2 可选）。语义：超阈不杀脚本（原子性契约，中断会留
 *       半写数据）——记日志＋普通命令一律报 BUSY，仅允许 SCRIPT KILL/
 *       FUNCTION KILL/SHUTDOWN NOSAVE（已写过的脚本仅 NOSAVE）；设 0/负值
 *       关闭阈值机制——死循环无法 kill 更危险，生产严禁。conf/CONFIG SET
 *       两态皆可。</li>
 *   <li><b>client-output-buffer-limit pubsub（可选 G4）</b>：默认 32mb 8mb 60——
 *       Redisson 锁等待者经 pub/sub 订阅解锁频道获通知（避免盲轮询），
 *       慢订阅者输出缓冲超限会被断开。本平台并发量下默认够用，订阅者多且
 *       消费慢时按需调。conf/CONFIG SET 两态皆可。</li>
 * </ul>
 */
@Configuration
public class RedissonConfig {

    /**
     * 【文章 27-16】Redisson 自动装配定制器：收敛线程与看门狗参数。
     *
     * <p>语法机制：RedissonAutoConfigurationCustomizer 是 starter 暴露的回调，
     * 自动装配在 Redisson.create(config) 之前逐一调用所有定制器 Bean，
     * 拿到的是已经按 spring.data.redis.* 填好连接坐标的 Config，只做增量修改。
     *
     * <p>参数作用：
     * <ul>
     *   <li>nettyThreads=8：Redisson 底层 Netty 的 IO 线程数，默认 32 对本平台
     *       的并发量过剩，收敛后减少测试机与低配云主机的线程开销；</li>
     *   <li>lockWatchdogTimeout=30s：锁看门狗续期周期。持锁线程存活时自动续期，
     *       防止业务未完成锁先过期；进程崩溃则停止续期，30s 后锁自动释放，
     *       不会死锁。调小会加大续期频率，调大会拉长崩溃后的锁残留时间。</li>
     * </ul>
     */
    @Bean
    public RedissonAutoConfigurationCustomizer redissonTuningCustomizer() {
        return config -> {
            config.setNettyThreads(8);
            config.setLockWatchdogTimeout(30_000L);
        };
    }
}