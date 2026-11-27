package com.aihub.gateway.service;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Stream;

import com.aihub.gateway.config.GatewayProperties;
import com.aihub.gateway.exception.UpstreamException;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 模型网关核心：协议级转发。
 *
 * <p>- 路由：按请求体的 model 字段查路由表，定位供应商（baseUrl + apiKey）
 * <p>- 阻塞模式：转发上游 JSON，保留上游状态码
 * <p>- 流式模式：后台线程逐行读上游 SSE，转发 "data: ..." 载荷，[DONE] 时结束；
 *   空行与注释行（":" 开头）直接丢弃
 *
 * <p>TODO(W2)：JDK 21 就绪后，SSE 泵切换为虚拟线程
 * （{@code Thread.ofVirtual()}），并接入令牌桶限流与熔断降级。
 */
@Service
public class OpenAiProxyService {

    private static final Logger log = LoggerFactory.getLogger(OpenAiProxyService.class);

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration REQUEST_TIMEOUT = Duration.ofMinutes(5);

    /** SSE 泵线程池：流式转发期间阻塞读上游、阻塞写下游 */
    private final ExecutorService ssePump = Executors.newCachedThreadPool();

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(CONNECT_TIMEOUT)
            .build();

    private final GatewayProperties properties;
    private final ObjectMapper objectMapper;

    public OpenAiProxyService(GatewayProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
    }

    /** 阻塞模式：直接代理上游响应（含状态码） */
    public ResponseEntity<String> blockingChat(Map<String, Object> body) {
        UpstreamTarget target = resolveTarget(body);
        HttpRequest request = buildRequest(target, body);
        try {
            HttpResponse<String> resp =
                    httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            return ResponseEntity.status(resp.statusCode())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(resp.body());
        } catch (IOException e) {
            throw new UpstreamException("upstream call failed: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new UpstreamException("upstream call interrupted", e);
        }
    }

    /** 流式模式：返回 SseEmitter，后台泵转发上游事件 */
    public SseEmitter streamChat(Map<String, Object> body) {
        UpstreamTarget target = resolveTarget(body);
        HttpRequest request = buildRequest(target, body);

        SseEmitter emitter = new SseEmitter(0L); // 不设超时，由链路自行结束
        emitter.onTimeout(emitter::complete);
        emitter.onError(t -> log.warn("sse emitter error: {}", t.getMessage()));

        ssePump.execute(() -> pumpSse(request, emitter));
        return emitter;
    }

    private void pumpSse(HttpRequest request, SseEmitter emitter) {
        try {
            HttpResponse<Stream<String>> resp =
                    httpClient.send(request, HttpResponse.BodyHandlers.ofLines());

            if (resp.statusCode() != 200) {
                String errorBody;
                try (Stream<String> lines = resp.body()) {
                    errorBody = lines.reduce("", (a, b) -> a + b);
                }
                emitter.completeWithError(new UpstreamException(
                        "upstream status " + resp.statusCode() + ": " + errorBody, null));
                return;
            }

            try (Stream<String> lines = resp.body()) {
                for (Iterator<String> it = lines.iterator(); it.hasNext(); ) {
                    String line = it.next();
                    if (line.isBlank() || line.startsWith(":") || !line.startsWith("data:")) {
                        continue; // 空行 / SSE 注释行 / 非 data 行
                    }
                    String payload = line.substring("data:".length()).trim();
                    if ("[DONE]".equals(payload)) {
                        // 透传结束标记再关流：OpenAI 兼容客户端依赖 [DONE] 判断流结束
                        emitter.send(SseEmitter.event().data("[DONE]"));
                        emitter.complete();
                        return;
                    }
                    emitter.send(SseEmitter.event().data(payload));
                }
                // 上游结束但没有 [DONE]（异常情况）：也正常收尾
                emitter.complete();
            }
        } catch (Exception e) {
            emitter.completeWithError(e);
        }
    }

    private HttpRequest buildRequest(UpstreamTarget target, Map<String, Object> body) {
        String json;
        try {
            json = objectMapper.writeValueAsString(body);
        } catch (IOException e) {
            throw new UpstreamException("serialize request body failed", e);
        }
        return HttpRequest.newBuilder()
                .uri(URI.create(target.baseUrl() + "/chat/completions"))
                .timeout(REQUEST_TIMEOUT)
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + target.apiKey())
                .POST(HttpRequest.BodyPublishers.ofString(json))
                .build();
    }

    private UpstreamTarget resolveTarget(Map<String, Object> body) {
        Object modelObj = body.get("model");
        if (modelObj == null || modelObj.toString().isBlank()) {
            throw new UpstreamException("field 'model' is required", null);
        }
        String model = modelObj.toString();

        String providerId = properties.effectiveModelRouting().get(model);
        if (providerId == null) {
            throw new UpstreamException("model not routed: " + model, null);
        }

        GatewayProperties.Provider provider = properties.effectiveProviders().get(providerId);
        if (provider == null || provider.baseUrl() == null
                || provider.apiKey() == null || provider.apiKey().isBlank()) {
            throw new UpstreamException(
                    "provider not configured: " + providerId + "（请检查对应 API Key 环境变量）", null);
        }
        return new UpstreamTarget(provider.baseUrl(), provider.apiKey());
    }

    /** 上游调用目标：baseUrl + apiKey */
    private record UpstreamTarget(String baseUrl, String apiKey) {
    }
}
