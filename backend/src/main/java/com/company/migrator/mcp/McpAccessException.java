package com.company.migrator.mcp;

import org.springframework.http.HttpStatus;

public class McpAccessException extends RuntimeException {
    private final HttpStatus httpStatus;
    private final String errorCode;

    public McpAccessException(HttpStatus httpStatus, String errorCode, String message) {
        super(message);
        this.httpStatus = httpStatus != null ? httpStatus : HttpStatus.BAD_REQUEST;
        this.errorCode = errorCode != null ? errorCode : "MCP_ERROR";
    }

    public HttpStatus getHttpStatus() {
        return httpStatus;
    }

    public String getErrorCode() {
        return errorCode;
    }
}
