package com.aihub.gateway.ratelimit;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import com.aihub.gateway.config.GatewayProperties;

/**
 * 令牌桶行为验证：突发容量、拒绝与重试提示、按时间补充、桶维度隔离。
 */
class TokenBucketTest {

    private GatewayProperties props(boolean enabled, Integer defaultQpm) {
        return new GatewayProperties(null, null, null,
                new GatewayProperties.RateLimit(enabled, defaultQpm, null, null), null, null);
    }

    @Test
    void burstUpToCapacityThenDenyThenRefill() {
        GatewayProperties props = props(true, 5); // 5 QPM，容量 5
        long[] now = {1_000_000};
        InMemoryTokenBucketRateLimiter limiter = new InMemoryTokenBucketRateLimiter(props, () -> now[0]);

        for (int i = 0; i < 5; i++) {
            assertTrue(limiter.check("k1", "m1").allowed(), "容量内应放行");
        }
        var denied = limiter.check("k1", "m1");
        assertFalse(denied.allowed(), "超出容量应拒绝");
        assertTrue(denied.retryAfterSeconds() > 0, "拒绝应携带 Retry-After");

        now[0] += 61_000; // 一分钟后桶补满
        assertTrue(limiter.check("k1", "m1").allowed(), "补充后应放行");
    }

    @Test
    void separateBucketsPerModel() {
        GatewayProperties props = props(true, 1);
        long[] now = {0};
        InMemoryTokenBucketRateLimiter limiter = new InMemoryTokenBucketRateLimiter(props, () -> now[0]);

        assertTrue(limiter.check("k1", "m1").allowed());
        assertFalse(limiter.check("k1", "m1").allowed(), "同桶超发应拒绝");
        assertTrue(limiter.check("k1", "m2").allowed(), "不同 model 是独立桶");
    }

    @Test
    void disabledMeansUnlimited() {
        InMemoryTokenBucketRateLimiter limiter = new InMemoryTokenBucketRateLimiter(props(false, 1));
        for (int i = 0; i < 100; i++) {
            assertTrue(limiter.check("k1", "m1").allowed());
        }
    }
}
