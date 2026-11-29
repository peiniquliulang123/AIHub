package com.aihub.rag.chat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import com.aihub.rag.cache.InMemorySemanticCache;
import com.aihub.rag.cache.SemanticCacheProperties;
import com.aihub.rag.chat.RagChatService.RagAnswer;
import com.aihub.rag.config.RagProperties;
import com.aihub.rag.embed.EmbeddingClient;
import com.aihub.rag.kb.Chunk;
import com.aihub.rag.kb.DocumentStatus;
import com.aihub.rag.rerank.RerankClient;
import com.aihub.rag.search.InMemoryVectorStore;
import com.aihub.rag.search.KeywordSearcher;
import com.aihub.rag.store.InMemoryRagStore;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 可选的缓存对照实验，普通 Surefire 的 *Test 规则不会选择本类。
 *
 * <p>显式运行：mvn -pl aihub-rag -Dtest=RagCacheBenchmark test
 * -Daihub.benchmark.output=target/benchmarks/cache.json。
 * 使用实际 RAG、缓存、内存向量和 Lucene；只有 embedding 与生成是带固定等待的计数桩。
 * 这不是网络、真实模型质量、费用或并发吞吐实验，不断言耗时提升比例。
 */
class RagCacheBenchmark {

    private static final int UNIQUE_QUESTIONS = 20;
    private static final int REPETITIONS = 5;
    private static final int ROUNDS = 3;
    private static final long EMBEDDING_DELAY_MS = 5;
    private static final long GENERATION_DELAY_MS = 15;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final RagProperties PROPERTIES = new RagProperties(null,
            new RagProperties.Gateway("http://127.0.0.1:1", "", "controlled-generation-stub"),
            new RagProperties.Dashscope("http://127.0.0.1:1", "", "controlled-one-hot-20",
                    UNIQUE_QUESTIONS, "http://127.0.0.1:1", "disabled", false),
            new RagProperties.Rag(600, 60, 20, 20, 60, 10, 4, 10), null);

    @Test
    @DisplayName("受控重复请求下缓存开关的调用计数、答案一致性与时延对照")
    void measureControlledRepeatedRequests() throws Exception {
        Corpus corpus = corpus();
        List<String> requests = repeatedRequests(corpus.questions());
        Map<String, RagAnswer> expected = new LinkedHashMap<>();

        // 预热使用独立的 service、cache 和计数器，实际只读索引复用；预热数据不计入测量。
        for (boolean enabled : List.of(false, true)) {
            Fixture warm = fixture(corpus, enabled, EMBEDDING_DELAY_MS, GENERATION_DELAY_MS);
            for (String question : requests) {
                RagAnswer answer = warm.chat().answer(corpus.kbId(), question);
                RagAnswer previous = expected.putIfAbsent(question, answer);
                if (previous != null) {
                    assertEquals(previous, answer, "预热时完整答案与来源应保持一致");
                }
            }
        }

        List<Map<String, Object>> measurements = new ArrayList<>();
        for (int round = 1; round <= ROUNDS; round++) {
            // 交替先后顺序，减少始终让某个模式先执行的偏差；每个 cell 从冷缓存开始。
            boolean firstEnabled = round % 2 == 0;
            measurements.add(measure(corpus, requests, expected, round, 1, firstEnabled));
            measurements.add(measure(corpus, requests, expected, round, 2, !firstEnabled));
        }

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("experiment", "controlled-rag-exact-cache-repeated-requests");
        report.put("generatedAtUtc", Instant.now().toString());
        report.put("environment", environment());
        report.put("workload", Map.of(
                "uniqueQuestions", UNIQUE_QUESTIONS, "repetitions", REPETITIONS,
                "requestsPerCell", requests.size(), "rounds", ROUNDS,
                "concurrency", 1, "presetRepeatRatio", 0.8,
                "sequence", "按固定问题顺序循环5次；每个cell新建冷缓存，索引与语料保持不变"));
        report.put("dependencies", Map.of(
                "embedding", "可计数 one-hot 合成桩，没有HTTP或真实模型调用",
                "generation", "可计数确定性文本合成桩，没有HTTP或真实模型调用",
                "controlledUpstreamDelays", Map.of("embeddingMillis", EMBEDDING_DELAY_MS,
                        "generationMillis", GENERATION_DELAY_MS,
                        "mechanism", "Thread.sleep；配置的等待不是实测网络或模型延迟"),
                "retrieval", "真实 InMemoryVectorStore + Lucene BM25 + RRF；精排禁用",
                "cache", "真实 InMemorySemanticCache；TTL=3600秒，容量=256，阈值=0.92"));
        report.put("methodology", Map.of(
                "timedBoundary", "每请求仅计 RagChatService.answer；哈希和断言在请求计时之外",
                "percentile", "nearest rank: sorted[ceil(p*N)-1]，单位纳秒",
                "totalAnswerNanos", "每请求answer计时之和",
                "cellWallNanos", "整个cell时钟耗时，包含计数读取、哈希与断言",
                "warmup", "禁用/启用各100请求；独立fixture，排除于measurements",
                "answerComparison", "逐请求比较完整RagAnswer记录，含answer和全部sources字段"));
        report.put("corpus", Map.of("kind", "固定20切片合成语料", "kbId", corpus.kbId(),
                "revision", corpus.store().revision(corpus.kbId()),
                "queries", corpus.questions(), "chunks", corpus.chunks()));
        report.put("baselineFullAnswers", expected);
        report.put("measurements", measurements);
        report.put("independentObservations", Map.of(
                "revisionChange", observeRevisionChange(),
                "interruptedStream", observeInterruptedStream()));
        report.put("limits", List.of(
                "80%重复率是人为预设负载，不是实际用户命中率",
                "固定等待仅控制依赖耗时，不能解释为真实网络、Token成本或生产性能收益",
                "只比较单线程精确重复路径；不评价语义误命中、并发击穿或高并发吞吐",
                "答案一致性只验证缓存复用与禁用路径一致，不证明合成答案事实正确",
                "时延可受操作系统调度、JIT与GC影响；不对p50/p95作通过阈值断言"));

        Path output = Path.of(System.getProperty("aihub.benchmark.output", "target/benchmarks/cache.json"))
                .toAbsolutePath();
        Files.createDirectories(output.getParent());
        JSON.writerWithDefaultPrettyPrinter().writeValue(output.toFile(), report);
        assertTrue(Files.size(output) > 0, "JSON输出不能为空");
        assertEquals(ROUNDS * 2, JSON.readTree(output.toFile()).path("measurements").size());
        System.out.println("[RagCacheBenchmark] controlled synthetic dependency report: " + output);
    }

    private static Map<String, Object> measure(Corpus corpus, List<String> requests,
            Map<String, RagAnswer> expected, int round, int position, boolean enabled) throws Exception {
        Fixture fixture = fixture(corpus, enabled, EMBEDDING_DELAY_MS, GENERATION_DELAY_MS);
        List<Map<String, Object>> samples = new ArrayList<>();
        List<Long> durations = new ArrayList<>();
        List<Long> hitDurations = new ArrayList<>();
        List<Long> nonHitDurations = new ArrayList<>();
        long wallStart = System.nanoTime();
        for (int i = 0; i < requests.size(); i++) {
            String question = requests.get(i);
            Counts before = fixture.counts().snapshot();
            long start = System.nanoTime();
            RagAnswer answer = fixture.chat().answer(corpus.kbId(), question);
            long elapsed = System.nanoTime() - start;
            Counts delta = fixture.counts().snapshot().minus(before);
            boolean exactHit = enabled && delta.embedding() == 0 && delta.generation() == 0;
            assertEquals(expected.get(question), answer, "完整答案或来源发生变化，question=" + question);
            durations.add(elapsed);
            (exactHit ? hitDurations : nonHitDurations).add(elapsed);
            samples.add(Map.of("requestIndex", i, "question", question, "elapsedNanos", elapsed,
                    "exactHit", exactHit, "callDelta", delta,
                    "answerAndSourcesSha256", digest(answer)));
        }
        long wallNanos = System.nanoTime() - wallStart;
        Counts counts = fixture.counts().snapshot();
        int expectedCalls = enabled ? UNIQUE_QUESTIONS : requests.size();
        assertEquals(new Counts(expectedCalls, expectedCalls, expectedCalls, 0), counts,
                "调用计数应由实际执行路径决定");
        var stats = fixture.cache().stats();
        assertEquals(enabled ? requests.size() - UNIQUE_QUESTIONS : 0, stats.exactHits());
        assertEquals(0, stats.semanticHits(), "不同数字锚点的问题不能被语义命中混淆");
        assertEquals(enabled ? UNIQUE_QUESTIONS : 0, stats.misses());

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("round", round);
        result.put("positionInRound", position);
        result.put("cacheEnabled", enabled);
        result.put("requestCount", requests.size());
        result.put("counts", counts);
        result.put("cacheStats", stats);
        result.put("answersAndSourcesAllEqual", true);
        result.put("totalAnswerNanos", durations.stream().mapToLong(Long::longValue).sum());
        result.put("cellWallNanos", wallNanos);
        result.put("latencyNanos", percentiles(durations));
        result.put("exactHitLatencyNanos", percentiles(hitDurations));
        result.put("nonHitLatencyNanos", percentiles(nonHitDurations));
        result.put("rawRequests", samples);
        return result;
    }

    private static Map<String, Object> observeRevisionChange() throws Exception {
        Corpus corpus = corpus();
        Fixture fixture = fixture(corpus, true, 0, 0);
        String question = corpus.questions().get(0);
        RagAnswer first = fixture.chat().answer(corpus.kbId(), question);
        assertEquals(first, fixture.chat().answer(corpus.kbId(), question));
        Counts before = fixture.counts().snapshot();
        long revisionBefore = corpus.store().revision(corpus.kbId());
        // 仅推进元数据revision；语料内容不变，验证缓存失效而非宣称更新内容的语义正确性。
        corpus.store().createDoc(corpus.kbId(), "revision-observation.md");
        RagAnswer after = fixture.chat().answer(corpus.kbId(), question);
        Counts delta = fixture.counts().snapshot().minus(before);
        assertTrue(corpus.store().revision(corpus.kbId()) > revisionBefore);
        assertEquals(new Counts(1, 1, 1, 0), delta);
        assertEquals(first, after);
        return Map.of("mutation", "创建文档元数据以推进revision，检索内容保持不变",
                "revisionBefore", revisionBefore, "revisionAfter", corpus.store().revision(corpus.kbId()),
                "regenerationCallDelta", delta, "fullAnswerAndSourcesEqual", true,
                "scope", "单线程顺序观察，不证明并发更新下的强一致读");
    }

    private static Map<String, Object> observeInterruptedStream() throws Exception {
        Corpus corpus = corpus();
        Fixture fixture = fixture(corpus, true, 0, 0);
        doAnswer(call -> {
            fixture.counts().streams.incrementAndGet();
            Consumer<String> consumer = call.getArgument(1);
            consumer.accept("{\"choices\":[{\"delta\":{\"content\":\"半句\"}}]}");
            throw new IllegalStateException("controlled-stream-interruption");
        }).when(fixture.gateway()).streaming(anyMap(), any());
        String question = corpus.questions().get(0);
        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> fixture.chat().streamAnswer(corpus.kbId(), question, mock(SseEmitter.class)));
        assertTrue(failure.getMessage().contains("controlled-stream-interruption"));
        assertEquals(0, fixture.cache().stats().size());
        assertTrue(fixture.cache().findExact(new com.aihub.rag.cache.SemanticCache.Scope(
                corpus.kbId(), corpus.store().revision(corpus.kbId()),
                PROPERTIES.effectiveGateway().model()), question).isEmpty());
        assertEquals(new Counts(1, 1, 0, 1), fixture.counts().snapshot());
        return Map.of("fault", "生成桩先回调半句再抛异常；未使用真实TCP断流",
                "counts", fixture.counts().snapshot(), "cacheSizeAfterFailure", fixture.cache().stats().size(),
                "partialAnswerCached", false,
                "scope", "只验证RagChatService观察到异常后不回填，不证明全部网关截断路径");
    }

    private static Fixture fixture(Corpus corpus, boolean enabled, long embeddingDelay, long generationDelay) {
        Counters counts = new Counters();
        EmbeddingClient embedding = mock(EmbeddingClient.class);
        when(embedding.embed(anyList())).thenAnswer(call -> {
            counts.embedding.incrementAndGet();
            pause(embeddingDelay);
            List<String> texts = call.getArgument(0);
            float[][] vectors = new float[texts.size()][];
            for (int i = 0; i < texts.size(); i++) {
                Integer index = corpus.questionIndices().get(texts.get(i));
                if (index == null) throw new IllegalArgumentException("非预设问题: " + texts.get(i));
                vectors[i] = oneHot(index);
            }
            return vectors;
        });
        GatewayChatClient gateway = mock(GatewayChatClient.class);
        when(gateway.blocking(anyMap())).thenAnswer(call -> {
            counts.generation.incrementAndGet();
            pause(generationDelay);
            Map<String, Object> body = call.getArgument(0);
            List<?> messages = (List<?>) body.get("messages");
            Map<?, ?> user = (Map<?, ?>) messages.get(messages.size() - 1);
            String content = "受控合成答案：" + user.get("content") + "，参见[1]。";
            return JSON.valueToTree(Map.of("choices", List.of(Map.of("message", Map.of("content", content)))));
        });
        var cache = new InMemorySemanticCache(new SemanticCacheProperties(enabled, 0.92, 3600L, 256));
        RagChatService chat = new RagChatService(PROPERTIES, corpus.store(), embedding, corpus.vector(),
                corpus.keyword(), new RerankClient(PROPERTIES, JSON), gateway, JSON, cache) {
            @Override
            public RetrievalOutput retrieve(String kbId, String question, RetrievalMode mode, float[] vector) {
                counts.retrieval.incrementAndGet();
                return super.retrieve(kbId, question, mode, vector);
            }
        };
        return new Fixture(chat, cache, gateway, counts);
    }

    private static Corpus corpus() {
        InMemoryRagStore store = new InMemoryRagStore();
        InMemoryVectorStore vector = new InMemoryVectorStore();
        KeywordSearcher keyword = new KeywordSearcher();
        String kbId = store.createKb("缓存计数受控合成语料").id();
        String docId = store.createDoc(kbId, "controlled-corpus.md").id();
        List<String> questions = new ArrayList<>();
        List<Chunk> chunks = new ArrayList<>();
        Map<String, Integer> indices = new LinkedHashMap<>();
        Map<String, float[]> vectors = new LinkedHashMap<>();
        for (int i = 0; i < UNIQUE_QUESTIONS; i++) {
            String code = "P%03d".formatted(i + 1);
            String question = "配置项 " + code + " 的说明是什么？";
            String chunkId = "controlled-chunk-" + code;
            questions.add(question);
            indices.put(question, i);
            chunks.add(new Chunk(chunkId, docId, kbId, "controlled-corpus.md > " + code,
                    "配置项 " + code + " 是第 " + (i + 1) + " 号合成配置，用于比较固定重复请求下的缓存调用计数。"));
            vectors.put(chunkId, oneHot(i));
        }
        store.replaceDocChunks(chunks);
        store.setChunkCount(docId, chunks.size());
        vector.replaceDoc(kbId, docId, vectors);
        keyword.replaceDoc(kbId, docId, chunks, "controlled-corpus.md");
        store.updateDocStatus(docId, DocumentStatus.READY);
        return new Corpus(store, vector, keyword, kbId, List.copyOf(questions),
                Map.copyOf(indices), List.copyOf(chunks));
    }

    private static List<String> repeatedRequests(List<String> questions) {
        List<String> result = new ArrayList<>();
        for (int i = 0; i < REPETITIONS; i++) result.addAll(questions);
        return List.copyOf(result);
    }

    private static float[] oneHot(int index) {
        float[] vector = new float[UNIQUE_QUESTIONS];
        vector[index] = 1;
        return vector;
    }

    private static void pause(long millis) throws InterruptedException {
        if (millis > 0) Thread.sleep(millis);
    }

    private static Map<String, Object> percentiles(List<Long> values) {
        if (values.isEmpty()) return Map.of("count", 0);
        List<Long> sorted = values.stream().sorted().toList();
        return Map.of("count", values.size(), "p50", sorted.get((int) Math.ceil(0.50 * sorted.size()) - 1),
                "p95", sorted.get((int) Math.ceil(0.95 * sorted.size()) - 1));
    }

    private static String digest(RagAnswer answer) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(JSON.writeValueAsBytes(answer)));
    }

    private static Map<String, Object> environment() {
        return Map.of("javaVersion", System.getProperty("java.version"),
                "vmName", System.getProperty("java.vm.name"), "javaVendor", System.getProperty("java.vendor"),
                "osName", System.getProperty("os.name"), "osVersion", System.getProperty("os.version"),
                "osArch", System.getProperty("os.arch"),
                "availableProcessors", Runtime.getRuntime().availableProcessors(),
                "maxHeapBytes", Runtime.getRuntime().maxMemory());
    }

    private record Corpus(InMemoryRagStore store, InMemoryVectorStore vector, KeywordSearcher keyword,
                          String kbId, List<String> questions, Map<String, Integer> questionIndices, List<Chunk> chunks) { }

    private record Fixture(RagChatService chat, InMemorySemanticCache cache, GatewayChatClient gateway, Counters counts) { }

    private static final class Counters {
        final AtomicInteger embedding = new AtomicInteger();
        final AtomicInteger retrieval = new AtomicInteger();
        final AtomicInteger generation = new AtomicInteger();
        final AtomicInteger streams = new AtomicInteger();

        Counts snapshot() {
            return new Counts(embedding.get(), retrieval.get(), generation.get(), streams.get());
        }
    }

    private record Counts(int embedding, int retrieval, int generation, int streamAttempts) {
        Counts minus(Counts previous) {
            return new Counts(embedding - previous.embedding, retrieval - previous.retrieval,
                    generation - previous.generation, streamAttempts - previous.streamAttempts);
        }
    }
}
