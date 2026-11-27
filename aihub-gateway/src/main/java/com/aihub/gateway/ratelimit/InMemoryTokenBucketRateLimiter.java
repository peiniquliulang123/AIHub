package com.aihub.gateway.ratelimit;

import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

import com.aihub.gateway.config.GatewayProperties;

/**
 * 内存令牌桶限流（单实例）。
 *
 * <p>桶维度：apiKey|model。容量 = qpm（允许一分钟突发），补充速率 = qpm / 60 每秒。
 * 时钟可注入，便于单元测试。
 */
public class InMemoryTokenBucketRateLimiter implements RateLimiter {

    private final GatewayProperties properties;
    private final LongSupplier clockMillis;
    private final ConcurrentHashMap<String, Bucket> buckets = new ConcurrentHashMap<>();

    public InMemoryTokenBucketRateLimiter(GatewayProperties properties) {
        this(properties, System::currentTimeMillis);
    }

    /** 测试用：注入可控时钟 */
    public InMemoryTokenBucketRateLimiter(GatewayProperties properties, LongSupplier clockMillis) {
        this.properties = properties;
        this.clockMillis = clockMillis;
    }

    @Override
    public Decision check(String apiKey, String model) {
        var rl = properties.effectiveRateLimit();
        if (rl == null || !Boolean.TRUE.equals(rl.enabled())) {
            return Decision.unlimited();
        }
        Integer qpm = rl.qpmFor(model);
        if (qpm == null || qpm <= 0) {
            return Decision.unlimited();
        }
        double capacity = qpm;
        double refillPerSec = qpm / 60.0;
        Bucket bucket = buckets.computeIfAbsent(apiKey + "|" + model,
                k -> new Bucket(capacity, clockMillis.getAsLong()));
        synchronized (bucket) {
            long now = clockMillis.getAsLong();
            double elapsedSec = Math.max(0, now - bucket.lastRefillMs) / 1000.0;
            bucket.tokens = Math.min(capacity, bucket.tokens + elapsedSec * refillPerSec);
            bucket.lastRefillMs = now;
            if (bucket.tokens >= 1.0) {
                bucket.tokens -= 1.0;
                return Decision.allow(bucket.tokens);
            }
            long retryAfter = Math.max(1, (long) Math.ceil((1.0 - bucket.tokens) / refillPerSec));
            return Decision.deny(retryAfter);
        }
    }

    /** 单个令牌桶 */
    static final class Bucket {
        double tokens;
        long lastRefillMs;

        Bucket(double capacity, long now) {
            this.tokens = capacity;
            this.lastRefillMs = now;
        }
    }
}
