package com.aihub.rag.chat;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Iterator;
import java.util.Map;
import java.util.function.Consumer;
import java.util.stream.Stream;

import com.aihub.rag.config.RagProperties;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.stereotype.Component;

/**
 * 网关对话客户端：所有生成请求统一经 aihub-gateway（限流/熔断/计量在网关侧生效）。
 */
@Component
public class GatewayChatClient {

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    private final RagProperties properties;
    private final ObjectMapper objectMapper;

    public GatewayChatClient(RagProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
    }

    /** 非流式对话，返回完整响应 JSON */
    public JsonNode blocking(Map<String, Object> body) {
        return blocking(body, Duration.ofSeconds(120));
    }

    /** A caller such as memory maintenance can impose a smaller request deadline. */
    public JsonNode blocking(Map<String, Object> body, Duration timeout) {
        try {
            HttpRequest request = newRequestBuilder(body, timeout)
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                    .build();
            HttpResponse<String> resp =
                    httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) {
                throw new IllegalStateException(
                        "网关调用失败 status=" + resp.statusCode() + " body=" + resp.body());
            }
            return objectMapper.readTree(resp.body());
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw new IllegalStateException("网关调用网络异常", e);
        }
    }

    /** 流式对话：在调用线程内逐 chunk 回调 data 载荷；[DONE] 不回调，由调用方收尾 */
    public void streaming(Map<String, Object> body, Consumer<String> onData) {
        try {
            HttpRequest request = newRequestBuilder(body, Duration.ofMinutes(5))
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                    .build();
            HttpResponse<Stream<String>> resp =
                    httpClient.send(request, HttpResponse.BodyHandlers.ofLines());
            if (resp.statusCode() != 200) {
                StringBuilder errorBody = new StringBuilder();
                try (Stream<String> lines = resp.body()) {
                    lines.forEach(errorBody::append);
                }
                throw new IllegalStateException(
                        "网关流式调用失败 status=" + resp.statusCode() + " body=" + errorBody);
            }
            try (Stream<String> lines = resp.body()) {
                for (Iterator<String> it = lines.iterator(); it.hasNext(); ) {
                    String line = it.next();
                    if (line.isBlank() || !line.startsWith("data:")) {
                        continue;
                    }
                    String payload = line.substring("data:".length()).trim();
                    if ("[DONE]".equals(payload)) {
                        return;
                    }
                    onData.accept(payload);
                }
                throw new IllegalStateException("网关流式响应未收到 [DONE]，答案不完整");
            }
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw new IllegalStateException("网关流式调用异常", e);
        }
    }

    private HttpRequest.Builder newRequestBuilder(Map<String, Object> body, Duration timeout) {
        var gateway = properties.effectiveGateway();
        return HttpRequest.newBuilder()
                .uri(URI.create(gateway.baseUrl() + "/v1/chat/completions"))
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + gateway.apiKey());
    }
}
