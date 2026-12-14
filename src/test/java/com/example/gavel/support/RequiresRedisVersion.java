package com.example.gavel.support;

import org.junit.jupiter.api.extension.ExtendWith;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 【文章 27-16】版本守卫注解：声明"本测试至少需要 Redis x.y"。
 *
 * <p>业务作用：内嵌实例是 5.0.14，云端是 7.x——用到新命令的测试
 * （如 7.4 的哈希字段级过期 HEXPIRE、6.2 的 GETDEL）在低版本上必然报错。
 * 与其让测试红掉误导排查，不如声明最低版本：低于要求自动 skip 并给出原因，
 * 高于要求正常执行。同一套测试在两个环境都"说真话"。
 *
 * <p>语法机制：@ExtendWith(RedisVersionCondition.class) 把执行条件
 * 直接绑进注解——使用方只写 @RequiresRedisVersion("7.4")，
 * 不需要再手动注册扩展。可标在类（整类守卫）或方法（单测试守卫）上。
 * value 用字符串而非 double：版本号是"段序列"（7.4.1），浮点会丢段。
 */
@Target({ElementType.TYPE, ElementType.METHOD})
@Retention(RetentionPolicy.RUNTIME)
@ExtendWith(RedisVersionCondition.class)
public @interface RequiresRedisVersion {

    /** 最低 Redis 版本，如 "7.4"、"6.2"；按点分段逐段数值比较 */
    String value();
}