package com.aihub.rag.cache;

import java.util.Optional;

import com.aihub.rag.chat.RagChatService.RagAnswer;

/**
 * 答案缓存边界：知识库、资料版本、回答模型共同决定可复用范围。
 * 精确命中先于 embedding；语义未命中才计一次 miss，避免一次请求重复计数。
 */
public interface SemanticCache {

    record Scope(String kbId, long revision, String model) { }

    record Stats(boolean enabled, double similarityThreshold, long exactHits, long semanticHits,
                 long misses, long evictions, int size, double hitRate) { }

    boolean enabled();

    Optional<RagAnswer> findExact(Scope scope, String question);

    Optional<RagAnswer> findSimilar(Scope scope, String question, float[] vector);

    void put(Scope scope, String question, float[] vector, RagAnswer answer);

    Stats stats();

    void clear();
}
