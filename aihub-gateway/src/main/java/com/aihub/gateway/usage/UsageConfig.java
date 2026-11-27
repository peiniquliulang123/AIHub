package com.aihub.gateway.usage;

import java.nio.file.Path;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.aihub.gateway.config.GatewayProperties;

/**
 * 用量计量装配：usage.enabled=true 时 JSONL 异步落盘，否则 no-op。
 */
@Configuration
public class UsageConfig {

    @Bean
    public UsageRecorder usageRecorder(GatewayProperties properties, ObjectMapper objectMapper) {
        var usage = properties.effectiveUsage();
        if (Boolean.TRUE.equals(usage.enabled()) && usage.path() != null && !usage.path().isBlank()) {
            return new JsonlUsageRecorder(Path.of(usage.path()), objectMapper);
        }
        return event -> { };
    }
}
