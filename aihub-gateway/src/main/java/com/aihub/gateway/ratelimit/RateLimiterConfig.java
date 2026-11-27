package com.aihub.gateway.ratelimit;

import java.nio.charset.StandardCharsets;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.aihub.gateway.config.GatewayProperties;

/**
 * 限流实现装配：配置 redis-url 时用 Redis Lua（多实例），否则内存实现（单实例）。
 */
@Configuration
public class RateLimiterConfig {

    @Bean
    public RateLimiter rateLimiter(GatewayProperties properties) {
        var rl = properties.effectiveRateLimit();
        if (rl != null && rl.redisUrl() != null && !rl.redisUrl().isBlank()) {
            String lua;
            try (var in = getClass().getResourceAsStream("/lua/token_bucket.lua")) {
                lua = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            } catch (Exception e) {
                throw new IllegalStateException("加载限流 Lua 脚本失败", e);
            }
            return new RedisTokenBucketRateLimiter(properties, lua);
        }
        return new InMemoryTokenBucketRateLimiter(properties);
    }
}
