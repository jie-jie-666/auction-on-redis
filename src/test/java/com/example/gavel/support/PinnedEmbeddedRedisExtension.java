package com.example.gavel.support;

/**
 * 【文章 27-16】强制内嵌扩展：无论什么 profile 都起本类专属内嵌实例。
 *
 * <p>业务作用：有三类测试的断言<b>绑定内嵌实例的固有特性</b>，不能随
 * external 路由到云——VersionGuardTest 断言"实际版本是 5.0 线、7.4 守卫
 * 必跳过"（云 8.2 上这些断言反而全错）；EmbeddedRedisStartupTest 验证
 * 内嵌进程起停与清理契约本身；CacheSwitchNativeInterceptorDemoTest
 * 硬编码 EmbeddedRedisServer.HOST 装配连接工厂。它们测的是"内嵌设施
 * 与守卫机制本身"，目标实例就是内嵌，路由到云属于语义错误。
 *
 * <p>语法机制：继承 EmbeddedRedisExtension 只覆写路由钩子恒 false——
 * 模板方法模式：起停实例、保存/恢复系统属性的骨架全部复用父类，
 * 子类仅改"走哪条路"这一个决策点，零重复代码。
 */
public class PinnedEmbeddedRedisExtension extends EmbeddedRedisExtension {

    /** 【文章 27-16】恒内嵌：忽略 external 模式，断言绑定内嵌特性的测试专用 */
    @Override
    protected boolean routeExternal() {
        return false;
    }
}