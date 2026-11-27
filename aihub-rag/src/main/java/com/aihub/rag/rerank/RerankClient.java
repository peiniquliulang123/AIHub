package com.aihub.rag.rerank;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import com.aihub.rag.config.RagProperties;
import com.aihub.rag.search.ScoredId;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.stereotype.Component;

/**
 * Reranker 精排客户端：DashScope gte-rerank-v2（cross-encoder，逐对打分，精度高于向量召回）。
 *
 * <p>降级策略：模型未开通 / 调用失败 / 超时时返回 Optional.empty()，
 * 上层自动退回 RRF 排序——检索链路永不因精排失败而中断。
 * 延迟与候选数线性相关，因此只对 RRF 融合后的 topN 候选精排。
 */
@Component
public class RerankClient {

    private static final Logger log = LoggerFactory.getLogger(RerankClient.class);
    private static final int MAX_ATTEMPTS = 2;

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    private final RagProperties properties;
    private final ObjectMapper objectMapper;

    public RerankClient(RagProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
    }

    /** 候选文档对：chunkId + 原文（rerank 返回 index，按位置映射回 chunkId） */
    public record DocPair(String chunkId, String text) {
    }

    public Optional<List<ScoredId>> rerank(String query, List<DocPair> docs, int topN) {
        var ds = properties.effectiveDashscope();
        if (!Boolean.TRUE.equals(ds.rerankEnabled()) || ds.apiKey() == null || ds.apiKey().isBlank()
                || docs.isEmpty()) {
            return Optional.empty();
        }
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("model", ds.rerankModel());
                body.put("input", Map.of("query", query,
                        "documents", docs.stream().map(DocPair::text).toList()));
                body.put("parameters", Map.of("return_documents", false, "top_n", topN));
                HttpRequest request = HttpRequest.newBuilder()
                        .uri(URI.create(ds.rerankBaseUrl()))
                        .timeout(Duration.ofSeconds(15))
                        .header("Content-Type", "application/json")
                        .header("Authorization", "Bearer " + ds.apiKey())
                        .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                        .build();
                HttpResponse<String> resp =
                        httpClient.send(request, HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() == 200) {
                    return Optional.of(parse(resp.body(), docs));
                }
                if (resp.statusCode() == 429 && attempt < MAX_ATTEMPTS) {
                    Thread.sleep(1500);
                    continue;
                }
                log.warn("[degrade] rerank 返回 {}，退回 RRF 排序（如需精排请开通模型 {}）",
                        resp.statusCode(), ds.rerankModel());
                return Optional.empty();
            } catch (IOException e) {
                log.warn("[degrade] rerank 网络异常: {}，退回 RRF 排序", e.getMessage());
                return Optional.empty();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return Optional.empty();
            }
        }
        return Optional.empty();
    }

    private List<ScoredId> parse(String json, List<DocPair> docs) {
        try {
            JsonNode results = objectMapper.readTree(json).path("output").path("results");
            List<ScoredId> out = new ArrayList<>();
            int rank = 1;
            for (JsonNode item : results) {
                int index = item.path("index").asInt();
                if (index < 0 || index >= docs.size()) {
                    continue;
                }
                out.add(new ScoredId(docs.get(index).chunkId(),
                        item.path("relevance_score").asDouble(), rank++));
            }
            return out;
        } catch (IOException e) {
            log.warn("[degrade] rerank 响应解析失败，退回 RRF 排序");
            return List.of();
        }
    }
}
