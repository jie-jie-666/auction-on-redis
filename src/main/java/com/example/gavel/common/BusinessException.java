package com.example.gavel.common;

/**
 * 【文章 27-16】业务异常：可预期的业务规则失败，携带码值直达前端。
 *
 * <p>业务作用：出价低于当前价、拍品已落槌、号牌不足……这类失败是"规则拒绝"
 * 而不是"系统故障"。用专属异常类型把它们与 NullPointerException 等意外错误
 * 区分开：GlobalExceptionHandler 对本异常回传原始 code/message（用户能看懂），
 * 对意外异常则统一回"系统繁忙"（不泄漏内部细节）。
 *
 * <p>语法机制：继承 RuntimeException 而非 Exception——非受检异常不强迫
 * 每个调用点写 try/catch 或 throws 声明，业务代码保持干净；
 * 异常沿调用栈自动上抛到 @RestControllerAdvice 统一收口。
 * 若继承受检 Exception，Service 接口签名会被 throws 污染，层层透传毫无收益。
 *
 * <p>使用约定：各模块直接 throw new BusinessException(码, "提示")，
 * 不要捕获后再包一层 RuntimeException——那会丢失码值，前端只能收到 500。
 */
public class BusinessException extends RuntimeException {

    /** 业务状态码：与 Result.code 同一套语义，前端按码做差异化交互 */
    private final int code;

    /**
     * 【文章 27-16】全参构造：码 + 提示一次给齐。
     * super(message) 把提示交给 RuntimeException，getMessage() 即可取回，
     * 日志框架打印异常时也直接可见。
     */
    public BusinessException(int code, String message) {
        super(message);
        this.code = code;
    }

    /**
     * 【文章 27-16】便捷构造：未细分码值的业务拒绝统一 500。
     * 模块有专属码需求时用全参构造。
     */
    public BusinessException(String message) {
        this(500, message);
    }

    /** 【文章 27-16】取业务码：异常处理器据此组装 Result.fail(code, message) */
    public int getCode() {
        return code;
    }
}