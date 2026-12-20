package com.company.migrator.common;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.validation.BindException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
public class GlobalExceptionHandler {
    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(BizException.class)
    public Result<Void> handleBiz(BizException e) {
        log.warn("Business error [{}]: {}", e.getCode(), e.getMessage());
        return Result.fail(e.getCode(), e.getMessage());
    }

    @ExceptionHandler({MethodArgumentNotValidException.class, BindException.class, IllegalArgumentException.class})
    public Result<Void> handleValidation(Exception e) {
        String msg = e.getMessage();
        if (e instanceof MethodArgumentNotValidException) {
            MethodArgumentNotValidException ex = (MethodArgumentNotValidException) e;
            if (ex.getBindingResult().getFieldError() != null) {
                msg = ex.getBindingResult().getFieldError().getField() + ": "
                        + ex.getBindingResult().getFieldError().getDefaultMessage();
            }
        }
        return Result.fail(ErrorCode.INVALID_PARAM, msg);
    }

    @ExceptionHandler(Exception.class)
    public Result<Void> handleUnexpected(Exception e) {
        log.error("Unhandled server exception", e);
        String msg = e.getMessage();
        if (msg == null || msg.trim().isEmpty()
                || msg.contains("### Error") || msg.contains("SQL:") || msg.contains("JdbcSQL")) {
            msg = "系统内部处理失败，请联系管理员查看后台日志";
        } else if (msg.length() > 300) {
            msg = msg.substring(0, 300) + "...";
        }
        return Result.fail(ErrorCode.INTERNAL_ERR, msg);
    }
}
