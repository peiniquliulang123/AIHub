package com.aihub.gateway.exception;

/**
 * 入站限流触发（429）。携带 Retry-After 提示，由 GlobalExceptionHandler 输出。
 */
public class RateLimitException extends RuntimeException {

    private final long retryAfterSeconds;

    public RateLimitException(long retryAfterSeconds) {
        super("rate limit exceeded, retry after " + retryAfterSeconds + "s");
        this.retryAfterSeconds = retryAfterSeconds;
    }

    public long retryAfterSeconds() {
        return retryAfterSeconds;
    }
}
