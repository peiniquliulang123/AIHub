package com.aihub.rag.chat;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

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

    public RagChatService(RagProperties properties, InMemoryRagStore store,
                          EmbeddingClient embeddingClient, VectorStore vectorStore,
                          KeywordSearcher keywordSearcher, RerankClient rerankClient,
                          GatewayChatClient gatewayChatClient, ObjectMapper objectMapper) {
        this.properties = properties;
        this.store = store;
        this.embeddingClient = embeddingClient;
        this.vectorStore = vectorStore;
        this.keywordSearcher = keywordSearcher;
        this.rerankClient = rerankClient;
        this.gatewayChatClient = gatewayChatClient;
        this.objectMapper = objectMapper;
    }

    /** 引用溯源条目 */
    public record Source(int n, String docId, String docName, String titlePath, String snippet,
                         double rrfScore, Double rerankScore, Integer vectorRank, Integer keywordRank) {
    }

    /** 非流式回答 */
    public record RagAnswer(String answer, List<Source> sources) {
    }

    public RagAnswer answer(String kbId, String question) {
        List<Source> sources = retrieve(kbId, question);
        JsonNode root = gatewayChatClient.blocking(chatBody(question, sources, false));
        String content = root.path("choices").path(0).path("message").path("content").asText("");
        return new RagAnswer(content, sources);
    }

    /** 流式回答：先推 sources 事件，再转发正文流（在调用方线程执行，会阻塞） */
    public void streamAnswer(String kbId, String question, SseEmitter emitter) throws java.io.IOException {
        List<Source> sources = retrieve(kbId, question);
        emitter.send(SseEmitter.event().name("sources").data(toJson(sources)));

        gatewayChatClient.streaming(chatBody(question, sources, true),
                payload -> {
                    try {
                        emitter.send(SseEmitter.event().data(payload));
                    } catch (java.io.IOException e) {
                        throw new IllegalStateException(e);
                    }
                });
        emitter.send(SseEmitter.event().data("[DONE]"));
        emitter.complete();
    }

    // ---------------------------------------------------------------- 检索编排

    private List<Source> retrieve(String kbId, String question) {
        var rag = properties.effectiveRag();

        // 1) 双路召回：向量（语义）+ BM25（精确词）
        float[] queryVec = embeddingClient.embed(List.of(question))[0];
        List<ScoredId> vectorHits = vectorStore.search(kbId, queryVec, rag.vectorTopK());
        List<ScoredId> keywordHits = keywordSearcher.search(kbId, question, rag.keywordTopK());

        // 2) RRF 融合（k=60，免归一化直接用名次融合）
        List<RrfMerger.Merged> merged = RrfMerger.merge(vectorHits, keywordHits,
                rag.rrfK(), Math.max(rag.rerankTopN(), rag.finalTopN()));

        // 3) 精排（失败/未开通自动降级为 RRF 排序）
        List<RerankClient.DocPair> candidates = new ArrayList<>();
        for (RrfMerger.Merged m : merged) {
            store.chunk(m.chunkId()).ifPresent(c -> candidates.add(new RerankClient.DocPair(m.chunkId(), c.text())));
        }
        List<ScoredId> finalHits = rerankClient.rerank(question, candidates, rag.rerankTopN())
                .orElseGet(() -> {
                    List<ScoredId> fallback = new ArrayList<>();
                    int rank = 1;
                    for (RrfMerger.Merged m : merged) {
                        fallback.add(new ScoredId(m.chunkId(), m.rrfScore(), rank++));
                    }
                    return fallback;
                });

        // 4) 组装 sources（带各路名次与得分，便于观测检索质量）
        Map<String, RrfMerger.Merged> mergedMap = new LinkedHashMap<>();
        merged.forEach(m -> mergedMap.put(m.chunkId(), m));

        List<Source> sources = new ArrayList<>();
        int n = 1;
        for (ScoredId hit : finalHits) {
            if (n > rag.finalTopN()) {
                break;
            }
            Chunk chunk = store.chunk(hit.id()).orElse(null);
            if (chunk == null) {
                continue;
            }
            Document doc = store.doc(chunk.docId()).orElse(null);
            RrfMerger.Merged m = mergedMap.get(hit.id());
            sources.add(new Source(
                    n++,
                    chunk.docId(),
                    doc == null ? "" : doc.name(),
                    chunk.titlePath(),
                    snippet(chunk.text()),
                    m == null ? hit.score() : m.rrfScore(),
                    hit.score(),
                    m == null ? null : m.vectorRank(),
                    m == null ? null : m.keywordRank()));
        }
        return sources;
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

    private String snippet(String text) {
        String t = text.strip();
        return t.length() <= SNIPPET_CHARS ? t : t.substring(0, SNIPPET_CHARS) + "…";
    }

    private String toJson(List<Source> sources) {
        try {
            return objectMapper.writeValueAsString(sources);
        } catch (Exception e) {
            return "[]";
        }
    }
}
