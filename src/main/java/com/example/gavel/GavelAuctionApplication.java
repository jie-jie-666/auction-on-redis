package com.example.gavel;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 【文章 27-16】落槌拍卖行在线竞拍平台启动类（虚构场景，与任何真实业务无关）。
 *
 * <p>语法机制：{@code @SpringBootApplication} 是一个组合注解，等价于同时声明
 * {@code @SpringBootConfiguration}（本类是配置源）+ {@code @EnableAutoConfiguration}
 * （按类路径上的 jar 自动装配 Bean，如 RedisTemplate、DataSource）+
 * {@code @ComponentScan}（扫描本包及子包下的 {@code @Component/@Service/@RestController}）。
 *
 * <p>业务作用：整个应用的唯一入口。保持"干净"——不在这里堆业务 Bean 定义，
 * 装配细节全部下沉到 config 包，业务逻辑归各模块包，
 * 这样启动类永远不会成为改动的热点，合并冲突概率最低。
 * 不用组合注解而手写三个注解也能工作，但组合注解是社区约定，可读性最好。
 */
@SpringBootApplication
public class GavelAuctionApplication {

    /**
     * 【文章 27-16】JVM 入口：把 args 透传给 SpringApplication，
     * 命令行参数（如 --server.port=9090）会进入 Environment 覆盖 yml 配置。
     * run() 内部完成：创建 ApplicationContext → 注册 Bean → 刷新容器 → 启动内嵌 Tomcat。
     */
    public static void main(String[] args) {
        SpringApplication.run(GavelAuctionApplication.class, args);
    }
}