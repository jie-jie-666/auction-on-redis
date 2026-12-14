package com.example.gavel.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * 【文章 27-16】定时任务总开关：显式开启 Spring 的 @Scheduled 调度能力。
 *
 * <p>业务作用：场次状态推进（预展→竞价→落槌）、延时队列兜底扫描、
 * 缓存预热等周期性任务都靠 {@code @Scheduled} 触发，而它们生效的前提
 * 是容器里存在调度基础设施——这正是 @EnableScheduling 注册的。
 *
 * <p>为什么必须显式声明：Spring Boot 不会自动开启调度。
 * cube 系工程曾踩过这个坑：@Scheduled 方法写好了、应用也正常启动，
 * 但 cron 到点就是不触发——因为没有任何配置类声明 @EnableScheduling，
 * ScheduledAnnotationBeanPostProcessor 根本没注册，注解被静默忽略，
 * 不报错不告警，极难排查。此处显式开启，把坑堵死在骨架期。
 *
 * <p>语法机制：@EnableScheduling 通过 @Import 引入调度配置，
 * 注册 ScheduledAnnotationBeanPostProcessor——它扫描所有 Bean 上的
 * @Scheduled 注解并登记到 TaskScheduler。默认单线程调度器，
 * 若未来任务多到互相阻塞，可再声明 ThreadPoolTaskScheduler Bean 扩容。
 */
@Configuration
@EnableScheduling
public class SchedulingConfig {
    // 纯开关类：无 Bean 方法。职责单一——只负责把调度能力接进容器，
    // 具体任务由各模块在自己的组件里用 @Scheduled 声明
}