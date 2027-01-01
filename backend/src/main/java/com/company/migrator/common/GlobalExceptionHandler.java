package com.company.migrator.common;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.BindException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.async.AsyncRequestTimeoutException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;

@RestControllerAdvice
public class GlobalExceptionHandler {
    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(BizException.class)
    public Result<Object> handleBiz(BizException e) {
        log.warn("Business error [{}]: {}", e.getCode(), e.getMessage());
        Result<Object> r = Result.fail(e.getCode(), e.getMessage());
        if (e.getData() != null) {
            r.setData(e.getData());
        }
        return r;
    }

    @ExceptionHandler(AsyncRequestTimeoutException.class)
    public Object handleAsyncTimeout(AsyncRequestTimeoutException e) {
        log.debug("Async/SSE request timed out: {}", e.getMessage());
        return null;
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public Result<Void> handleMessageNotReadable(HttpMessageNotReadableException e) {
        log.warn("Malformed request payload: {}", e.getMessage());
        return Result.fail(ErrorCode.INVALID_PARAM, "请求体 JSON 格式错误或字段类型不合法，请检查请求参数");
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public Result<Void> handleTypeMismatch(MethodArgumentTypeMismatchException e) {
        log.warn("Request parameter type mismatch: name={}, value={}", e.getName(), e.getValue());
        String paramName = e.getName() != null && !e.getName().trim().isEmpty() ? e.getName().trim() : "参数";
        return Result.fail(ErrorCode.INVALID_PARAM, "参数「" + paramName + "」格式不正确，请传入合法的类型值");
    }

    @ExceptionHandler(MissingServletRequestParameterException.class)
    public Result<Void> handleMissingParam(MissingServletRequestParameterException e) {
        log.warn("Missing required request parameter: {}", e.getParameterName());
        String paramName = e.getParameterName() != null && !e.getParameterName().trim().isEmpty()
                ? e.getParameterName().trim() : "必填参数";
        return Result.fail(ErrorCode.INVALID_PARAM, "缺少必填请求参数「" + paramName + "」");
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public Result<Void> handleMethodNotSupported(HttpRequestMethodNotSupportedException e) {
        log.warn("HTTP method not supported: {}", e.getMethod());
        String method = e.getMethod() != null ? e.getMethod().trim() : "";
        String msg = method.isEmpty()
                ? "不支持的请求方式，请检查接口调用方法"
                : "不支持的请求方式「" + method + "」，请检查接口调用方法";
        return Result.fail(ErrorCode.INVALID_PARAM, msg);
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public Result<Void> handleMaxUploadSize(MaxUploadSizeExceededException e) {
        log.warn("Uploaded file exceeds max limit: {}", e.getMessage());
        return Result.fail(ErrorCode.INVALID_PARAM, "上传文件体积超过服务端限制，请精简文件或分批上传");
    }

    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public Result<Void> handleMediaTypeNotSupported(HttpMediaTypeNotSupportedException e) {
        log.warn("Unsupported media type: {}", e.getContentType());
        return Result.fail(ErrorCode.INVALID_PARAM, "不支持的请求内容类型，请使用 application/json");
    }

    @ExceptionHandler({MethodArgumentNotValidException.class, BindException.class, IllegalArgumentException.class})
    public Result<Void> handleValidation(Exception e) {
        log.warn("Request validation failed: {}", e.getMessage());
        String msg = e.getMessage();
        if (e instanceof MethodArgumentNotValidException) {
            MethodArgumentNotValidException ex = (MethodArgumentNotValidException) e;
            if (ex.getBindingResult().getFieldError() != null) {
                msg = ex.getBindingResult().getFieldError().getField() + ": "
                        + ex.getBindingResult().getFieldError().getDefaultMessage();
            }
        } else if (e instanceof BindException) {
            BindException ex = (BindException) e;
            if (ex.getBindingResult().getFieldError() != null) {
                msg = ex.getBindingResult().getFieldError().getField() + ": "
                        + ex.getBindingResult().getFieldError().getDefaultMessage();
            }
        }
        if (containsInternalDetail(msg)) {
            msg = "请求参数不合法，请检查输入内容";
        } else if (msg != null && msg.length() > 300) {
            msg = msg.substring(0, 300) + "...";
        }
        return Result.fail(ErrorCode.INVALID_PARAM, msg);
    }

    @ExceptionHandler(Exception.class)
    public Result<Void> handleUnexpected(Exception e) {
        log.error("Unhandled server exception", e);
        return Result.fail(ErrorCode.INTERNAL_ERR, "系统内部处理失败，请联系管理员查看后台日志");
    }

    private static boolean containsInternalDetail(String msg) {
        if (msg == null || msg.trim().isEmpty()) {
            return true;
        }
        return msg.contains("java.lang.")
                || msg.contains("java.util.")
                || msg.contains("java.sql.")
                || msg.contains("javax.")
                || msg.contains("com.fasterxml.")
                || msg.contains("com.company.")
                || msg.contains("org.springframework.")
                || msg.contains("org.apache.")
                || msg.contains("### Error")
                || msg.contains("SQL:")
                || msg.contains("JdbcSQL")
                || msg.contains("Exception:");
    }
}
