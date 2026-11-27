package com.aihub.gateway.ratelimit;

import java.time.Duration;
import java.util.List;

import io.lettuce.core.RedisClient;
import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.api.StatefulRedisConnection;

import com.aihub.gateway.config.GatewayProperties;

/**
 * Redis Lua 令牌桶限流（多实例共享配额）。
 *
 * <p>refill + 扣减在一个 Lua 脚本内原子完成，避免「读-算-写」竞态。
 * 配置 aihub.gateway.rate-limit.redis-url 后由 RateLimiterConfig 装配本实现。
 */
public class RedisTokenBucketRateLimiter implements RateLimiter {

    private final GatewayProperties properties;
    private final RedisClient redisClient;
    private final StatefulRedisConnection<String, String> connection;
    private final String script;

    public RedisTokenBucketRateLimiter(GatewayProperties properties, String luaScript) {
        this.properties = properties;
        this.script = luaScript;
        this.redisClient = RedisClient.create(properties.effectiveRateLimit().redisUrl());
        this.connection = redisClient.connect();
        connection.setTimeout(Duration.ofSeconds(2));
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
        try {
            List<?> result = connection.sync().eval(
                    script,
                    ScriptOutputType.MULTI,
                    new String[]{"rl:" + apiKey + "|" + model},
                    new String[]{
                            String.valueOf(qpm),
                            String.valueOf(qpm / 60.0),
                            String.valueOf(System.currentTimeMillis()),
                            "1"
                    });
            long allowed = ((Number) result.get(0)).longValue();
            double remaining = Double.parseDouble(String.valueOf(result.get(1)));
            if (allowed == 1) {
                return Decision.allow(remaining);
            }
            // 被拒时按补充速率估算重试等待（1 个令牌）
            long retryAfter = Math.max(1, (long) Math.ceil(1.0 / (qpm / 60.0)));
            return Decision.deny(retryAfter);
        } catch (Exception e) {
            // Redis 故障时降级为放行（fail-open）：限流组件不可用不应拖垮网关
            return Decision.unlimited();
        }
    }
}
