package com.aihub.rag.chat;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.aihub.rag.cache.SemanticCache;

import com.aihub.rag.config.RagProperties;
import com.aihub.rag.embed.EmbeddingClient;
import com.aihub.rag.kb.Chunk;
import com.aihub.rag.kb.Document;
import com.aihub.rag.search.InMemoryVectorStore;
import com.aihub.rag.search.KeywordSearcher;
import com.aihub.rag.search.RrfMerger;
import com.aihub.rag.search.ScoredId;
import com.aihub.rag.search.VectorStore;
import com.aihub.rag.rerank.RerankClient;
import com.aihub.rag.store.InMemoryRagStore;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * RAG 对话编排：检索（双路召回 -> RRF -> Rerank）-> 提示词组装 -> 网关生成。
 *
 * <p>引用溯源：资料以 [n] 编号注入 system 提示词，答案中的 [n] 与 sources 列表一一对应；
 * SSE 模式先推 sources 事件（自定义事件名），再转发流式正文，最后 [DONE]。
 *
 * <p>检索模式（{@link RetrievalMode}）用于消融实验：FULL 为生产链路，
 * 其余模式用于对比「去掉某一级」的指标变化（W5 评测）。
 */
@Service
public class RagChatService {

    private static final int SNIPPET_CHARS = 200;

    private final RagProperties properties;
    private final InMemoryRagStore store;
    private final EmbeddingClient embeddingClient;
    private final VectorStore vectorStore;
    private final KeywordSearcher keywordSearcher;
    private final RerankClient rerankClient;
    private final GatewayChatClient gatewayChatClient;
    private final ObjectMapper objectMapper;
    private final SemanticCache cache;

    public RagChatService(RagProperties properties, InMemoryRagStore store,
                          EmbeddingClient embeddingClient, VectorStore vectorStore,
                          KeywordSearcher keywordSearcher, RerankClient rerankClient,
                          GatewayChatClient gatewayChatClient, ObjectMapper objectMapper, SemanticCache cache) {
        this.properties = properties;
        this.store = store;
        this.embeddingClient = embeddingClient;
        this.vectorStore = vectorStore;
        this.keywordSearcher = keywordSearcher;
        this.rerankClient = rerankClient;
        this.gatewayChatClient = gatewayChatClient;
        this.objectMapper = objectMapper;
        this.cache = cache;
    }

    // ---------------------------------------------------------------- 检索模式

    /** 消融实验用：FULL=完整链路；其余模式逐级去掉某一阶段 */
    public enum RetrievalMode {
        FULL, NO_RERANK, VECTOR_ONLY, BM25_ONLY
    }

    /** 引用溯源条目 */
    public record Source(int n, String docId, String docName, String titlePath, String snippet,
                         double rrfScore, Double rerankScore, Integer vectorRank, Integer keywordRank) {
    }

    /** 非流式回答 */
    public record RagAnswer(String answer, List<Source> sources) {
    }

    /** 检索输出：sources 用于提示词与溯源；rankedChunkIds 为完整有序命中列表（评测打分用） */
    public record RetrievalOutput(List<Source> sources, List<String> rankedChunkIds, boolean rerankApplied) {
    }

    public RagAnswer answer(String kbId, String question) {
        Prepared prepared = prepare(kbId, question);
        if (prepared.cached() != null) { return prepared.cached(); }
        RetrievalOutput retrieval = retrieve(kbId, question, RetrievalMode.FULL, prepared.vector());
        RagAnswer answer = answer(question, retrieval);
        remember(prepared, question, answer);
        return answer;
    }

    /** 评测复用同一次检索结果，避免答案与已评分的排序来自两次不同调用。 */
    public RagAnswer answer(String question, RetrievalOutput retrieval) {
        JsonNode root = gatewayChatClient.blocking(chatBody(question, retrieval.sources(), false));
        String content = root.path("choices").path(0).path("message").path("content").asText("");
        return new RagAnswer(content, retrieval.sources());
    }

    /** 流式回答：先推 sources 事件，再转发正文流（在调用方线程执行，会阻塞） */
    public void streamAnswer(String kbId, String question, SseEmitter emitter) throws java.io.IOException {
        Prepared prepared = prepare(kbId, question);
        if (prepared.cached() != null) {
            emitter.send(SseEmitter.event().name("sources").data(toJson(prepared.cached().sources())));
            emitter.send(SseEmitter.event().data(toJson(Map.of("object", "chat.completion.chunk",
                    "model", properties.effectiveGateway().model(), "choices", List.of(Map.of("index", 0,
                    "delta", Map.of("content", prepared.cached().answer())))))));
            emitter.send(SseEmitter.event().data("[DONE]"));
            emitter.complete();
            return;
        }
        RetrievalOutput retrieval = retrieve(kbId, question, RetrievalMode.FULL, prepared.vector());
        emitter.send(SseEmitter.event().name("sources").data(toJson(retrieval.sources())));

        StringBuilder collected = new StringBuilder();
        gatewayChatClient.streaming(chatBody(question, retrieval.sources(), true),
                payload -> {
                    try {
                        String delta = extractDeltaContent(payload);
                        if (delta != null) {
                            collected.append(delta);
                        }
                        emitter.send(SseEmitter.event().data(payload));
                    } catch (java.io.IOException e) {
                        throw new IllegalStateException(e);
                    }
                });
        // 只有上游完整结束才回填，异常流不会污染下一次问答。
        remember(prepared, question, new RagAnswer(collected.toString(), retrieval.sources()));
        emitter.send(SseEmitter.event().data("[DONE]"));
        emitter.complete();
    }

    private record Prepared(SemanticCache.Scope scope, float[] vector, RagAnswer cached) { }

    private Prepared prepare(String kbId, String question) {
        if (!cache.enabled()) { return new Prepared(null, null, null); }
        var scope = new SemanticCache.Scope(kbId, store.revision(kbId), properties.effectiveGateway().model());
        var exact = cache.findExact(scope, question);
        if (exact.isPresent()) { return new Prepared(scope, null, exact.get()); }
        float[] vector = embeddingClient.embed(List.of(question))[0];
        return new Prepared(scope, vector, cache.findSimilar(scope, question, vector).orElse(null));
    }

    private void remember(Prepared prepared, String question, RagAnswer answer) {
        if (prepared.scope() != null && prepared.scope().revision() == store.revision(prepared.scope().kbId())) {
            cache.put(prepared.scope(), question, prepared.vector(), answer);
        }
    }

    // ---------------------------------------------------------------- 检索编排（消融可插拔）

    public RetrievalOutput retrieve(String kbId, String question, RetrievalMode mode) {
        return retrieve(kbId, question, mode, null);
    }

    /** 支持预计算查询向量（评测时同一问题跨模式复用，省 3/4 embedding 调用） */
    public RetrievalOutput retrieve(String kbId, String question, RetrievalMode mode, float[] precomputedVec) {
        var rag = properties.effectiveRag();

        // 1) 双路召回：向量（语义）+ BM25（精确词）
        List<ScoredId> vectorHits = List.of();
        if (mode != RetrievalMode.BM25_ONLY) {
            float[] queryVec = precomputedVec != null ? precomputedVec
                    : embeddingClient.embed(List.of(question))[0];
            vectorHits = vectorStore.search(kbId, queryVec, rag.vectorTopK());
        }
        List<ScoredId> keywordHits = mode == RetrievalMode.VECTOR_ONLY
                ? List.of() : keywordSearcher.search(kbId, question, rag.keywordTopK());

        // 引用条数与评测窗口分离；过早截到 5 条会让 MRR@10 丢失第 6..10 名。
        int rankingSize = Math.max(10, Math.max(rag.rerankTopN(), rag.finalTopN()));

        // 2) 融合：VECTOR_ONLY/BM25_ONLY 直接用单路名次；否则 RRF
        List<ScoredId> mergedRanking;
        Map<String, RrfMerger.Merged> mergedMap = new LinkedHashMap<>();
        if (mode == RetrievalMode.VECTOR_ONLY || mode == RetrievalMode.BM25_ONLY) {
            mergedRanking = mode == RetrievalMode.VECTOR_ONLY ? vectorHits : keywordHits;
        } else {
            List<RrfMerger.Merged> merged = RrfMerger.merge(vectorHits, keywordHits,
                    rag.rrfK(), Math.max(rankingSize, Math.max(rag.vectorTopK(), rag.keywordTopK())));
            merged.forEach(m -> mergedMap.put(m.chunkId(), m));
            mergedRanking = merged.stream().map(RrfMerger.Merged::chunkId)
                    .map(id -> new ScoredId(id, mergedMap.get(id).rrfScore(), 0))
                    .toList();
            // 修正名次（RRF 排序后的名次）
            List<ScoredId> fixed = new ArrayList<>();
            int r = 1;
            for (ScoredId s : mergedRanking) {
                fixed.add(new ScoredId(s.id(), s.score(), r++));
            }
            mergedRanking = fixed;
        }

        // 3) 精排（仅 FULL；失败/未开通自动降级为融合排序）
        List<ScoredId> finalRanking = mergedRanking;
        boolean rerankApplied = false;
        if (mode == RetrievalMode.FULL) {
            List<RerankClient.DocPair> candidates = new ArrayList<>();
            for (ScoredId s : mergedRanking) {
                store.chunk(s.id()).ifPresent(c -> candidates.add(new RerankClient.DocPair(s.id(), c.text())));
            }
            var reranked = rerankClient.rerank(question, candidates, rankingSize);
            if (reranked.isPresent() && !reranked.get().isEmpty()) {
                finalRanking = reranked.get();
                rerankApplied = true;
            }
        }

        // 4) 组装输出
        List<Source> sources = buildSources(finalRanking, mergedMap, rerankApplied);
        List<String> rankedChunkIds = finalRanking.stream().map(ScoredId::id)
                .limit(Math.max(rag.finalTopN(), 10)) // 评测打分窗口（MRR@10）
                .toList();
        return new RetrievalOutput(sources, rankedChunkIds, rerankApplied);
    }

    private List<Source> buildSources(List<ScoredId> finalRanking, Map<String, RrfMerger.Merged> mergedMap,
                                      boolean rerankApplied) {
        var rag = properties.effectiveRag();
        List<Source> sources = new ArrayList<>();
        int n = 1;
        for (ScoredId hit : finalRanking) {
            if (n > rag.finalTopN()) {
                break;
            }
            Chunk chunk = store.chunk(hit.id()).orElse(null);
            if (chunk == null) {
                continue;
            }
            Document doc = store.doc(chunk.docId()).orElse(null);
            RrfMerger.Merged m = mergedMap.get(hit.id());
            double score = rerankApplied ? hit.score()
                    : (m != null ? m.rrfScore() : hit.score());
            sources.add(new Source(
                    n++,
                    chunk.docId(),
                    doc == null ? "" : doc.name(),
                    chunk.titlePath(),
                    snippet(chunk.text()),
                    score,
                    rerankApplied ? hit.score() : null,
                    m == null ? null : m.vectorRank(),
                    m == null ? null : m.keywordRank()));
        }
        return sources;
    }

    /** MCP 工具等外部调用方使用的精简检索接口：返回带编号的资料文本 */
    public String searchSnippets(String kbId, String query, int topN) {
        RetrievalOutput out = retrieve(kbId, query, RetrievalMode.FULL);
        StringBuilder sb = new StringBuilder();
        int n = 1;
        for (Source s : out.sources()) {
            if (n > topN) {
                break;
            }
            sb.append('[').append(n).append("] （").append(s.docName()).append(" | ")
                    .append(s.titlePath()).append("）\n").append(s.snippet()).append("\n\n");
            n++;
        }
        return sb.length() == 0 ? "知识库中未找到相关资料" : sb.toString();
    }

    // ---------------------------------------------------------------- 提示词与请求体

    private Map<String, Object> chatBody(String question, List<Source> sources, boolean stream) {
        StringBuilder sb = new StringBuilder();
        sb.append("你是企业知识库问答助手。请仅根据下面的资料回答用户问题，")
                .append("在引用资料处使用 [编号] 标注来源（如 [1]）；")
                .append("如果资料不足以回答，请直接回答\"资料中未提及\"，不要编造资料之外的内容。\n\n")
                .append("资料：\n");
        for (Source s : sources) {
            sb.append('[').append(s.n()).append("] （")
                    .append(s.docName()).append(" | ").append(s.titlePath()).append("）\n")
                    .append(s.snippet()).append("\n\n");
        }

        Map<String, Object> messageSystem = new LinkedHashMap<>();
        messageSystem.put("role", "system");
        messageSystem.put("content", sb.toString());
        Map<String, Object> messageUser = new LinkedHashMap<>();
        messageUser.put("role", "user");
        messageUser.put("content", question);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", properties.effectiveGateway().model());
        body.put("stream", stream);
        body.put("messages", List.of(messageSystem, messageUser));
        return body;
    }

    private String extractDeltaContent(String ssePayload) {
        try {
            JsonNode root = objectMapper.readTree(ssePayload);
            JsonNode content = root.path("choices").path(0).path("delta").path("content");
            return content.isMissingNode() ? null : content.asText();
        } catch (Exception e) {
            return null;
        }
    }

    private String snippet(String text) {
        String t = text.strip();
        return t.length() <= SNIPPET_CHARS ? t : t.substring(0, SNIPPET_CHARS) + "…";
    }

    private String toJson(Object sources) {
        try {
            return objectMapper.writeValueAsString(sources);
        } catch (Exception e) {
            return "[]";
        }
    }
}
