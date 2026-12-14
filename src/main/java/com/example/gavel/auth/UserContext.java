package com.example.gavel.auth;

import com.example.gavel.entity.GavelUser;

/**
 * 【文章 27-16】当前登录用户上下文：请求线程内的"免传参"用户信息载体。
 *
 * <p>【四问·是什么】一个基于 ThreadLocal 的静态工具类。ThreadLocal 直译"线程局部变量"：
 * 每个线程读写它时，实际访问的是<b>该线程自己私有的一份副本</b>，线程之间互不可见。
 * 本类把"当前请求是哪个竞买人"存进处理该请求的线程私有副本里，
 * 同一线程上的任何 Service 方法随时可取，不必把 userId 一层层当参数传。
 *
 * <p>【四问·为什么需要它】出价、结算、支付都要知道"操作者是谁"。若不用上下文，
 * Controller 必须把 userId 显式传进每个 Service 方法签名，Service 再传给下一层——
 * 十几条调用链全被一个与业务无关的参数污染；漏传一处就是越权漏洞。
 * 不用它并非不能工作，而是参数传递成本高、易漏；用了它，
 * 拦截器在请求入口存一次，全链路随取随用。
 *
 * <p>【四问·替代方案】只列同等或更优：
 * <ol>
 *   <li><b>显式方法参数传递</b>（同等）：正确性完全等价，且没有线程绑定陷阱，
 *       代价是签名污染；纯函数式风格的项目会选它。本平台的取舍是
 *       "请求内共享、请求间隔离"的会话型数据用 ThreadLocal 更顺手。</li>
 *   <li><b>Spring 的 RequestContextHolder + @RequestScope Bean</b>（同等）：
 *       同样按请求隔离，由框架管理生命周期；代价是取用必须经 Spring 容器，
 *       静态工具类在任意代码处可取，更轻。两者底层都是 ThreadLocal。</li>
 * </ol>
 * 注意：InheritableThreadLocal <b>不是</b>合格替代——它只在"父线程创建子线程"
 * 的瞬间复制一次值；线程池的线程是预先创建、反复复用的，
 * 提交任务时根本不存在"创建"动作，值传不过去，还会串到上一个任务的用户。
 *
 * <p>【四问·边界与代价】
 * <ol>
 *   <li><b>必须 remove</b>：Tomcat 用线程池处理请求，线程跑完不销毁而是回池复用。
 *       若不清理，下一个请求（可能是未登录的）复用同一线程时，
 *       get() 会读到<b>上一个用户的残留</b>——身份串号，属重大安全事故；
 *       同时 GavelUser 对象被线程长期引用无法回收，累积成内存泄漏。
 *       所以 TokenInterceptor.afterCompletion 必须调 remove()，
 *       afterCompletion 的语义是"只要 preHandle 放行就必然执行"，相当于 finally。</li>
 *   <li><b>不跨线程</b>：CompletableFuture.supplyAsync 把任务丢进 gavelAsyncExecutor
 *       的线程执行，那些线程有自己的 ThreadLocal 副本（空的）。
 *       异步编排必须在请求线程上先把 userId 取出来，以 lambda 捕获的
 *       effectively-final 局部变量显式带进异步任务（见 SettlementService）。</li>
 * </ol>
 *
 * <p>语法机制：static final ThreadLocal&lt;GavelUser&gt;——泛型参数声明副本类型，
 * get/set 编译期即类型安全，无需强转。ThreadLocal 内部以线程对象自身的
 * threadLocals 表为存储（键是 ThreadLocal 实例的弱引用），
 * 所以"线程私有"不是 ThreadLocal 对象里开了多个格子，而是每个线程各有一张表。
 * 私有构造 + 全静态方法：纯工具类不可实例化，与 RedisKeyConstants 同一纪律。
 */
public final class UserContext {

    /**
     * 【文章 27-16】线程私有副本槽位。声明为 static final：
     * 槽位本身全局唯一（一个 ThreadLocal 实例），但每个线程经它存取的值各自独立。
     * 不用 InheritableThreadLocal 的原因见类头"替代方案"末尾。
     */
    private static final ThreadLocal<GavelUser> CONTEXT = new ThreadLocal<>();

    /** 【文章 27-16】工具类禁实例化：私有构造堵死 new */
    private UserContext() {
    }

    /**
     * 【文章 27-16】存入当前请求的登录用户：由 TokenInterceptor 在校验令牌通过后调用。
     * 业务作用：从这一刻起，本线程后续的所有业务代码都能拿到"操作者是谁"。
     * 语法点：set 覆盖旧值——同一线程处理新请求前必然经过 afterCompletion 的 remove，
     * 正常流程不会遇到旧值；即便遇到，覆盖也保证语义是"当前请求的用户"。
     */
    public static void set(GavelUser user) {
        CONTEXT.set(user);
    }

    /**
     * 【文章 27-16】取当前登录用户；未登录（或异步线程上）返回 null。
     * 业务作用：Service 层入口据此做"必须登录"门禁与归属校验。
     * 调用方必须判 null——返回 null 是正常分支而非异常，
     * 与仓储 Optional 空值同一哲学：把"可能没有"显式交给调用方处理。
     */
    public static GavelUser get() {
        return CONTEXT.get();
    }

    /**
     * 【文章 27-16】便捷取当前用户 id；未登录返回 null。
     * 业务作用：拼 ORDER_TOKEN 键（userId:token）、校验订单归属时只要 id，
     * 不必先取整个对象再 getId。语法点：三元判空防 NPE，
     * 返回包装类型 Long 而非 long——"没有用户"必须能表达为 null，基本类型做不到。
     */
    public static Long getUserId() {
        GavelUser user = CONTEXT.get();
        return user != null ? user.getId() : null;
    }

    /**
     * 【文章 27-16】清空本线程副本：TokenInterceptor.afterCompletion 必调。
     * 业务作用：防线程池复用导致的身份串号与内存泄漏（类头"边界"第 1 条）。
     * 语法点：remove 同时解除 ThreadLocal 表里对本线程值的引用，
     * 比 set(null) 更彻底——set(null) 仍保留一个值为 null 的表项，
     * remove 连表项一起删掉，弱引用键也能及时回收。
     */
    public static void remove() {
        CONTEXT.remove();
    }
}