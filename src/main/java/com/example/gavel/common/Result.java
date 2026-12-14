package com.example.gavel.common;

import com.fasterxml.jackson.annotation.JsonIgnore;

/**
 * 【文章 27-16】统一响应外壳：所有 REST 接口的返回都包成 {code, message, data}。
 *
 * <p>业务作用：前端只需一套解析逻辑——先看 code 判成败，再取 data 渲染，
 * message 直接用于提示条。没有统一外壳时，每个接口返回结构各异，
 * 前端要为每种响应写适配，错误处理更是无从统一。
 *
 * <p>语法机制：泛型类 Result&lt;T&gt; 让 data 字段类型随接口而变
 * （Result&lt;LotView&gt;、Result&lt;List&lt;BidRecord&gt;&gt;），编译期即可检查取值类型；
 * 静态工厂 success/fail 收敛构造入口，调用方不需要记 code 常量。
 *
 * <p>既有踩坑（必须保留 @JsonIgnore）：Jackson 按 JavaBean 规范把任何
 * isXxx() 返回 boolean 的无参方法识别为属性 getter。isSuccess()/isError()
 * 若不屏蔽，响应 JSON 会凭空多出 "success"/"error" 字段，破坏三字段契约，
 * 前端严格解析时直接报错。@JsonIgnore 让这两个便捷方法只供 Java 侧内部使用。
 *
 * @param <T> 业务数据类型
 */
public class Result<T> {

    /** 业务状态码：200 成功；400 参数/校验类错误；500 系统或业务失败；其他码由各模块自定义 */
    private final int code;

    /** 人类可读提示：成功时可为 "ok"，失败时说明原因，前端可直接展示 */
    private final String message;

    /** 业务数据载荷：失败时为 null，成功时承载具体 VO/DTO */
    private final T data;

    /**
     * 【文章 27-16】全参构造：三个字段一次给齐。声明为 public 是为了
     * Jackson 反序列化测试与跨服务调用方能重建外壳；日常代码一律走静态工厂。
     */
    public Result(int code, String message, T data) {
        this.code = code;
        this.message = message;
        this.data = data;
    }

    /**
     * 【文章 27-16】成功工厂（带数据）：code 固定 200，message 固定 "ok"。
     * 收敛成功语义，避免各接口随手写 0/1/"success" 造成码值漂移。
     */
    public static <T> Result<T> success(T data) {
        return new Result<>(200, "ok", data);
    }

    /**
     * 【文章 27-16】成功工厂（无数据）：用于写操作只回报成败的场景，
     * data 为 null，前端不必解析空对象。
     */
    public static <T> Result<T> success() {
        return new Result<>(200, "ok", null);
    }

    /**
     * 【文章 27-16】失败工厂（自定义码）：业务异常携带自己的 code 直达前端，
     * 如"出价低于当前价"可用模块专属码，前端按码做差异化交互。
     */
    public static <T> Result<T> fail(int code, String message) {
        return new Result<>(code, message, null);
    }

    /**
     * 【文章 27-16】失败工厂（默认 500）：未细分码值的失败统一走这里，
     * 保证任何失败路径都有外壳可回，不会裸抛堆栈给前端。
     */
    public static <T> Result<T> fail(String message) {
        return new Result<>(500, message, null);
    }

    public int getCode() {
        return code;
    }

    public String getMessage() {
        return message;
    }

    public T getData() {
        return data;
    }

    /**
     * 【文章 27-16】内部便捷判断：code==200 即成功。
     * @JsonIgnore 必不可少——否则 Jackson 把它当 getter，JSON 多出 "success" 字段。
     */
    @JsonIgnore
    public boolean isSuccess() {
        return code == 200;
    }

    /**
     * 【文章 27-16】内部便捷判断：isSuccess 的反面。同样必须 @JsonIgnore，
     * 否则 JSON 多出 "error" 字段，破坏 {code,message,data} 契约。
     */
    @JsonIgnore
    public boolean isError() {
        return !isSuccess();
    }
}