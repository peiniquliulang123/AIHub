package com.aihub.gateway.ratelimit;

/**
 * 入站限流抽象：按 apiKey + model 维度判定放行。
 * 内存实现用于单实例；Redis Lua 实现用于多实例共享配额。
 */
public interface RateLimiter {

    Decision check(String apiKey, String model);
}
