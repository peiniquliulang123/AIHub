package com.aihub.gateway.exception;

/**
 * 上游调用/路由异常，统一由 {@link GlobalExceptionHandler} 转为 OpenAI 错误协议。
 */
public class UpstreamException extends RuntimeException {

    public UpstreamException(String message, Throwable cause) {
        super(message, cause);
    }
}
