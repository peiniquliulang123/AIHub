package com.aihub.gateway.resilience;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;

import org.springframework.stereotype.Component;

/**
 * 按供应商维度的熔断器注册表。
 *
 * <p>参数（面试可讲）：滑动窗口 10 次、失败率 50%、开路 10s 后半开、半开放行 3 次探测。
 * minimumNumberOfCalls=5 避免偶发抖动直接触发熔断。
 */
@Component
public class ProviderCircuitBreakers {

    private final CircuitBreakerRegistry registry = CircuitBreakerRegistry.of(
            CircuitBreakerConfig.custom()
                    .failureRateThreshold(50)
                    .slidingWindowSize(10)
                    .minimumNumberOfCalls(5)
                    .waitDurationInOpenState(Duration.ofSeconds(10))
                    .permittedNumberOfCallsInHalfOpenState(3)
                    .automaticTransitionFromOpenToHalfOpenEnabled(true)
                    .build());

    private final Map<String, CircuitBreaker> breakers = new ConcurrentHashMap<>();

    public <T> T execute(String providerId, java.util.function.Supplier<T> action) {
        return breaker(providerId).executeSupplier(action);
    }

    public boolean isOpen(String providerId) {
        return breaker(providerId).getState() == CircuitBreaker.State.OPEN;
    }

    public CircuitBreaker breaker(String providerId) {
        return breakers.computeIfAbsent(providerId, registry::circuitBreaker);
    }
}
