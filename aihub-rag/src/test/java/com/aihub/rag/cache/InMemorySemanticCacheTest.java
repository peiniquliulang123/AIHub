package com.aihub.rag.cache;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import com.aihub.rag.chat.RagChatService.RagAnswer;
import org.junit.jupiter.api.Test;

/** 以错误知识库、过期资料和不同告警码作为不可复用的反例。 */
class InMemorySemanticCacheTest {
    private final SemanticCache.Scope scope = new SemanticCache.Scope("kb", 1, "qwen-plus");
    private final RagAnswer answer = new RagAnswer("检查冷却水泵。[1]", List.of());
    private final float[] vector = {1, 0};

    private InMemorySemanticCache cache() {
        return new InMemorySemanticCache(new SemanticCacheProperties(true, 0.92, 60L, 2));
    }

    @Test
    void normalizedExactHitAndSemanticHitHaveSeparateCounters() {
        var cache = cache();
        assertThat(cache.findExact(scope, "E203 告警")).isEmpty();
        assertThat(cache.findSimilar(scope, "E203 告警", vector)).isEmpty();
        cache.put(scope, "  Ｅ２０３  告警  ", vector, answer);
        assertThat(cache.findExact(scope, "e203 告警")).contains(answer);
        assertThat(cache.findSimilar(scope, "E203 报警如何处理？", new float[] {0.99f, 0.01f})).contains(answer);
        assertThat(cache.stats().exactHits()).isEqualTo(1);
        assertThat(cache.stats().semanticHits()).isEqualTo(1);
        assertThat(cache.stats().misses()).isEqualTo(1);
        assertThat(cache.stats().hitRate()).isCloseTo(2.0 / 3, org.assertj.core.data.Offset.offset(1e-9));
    }

    @Test
    void scopeAndAlarmNumbersPreventIncorrectReuse() {
        var cache = cache();
        cache.put(scope, "E203 故障怎么处理？", vector, answer);
        assertThat(cache.findSimilar(new SemanticCache.Scope("other", 1, "qwen-plus"), "E203 故障", vector)).isEmpty();
        assertThat(cache.findSimilar(new SemanticCache.Scope("kb", 2, "qwen-plus"), "E203 故障", vector)).isEmpty();
        assertThat(cache.findSimilar(new SemanticCache.Scope("kb", 1, "other-model"), "E203 故障", vector)).isEmpty();
        assertThat(cache.findSimilar(scope, "E204 故障怎么处理？", vector)).isEmpty();
        assertThat(cache.findSimilar(scope, "E203 故障 30 分钟怎么处理？", vector)).isEmpty();
    }

    @Test
    void ttlExpiresAndCapacityEvictsLeastRecentlyUsed() {
        Instant time = Instant.parse("2026-11-28T00:00:00Z");
        Clock initial = Clock.fixed(time, ZoneOffset.UTC);
        var clock = org.mockito.Mockito.mock(Clock.class);
        org.mockito.Mockito.when(clock.instant()).thenReturn(initial.instant());
        var cache = new InMemorySemanticCache(new SemanticCacheProperties(true, 0.92, 10L, 2), clock);
        cache.put(scope, "first", vector, answer);
        cache.put(scope, "second", vector, answer);
        cache.findExact(scope, "first");
        cache.put(scope, "third", vector, answer);
        assertThat(cache.findExact(scope, "second")).isEmpty();
        assertThat(cache.stats().size()).isEqualTo(2);
        org.mockito.Mockito.when(clock.instant()).thenReturn(time.plus(Duration.ofSeconds(10)));
        assertThat(cache.findExact(scope, "first")).isEmpty();
        assertThat(cache.stats().size()).isZero();
        assertThat(cache.stats().evictions()).isEqualTo(3);
    }

    @Test
    void disabledCacheAndInvalidVectorsDoNotStoreAnswers() {
        var disabled = new InMemorySemanticCache(new SemanticCacheProperties(false, null, null, null));
        disabled.put(scope, "问题", vector, answer);
        assertThat(disabled.findSimilar(scope, "问题", vector)).isEmpty();
        assertThat(disabled.stats().size()).isZero();
        var cache = cache();
        cache.put(scope, "zero", new float[] {0, 0}, answer);
        cache.put(scope, "nan", new float[] {Float.NaN}, answer);
        cache.put(scope, "valid", vector, answer);
        assertThat(cache.findSimilar(scope, "valid", new float[] {1})).isEmpty();
        assertThat(cache.stats().size()).isEqualTo(1);
    }
}
