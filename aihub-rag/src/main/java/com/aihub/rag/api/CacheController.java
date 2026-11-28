package com.aihub.rag.api;

import java.util.Map;

import com.aihub.rag.cache.SemanticCache;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 缓存观测与清理复用 RAG 的入站鉴权，不提供跨知识库的答案读取接口。 */
@RestController
@RequestMapping("/v1/cache")
public class CacheController {
    private final SemanticCache cache;

    public CacheController(SemanticCache cache) { this.cache = cache; }

    @GetMapping("/stats")
    public SemanticCache.Stats stats() { return cache.stats(); }

    @DeleteMapping
    public Map<String, Boolean> clear() {
        cache.clear();
        return Map.of("cleared", true);
    }
}
