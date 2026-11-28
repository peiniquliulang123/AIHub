package com.aihub.rag.cache;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** 缓存阈值、寿命和容量均有界，避免演示服务常驻后无限保留答案。 */
@ConfigurationProperties(prefix = "aihub.rag.cache")
public record SemanticCacheProperties(Boolean enabled, Double similarityThreshold, Long ttlSeconds, Integer maxEntries) {

    public SemanticCacheProperties {
        enabled = enabled == null ? true : enabled;
        similarityThreshold = similarityThreshold == null ? 0.92 : similarityThreshold;
        ttlSeconds = ttlSeconds == null ? 3600 : ttlSeconds;
        maxEntries = maxEntries == null ? 1000 : maxEntries;
        if (!Double.isFinite(similarityThreshold) || similarityThreshold <= 0 || similarityThreshold > 1
                || ttlSeconds <= 0 || maxEntries <= 0) {
            throw new IllegalArgumentException("语义缓存要求 0 < similarity-threshold <= 1，ttl-seconds/max-entries > 0");
        }
    }
}
