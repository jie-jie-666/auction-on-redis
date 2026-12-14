package com.example.gavel.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.ThreadPoolExecutor;

/**
 * 【文章 27-16】异步编排线程池：M4 结算模块 CompletableFuture 编排的公共底座。
 *
 * <p>业务作用：落槌后的结算要并行做多件事——生成订单、扣减关注热度、
 * 推送成交通知、写统计。若用 CompletableFuture 默认的 ForkJoinPool.commonPool()，
 * 全 JVM 共享一个池，任何一处阻塞 IO 都会拖慢所有并行流/异步任务；
 * 独立业务池把"结算编排"与其他异步负载隔离，故障不互相传染。
 *
 * <p>为什么不用 Executors.newFixedThreadPool：它的队列是无界的
 * LinkedBlockingQueue，任务堆积会吃光内存（OOM）；这里显式给有界队列 +
 * 拒绝策略，堆积到上限时行为可控、可观察。
 */
@Configuration
public class AsyncConfig {

    /**
     * 【文章 27-16】业务异步执行器，Bean 名 gavelAsyncExecutor。
     *
     * <p>参数逐个讲作用：
     * <ul>
     *   <li>corePoolSize=4：常驻线程数，覆盖日常结算并发；</li>
     *   <li>maxPoolSize=8：队列满后才扩容到的上限，应对落槌瞬时高峰；</li>
     *   <li>queueCapacity=100：有界队列，缓冲突发任务；注意 ThreadPoolExecutor
     *       的扩容时机是"队列满"而不是"核心线程忙"，队列太大会让 max 形同虚设；</li>
     *   <li>threadNamePrefix=gavel-async-：线程名前缀，日志/线程 dump 里一眼定位
     *       本池任务，排查阻塞时不用猜；</li>
     *   <li>CallerRunsPolicy：池+队列全满时由提交线程自己执行任务——不丢任务、
     *       天然反压（提交方被拖慢，上游自然减速），比 AbortPolicy 直接抛异常
     *       更适合"结算不能丢"的业务语义；</li>
     *   <li>waitForTasksToCompleteOnShutdown=true + awaitTerminationSeconds=20：
     *       优雅停机。应用关闭时先等在途任务跑完（最多 20s）再销毁池，
     *       避免落槌结算做到一半被杀进程产生半截订单；不设则 shutdown 立即中断。</li>
     * </ul>
     *
     * <p>注入方式：使用方以 {@code @Qualifier("gavelAsyncExecutor")} 构造器注入
     * ThreadPoolTaskExecutor（或 Executor），再 supplyAsync/runAsync 传入本池。
     */
    @Bean(name = "gavelAsyncExecutor")
    public ThreadPoolTaskExecutor gavelAsyncExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(4);
        executor.setMaxPoolSize(8);
        executor.setQueueCapacity(100);
        executor.setThreadNamePrefix("gavel-async-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(20);
        // 不必手动 initialize()：ThreadPoolTaskExecutor 实现了 InitializingBean，
        // 作为 @Bean 注册后 Spring 生命周期会回调 afterPropertiesSet 构建底层池
        return executor;
    }
}