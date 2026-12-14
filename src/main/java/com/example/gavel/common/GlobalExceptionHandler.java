package com.example.gavel.common;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.stream.Collectors;

/**
 * 【文章 27-16】全局异常翻译器：把各类异常统一收口成 Result 外壳。
 *
 * <p>业务作用：Controller 里不写一行 try/catch——任何异常沿调用栈上抛后，
 * 由这里按类型翻译成前端可解析的 {code,message,data}。没有它时，
 * Spring 默认错误页/堆栈会直接暴露给调用方：既泄漏内部实现，前端也无法统一处理。
 *
 * <p>语法机制：@RestControllerAdvice = @ControllerAdvice + @ResponseBody，
 * 对所有 @RestController 生效；@ExceptionHandler 按"异常类型最精确匹配"路由——
 * BusinessException 走专属方法，其余未声明的异常落到兜底 Exception 方法。
 * HTTP 状态码统一 200、成败由 Result.code 表达：前端只解析一套外壳，
 * 网关/监控也按业务码统计，这是本平台前后端的既定契约。
 *
 * <p>日志分级：业务拒绝是预期行为，warn 级别留痕即可；
 * 意外异常必须 error 级别带完整堆栈，否则线上无从排查。
 * 兜底响应不透出 e.getMessage()——SQL 片段、内部类名等敏感细节只进日志不出接口。
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    /**
     * 【文章 27-16】业务异常：原样透传模块自定义的 code/message。
     * 这是"规则拒绝"，用户需要看到具体原因（如"出价必须高于当前价"）。
     */
    @ExceptionHandler(BusinessException.class)
    public Result<Void> handleBusinessException(BusinessException e) {
        log.warn("业务拒绝: code={}, message={}", e.getCode(), e.getMessage());
        return Result.fail(e.getCode(), e.getMessage());
    }

    /**
     * 【文章 27-16】@Valid 请求体校验失败（MethodArgumentNotValidException）：
     * 把所有字段错误拼成一条提示，code 固定 400。
     * 不拼全量而只回第一条也可行，但前端表单需要一次标红所有出错字段。
     */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public Result<Void> handleMethodArgumentNotValid(MethodArgumentNotValidException e) {
        String detail = e.getBindingResult().getFieldErrors().stream()
                .map(fe -> fe.getField() + ": " + fe.getDefaultMessage())
                .collect(Collectors.joining("; "));
        log.warn("请求体校验失败: {}", detail);
        return Result.fail(400, "参数校验失败: " + detail);
    }

    /**
     * 【文章 27-16】方法参数级校验失败（ConstraintViolationException）：
     * 发生在 @RequestParam/@PathVariable 上的 @Min/@NotBlank 等约束，
     * 与请求体校验是两条不同的触发路径，必须分别声明处理方法。
     */
    @ExceptionHandler(ConstraintViolationException.class)
    public Result<Void> handleConstraintViolation(ConstraintViolationException e) {
        String detail = e.getConstraintViolations().stream()
                .map(ConstraintViolation::getMessage)
                .collect(Collectors.joining("; "));
        log.warn("参数约束违反: {}", detail);
        return Result.fail(400, "参数校验失败: " + detail);
    }

    /**
     * 【文章 27-16】兜底：一切未预期的异常。error 日志带堆栈供排查，
     * 对外只回固定文案——堆栈/SQL/类名属于内部细节，出接口即信息泄漏。
     */
    @ExceptionHandler(Exception.class)
    public Result<Void> handleUnexpected(Exception e) {
        log.error("未预期异常", e);
        return Result.fail(500, "系统繁忙，请稍后重试");
    }
}