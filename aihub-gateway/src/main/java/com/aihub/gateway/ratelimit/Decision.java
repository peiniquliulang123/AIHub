package com.aihub.gateway.ratelimit;

/**
 * 限流决策结果。
 */
public record Decision(boolean allowed, long retryAfterSeconds, double remainingTokens) {

    public static Decision allow(double remainingTokens) {
        return new Decision(true, 0, remainingTokens);
    }

    public static Decision deny(long retryAfterSeconds) {
        return new Decision(false, retryAfterSeconds, 0);
    }

    public static Decision unlimited() {
        return new Decision(true, 0, -1);
    }
}
