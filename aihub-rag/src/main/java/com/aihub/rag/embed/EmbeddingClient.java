package com.aihub.rag.embed;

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

import com.aihub.rag.config.RagProperties;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.stereotype.Component;

/**
 * Embedding 客户端：DashScope OpenAI 兼容接口（/compatible-mode/v1/embeddings）。
 * 批量 ≤ embeddingBatchSize；429/5xx 指数退避重试。
 */
@Component
public class EmbeddingClient {

    private static final Logger log = LoggerFactory.getLogger(EmbeddingClient.class);
    private static final int MAX_ATTEMPTS = 3;

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    private final RagProperties properties;
    private final ObjectMapper objectMapper;

    public EmbeddingClient(RagProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
    }

    /** 按输入顺序返回向量 */
    public float[][] embed(List<String> texts) {
        return embed(texts, Duration.ofSeconds(30), MAX_ATTEMPTS);
    }

    /** Bounded calls for optional conversation recall/maintenance; the ingestion defaults remain unchanged. */
    public float[][] embed(List<String> texts, Duration timeout, int maxAttempts) {
        if (timeout == null || timeout.isNegative() || timeout.isZero() || maxAttempts < 1) {
            throw new IllegalArgumentException("Invalid embedding timeout/attempts");
        }
        int batch = properties.effectiveRag().embeddingBatchSize();
        float[][] out = new float[texts.size()][];
        for (int from = 0; from < texts.size(); from += batch) {
            List<String> sub = texts.subList(from, Math.min(from + batch, texts.size()));
            float[][] part = embedBatch(sub, timeout, maxAttempts);
            System.arraycopy(part, 0, out, from, part.length);
        }
        return out;
    }

    private float[][] embedBatch(List<String> texts, Duration timeout, int maxAttempts) {
        var ds = properties.effectiveDashscope();
        if (ds.apiKey() == null || ds.apiKey().isBlank()) {
            throw new IllegalStateException("DASHSCOPE_API_KEY 未配置，无法向量化");
        }
        String url = ds.baseUrl() + "/compatible-mode/v1/embeddings";

        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("model", ds.embeddingModel());
            body.put("input", texts);
            if (ds.embeddingDimensions() != null) {
                body.put("dimensions", ds.embeddingDimensions());
            }
            try {
                HttpRequest request = HttpRequest.newBuilder()
                        .uri(URI.create(url))
                        .timeout(timeout)
                        .header("Content-Type", "application/json")
                        .header("Authorization", "Bearer " + ds.apiKey())
                        .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                        .build();
                HttpResponse<String> resp =
                        httpClient.send(request, HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() == 200) {
                    return parse(resp.body(), texts.size());
                }
                if (resp.statusCode() == 429 || resp.statusCode() >= 500) {
                    if (attempt < maxAttempts) {
                        log.warn("[retry] embedding 返回 {}（第 {}/{} 次）", resp.statusCode(), attempt, maxAttempts);
                        sleep(attempt);
                        continue;
                    }
                    throw new IllegalStateException("embedding 重试耗尽 status=" + resp.statusCode());
                }
                throw new IllegalStateException("embedding 失败 status=" + resp.statusCode() + " body=" + resp.body());
            } catch (IOException | InterruptedException e) {
                if (e instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                if (attempt < maxAttempts) {
                    sleep(attempt);
                    continue;
                }
                throw new IllegalStateException("embedding 网络异常", e);
            }
        }
        throw new IllegalStateException("embedding 重试耗尽");
    }

    private float[][] parse(String json, int expected) {
        try {
            JsonNode root = objectMapper.readTree(json);
            JsonNode data = root.path("data");
            if (!data.isArray() || data.size() != expected) {
                throw new IllegalStateException("embedding 返回数量不符: " + data.size() + "/" + expected);
            }
            float[][] out = new float[expected][];
            for (JsonNode item : data) {
                int index = item.path("index").asInt();
                JsonNode arr = item.path("embedding");
                float[] vec = new float[arr.size()];
                for (int i = 0; i < arr.size(); i++) {
                    vec[i] = (float) arr.get(i).asDouble();
                }
                out[index] = vec;
            }
            for (float[] v : out) {
                if (v == null) {
                    throw new IllegalStateException("embedding 返回缺失 index");
                }
            }
            return out;
        } catch (IOException e) {
            throw new IllegalStateException("embedding 响应解析失败", e);
        }
    }

    private void sleep(int attempt) {
        try {
            Thread.sleep(1000L * (1L << (attempt - 1)));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("embedding backoff interrupted", e);
        }
    }
}
