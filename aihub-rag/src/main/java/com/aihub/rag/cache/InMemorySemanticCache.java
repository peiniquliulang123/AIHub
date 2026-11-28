package com.aihub.rag.cache;

import java.text.Normalizer;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.aihub.rag.chat.RagChatService.RagAnswer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 单机演示使用有界 LRU + TTL，锁内只扫描内存，不进行模型或网络调用。
 * 告警码/数值必须一致，避免高相似向量把 E203 的处置答案返回给 E204。
 */
@Component
public class InMemorySemanticCache implements SemanticCache {

    private static final Logger log = LoggerFactory.getLogger(InMemorySemanticCache.class);
    private static final Pattern ANCHOR = Pattern.compile("[a-z]*\\d+(?:[._-]\\d+)*[a-z]*");
    private final SemanticCacheProperties properties;
    private final Clock clock;
    private final Map<Key, Entry> entries = new LinkedHashMap<>(16, 0.75f, true);
    private long exactHits;
    private long semanticHits;
    private long misses;
    private long evictions;

    private record Key(Scope scope, String question) { }
    private record Entry(float[] vector, RagAnswer answer, Set<String> anchors, Instant expiresAt) { }

    @Autowired
    public InMemorySemanticCache(SemanticCacheProperties properties) {
        this(properties, Clock.systemUTC());
    }

    InMemorySemanticCache(SemanticCacheProperties properties, Clock clock) {
        this.properties = properties;
        this.clock = clock;
    }

    @Override
    public boolean enabled() {
        return properties.enabled();
    }

    @Override
    public synchronized Optional<RagAnswer> findExact(Scope scope, String question) {
        if (!enabled()) { return Optional.empty(); }
        expire();
        Entry entry = entries.get(new Key(scope, normalize(question)));
        if (entry == null) { return Optional.empty(); }
        exactHits++;
        log.debug("[semantic-cache] exact hit kb={} hits={} misses={}", scope.kbId(), exactHits + semanticHits, misses);
        return Optional.of(entry.answer());
    }

    @Override
    public synchronized Optional<RagAnswer> findSimilar(Scope scope, String question, float[] vector) {
        if (!enabled()) { return Optional.empty(); }
        expire();
        Set<String> anchors = anchors(normalize(question));
        Key best = null;
        double similarity = properties.similarityThreshold();
        for (Map.Entry<Key, Entry> cached : entries.entrySet()) {
            if (!cached.getKey().scope().equals(scope) || !cached.getValue().anchors().equals(anchors)) { continue; }
            double score = cosine(vector, cached.getValue().vector());
            if (score >= similarity) {
                best = cached.getKey();
                similarity = score;
            }
        }
        if (best == null) {
            misses++;
            log.debug("[semantic-cache] miss kb={} hits={} misses={}", scope.kbId(), exactHits + semanticHits, misses);
            return Optional.empty();
        }
        semanticHits++;
        log.debug("[semantic-cache] semantic hit kb={} similarity={} hits={} misses={}",
                scope.kbId(), similarity, exactHits + semanticHits, misses);
        return Optional.of(entries.get(best).answer());
    }

    @Override
    public synchronized void put(Scope scope, String question, float[] vector, RagAnswer answer) {
        if (!enabled() || answer.answer() == null || answer.answer().isBlank() || !valid(vector)) { return; }
        expire();
        // 新版本到达时释放旧资料答案；正在结束的旧请求不能驱逐更高版本的缓存。
        entries.keySet().removeIf(key -> key.scope().kbId().equals(scope.kbId())
                && key.scope().revision() < scope.revision());
        String normalized = normalize(question);
        entries.put(new Key(scope, normalized), new Entry(vector.clone(),
                new RagAnswer(answer.answer(), List.copyOf(answer.sources())), anchors(normalized),
                clock.instant().plusSeconds(properties.ttlSeconds())));
        while (entries.size() > properties.maxEntries()) {
            entries.remove(entries.keySet().iterator().next());
            evictions++;
        }
    }

    @Override
    public synchronized Stats stats() {
        expire();
        long hits = exactHits + semanticHits;
        return new Stats(enabled(), properties.similarityThreshold(), exactHits, semanticHits, misses,
                evictions, entries.size(), hits + misses == 0 ? 0 : (double) hits / (hits + misses));
    }

    @Override
    public synchronized void clear() {
        entries.clear();
    }

    private void expire() {
        Instant now = clock.instant();
        int before = entries.size();
        entries.values().removeIf(entry -> !entry.expiresAt().isAfter(now));
        evictions += before - entries.size();
    }

    static String normalize(String question) {
        return Normalizer.normalize(question, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT)
                .strip().replaceAll("\\s+", " ");
    }

    private static Set<String> anchors(String question) {
        Set<String> out = new TreeSet<>();
        Matcher matcher = ANCHOR.matcher(question);
        while (matcher.find()) { out.add(matcher.group()); }
        return out;
    }

    private static boolean valid(float[] vector) {
        if (vector == null || vector.length == 0) { return false; }
        double norm = 0;
        for (float value : vector) {
            if (!Float.isFinite(value)) { return false; }
            norm += (double) value * value;
        }
        return norm > 0;
    }

    private static double cosine(float[] a, float[] b) {
        if (!valid(a) || !valid(b) || a.length != b.length) { return -1; }
        double dot = 0, normA = 0, normB = 0;
        for (int i = 0; i < a.length; i++) {
            dot += (double) a[i] * b[i];
            normA += (double) a[i] * a[i];
            normB += (double) b[i] * b[i];
        }
        return dot / Math.sqrt(normA * normB);
    }
}
