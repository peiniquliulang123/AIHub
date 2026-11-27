package com.aihub.gateway.service;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Stream;

import com.aihub.gateway.config.GatewayProperties;
import com.aihub.gateway.exception.RateLimitException;
import com.aihub.gateway.exception.UpstreamException;
import com.aihub.gateway.ratelimit.RateLimiter;
import com.aihub.gateway.resilience.ProviderCircuitBreakers;
import com.aihub.gateway.usage.UsageEvent;
import com.aihub.gateway.usage.UsageRecorder;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.github.resilience4j.circuitbreaker.CallNotPermittedException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 模型网关核心：协议级转发。
 *
 * <p>请求流水线：
 * <pre>
 *   准入（model 校验 + apiKey/model 维度令牌桶限流）
 *     -> 主供应商（熔断保护 + 429/5xx 指数退避重试，尊重 Retry-After）
 *     -> 失败/熔断则按降级链切换备用供应商（模型名同步映射）
 *     -> 成功后记录用量（异步落盘）
 * </pre>
 *
 * <p>流式说明：重试/降级只发生在「首字节之前」——一旦开始向下游转发 chunk，
 * 上游再失败只能终止并返回错误（SSE 无法中途换上游）。
 */
@Service
public class OpenAiProxyService {

    private static final Logger log = LoggerFactory.getLogger(OpenAiProxyService.class);

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration REQUEST_TIMEOUT = Duration.ofMinutes(5);
    private static final int MAX_ATTEMPTS_PER_TARGET = 3;
    private static final long BACKOFF_BASE_MS = 500;
    private static final long BACKOFF_CAP_MS = 4000;

    /** SSE 泵线程池：流式转发期间阻塞读上游、阻塞写下游（W3 升级虚拟线程，需 JDK 21） */
    private final ExecutorService ssePump = Executors.newCachedThreadPool();

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(CONNECT_TIMEOUT)
            .build();

    private final GatewayProperties properties;
    private final ObjectMapper objectMapper;
    private final RateLimiter rateLimiter;
    private final ProviderCircuitBreakers circuitBreakers;
    private final UsageRecorder usageRecorder;

    public OpenAiProxyService(GatewayProperties properties, ObjectMapper objectMapper,
                              RateLimiter rateLimiter, ProviderCircuitBreakers circuitBreakers,
                              UsageRecorder usageRecorder) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.rateLimiter = rateLimiter;
        this.circuitBreakers = circuitBreakers;
        this.usageRecorder = usageRecorder;
    }

    // ---------------------------------------------------------------- 入口

    /** 阻塞模式：直接代理上游响应（含状态码） */
    public ResponseEntity<String> blockingChat(String apiKey, Map<String, Object> body) {
        admit(apiKey, body);
        long startNano = System.nanoTime();
        String model = modelName(body);

        for (UpstreamTarget target : resolveChain(body)) {
            Exception lastFailure = null;
            for (int attempt = 1; attempt <= MAX_ATTEMPTS_PER_TARGET; attempt++) {
                HttpResponse<String> resp;
                try {
                    resp = circuitBreakers.execute(target.providerId(), () -> {
                        try {
                            return httpClient.send(buildRequest(target, body), HttpResponse.BodyHandlers.ofString());
                        } catch (IOException | InterruptedException e) {
                            Thread.currentThread().interrupt(); // 对 InterruptedException 无害
                            throw new TransportException(e);
                        }
                    });
                } catch (CallNotPermittedException e) {
                    log.warn("[fallback] 供应商 {} 熔断开启，切换备用链路", target.providerId());
                    lastFailure = e;
                    break;
                } catch (TransportException e) {
                    Exception cause = (Exception) e.getCause();
                    if (cause instanceof InterruptedException) {
                        Thread.currentThread().interrupt();
                        throw new UpstreamException("upstream call interrupted", cause);
                    }
                    IOException ioe = (IOException) cause;
                    log.warn("[retry] 供应商 {} 网络异常（第 {}/{} 次）: {}",
                            target.providerId(), attempt, MAX_ATTEMPTS_PER_TARGET, ioe.getMessage());
                    if (attempt < MAX_ATTEMPTS_PER_TARGET) {
                        backoff(attempt, Optional.empty());
                        continue;
                    }
                    lastFailure = ioe;
                    break;
                }

                if (resp.statusCode() == 200) {
                    recordUsage(model, target.providerId(), 200, null, elapsedMs(startNano), extractTokens(resp.body()));
                    return ResponseEntity.status(resp.statusCode())
                            .contentType(MediaType.APPLICATION_JSON)
                            .body(resp.body());
                }
                if (isRetryable(resp.statusCode())) {
                    log.warn("[retry] 供应商 {} 返回 {}（第 {}/{} 次）",
                            target.providerId(), resp.statusCode(), attempt, MAX_ATTEMPTS_PER_TARGET);
                    if (attempt < MAX_ATTEMPTS_PER_TARGET) {
                        backoff(attempt, resp.headers().firstValue("Retry-After"));
                        continue;
                    }
                    lastFailure = new UpstreamException("upstream status " + resp.statusCode(), null);
                    break;
                }
                // 不可重试的 4xx（参数/鉴权错误）：原样透传给调用方
                recordUsage(model, target.providerId(), resp.statusCode(), null, elapsedMs(startNano), extractTokens(resp.body()));
                return ResponseEntity.status(resp.statusCode())
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(resp.body());
            }
            log.warn("[fallback] 供应商 {} 尝试耗尽，尝试备用链路", target.providerId());
        }
        throw new UpstreamException("all providers failed for model " + model, null);
    }

    /** 流式模式：返回 SseEmitter，后台泵完成「重试/降级 -> 转发」全流程 */
    public SseEmitter streamChat(String apiKey, Map<String, Object> body) {
        admit(apiKey, body);
        SseEmitter emitter = new SseEmitter(0L); // 不设超时，由链路自行结束
        emitter.onTimeout(emitter::complete);
        emitter.onError(t -> log.warn("sse emitter error: {}", t.getMessage()));
        ssePump.execute(() -> streamPipeline(body, emitter));
        return emitter;
    }

    // ---------------------------------------------------------------- 流式实现

    private void streamPipeline(Map<String, Object> body, SseEmitter emitter) {
        long startNano = System.nanoTime();
        String model = modelName(body);

        for (UpstreamTarget target : resolveChain(body)) {
            Exception lastFailure = null;
            for (int attempt = 1; attempt <= MAX_ATTEMPTS_PER_TARGET; attempt++) {
                HttpResponse<Stream<String>> resp;
                try {
                    resp = circuitBreakers.execute(target.providerId(), () -> {
                        try {
                            return httpClient.send(buildRequest(target, body), HttpResponse.BodyHandlers.ofLines());
                        } catch (IOException | InterruptedException e) {
                            Thread.currentThread().interrupt(); // 对 InterruptedException 无害
                            throw new TransportException(e);
                        }
                    });
                } catch (CallNotPermittedException e) {
                    log.warn("[fallback] 供应商 {} 熔断开启，切换备用链路", target.providerId());
                    lastFailure = e;
                    break;
                } catch (TransportException e) {
                    Exception cause = (Exception) e.getCause();
                    if (cause instanceof InterruptedException) {
                        Thread.currentThread().interrupt();
                        emitter.completeWithError(cause);
                        return;
                    }
                    IOException ioe = (IOException) cause;
                    log.warn("[retry] 供应商 {} 网络异常（第 {}/{} 次）: {}",
                            target.providerId(), attempt, MAX_ATTEMPTS_PER_TARGET, ioe.getMessage());
                    if (attempt < MAX_ATTEMPTS_PER_TARGET) {
                        backoff(attempt, Optional.empty());
                        continue;
                    }
                    lastFailure = ioe;
                    break;
                }

                if (resp.statusCode() == 200) {
                    pumpLines(resp.body(), emitter, model, target.providerId(), startNano);
                    return;
                }
                if (isRetryable(resp.statusCode())) {
                    log.warn("[retry] 供应商 {} 返回 {}（第 {}/{} 次）",
                            target.providerId(), resp.statusCode(), attempt, MAX_ATTEMPTS_PER_TARGET);
                    try (Stream<String> lines = resp.body()) {
                        lines.forEach(l -> { /* 丢弃错误响应体 */ });
                    }
                    if (attempt < MAX_ATTEMPTS_PER_TARGET) {
                        backoff(attempt, resp.headers().firstValue("Retry-After"));
                        continue;
                    }
                    lastFailure = new UpstreamException("upstream status " + resp.statusCode(), null);
                    break;
                }
                // 不可重试错误（如 401）：直接终止
                emitter.completeWithError(new UpstreamException(
                        "upstream status " + resp.statusCode(), null));
                return;
            }
            log.warn("[fallback] 供应商 {} 尝试耗尽，尝试备用链路", target.providerId());
        }
        emitter.completeWithError(new UpstreamException(
                "all providers failed for model " + model, null));
    }

    private void pumpLines(Stream<String> lines, SseEmitter emitter, String model,
                           String providerId, long startNano) {
        Long firstTokenMs = null;
        Integer inputTokens = null;
        Integer outputTokens = null;
        try (Stream<String> stream = lines) {
            for (Iterator<String> it = stream.iterator(); it.hasNext(); ) {
                String line = it.next();
                if (line.isBlank() || line.startsWith(":") || !line.startsWith("data:")) {
                    continue; // 空行 / SSE 注释行 / 非 data 行
                }
                String payload = line.substring("data:".length()).trim();
                if ("[DONE]".equals(payload)) {
                    // 透传结束标记再关流：OpenAI 兼容客户端依赖 [DONE] 判断流结束
                    emitter.send(SseEmitter.event().data("[DONE]"));
                    emitter.complete();
                    recordUsage(model, providerId, 200, firstTokenMs,
                            elapsedMs(startNano), new Integer[]{inputTokens, outputTokens});
                    return;
                }
                if (firstTokenMs == null) {
                    firstTokenMs = elapsedMs(startNano);
                }
                Integer[] tokens = extractTokens(payload);
                if (tokens[0] != null) {
                    inputTokens = tokens[0];
                }
                if (tokens[1] != null) {
                    outputTokens = tokens[1];
                }
                emitter.send(SseEmitter.event().data(payload));
            }
            // 上游结束但没有 [DONE]（异常情况）：也正常收尾
            emitter.complete();
            recordUsage(model, providerId, 200, firstTokenMs,
                    elapsedMs(startNano), new Integer[]{inputTokens, outputTokens});
        } catch (Exception e) {
            emitter.completeWithError(e);
        }
    }

    // ---------------------------------------------------------------- 准入与路由

    private void admit(String apiKey, Map<String, Object> body) {
        String model = modelName(body);
        var decision = rateLimiter.check(apiKey, model);
        if (!decision.allowed()) {
            throw new RateLimitException(decision.retryAfterSeconds());
        }
    }

    private String modelName(Map<String, Object> body) {
        Object modelObj = body.get("model");
        if (modelObj == null || modelObj.toString().isBlank()) {
            throw new UpstreamException("field 'model' is required", null);
        }
        return modelObj.toString();
    }

    /** 主供应商 + 降级链（模型名随目标供应商映射） */
    private List<UpstreamTarget> resolveChain(Map<String, Object> body) {
        String model = modelName(body);
        List<UpstreamTarget> chain = new ArrayList<>();

        String primaryId = properties.effectiveModelRouting().get(model);
        if (primaryId == null) {
            throw new UpstreamException("model not routed: " + model, null);
        }
        UpstreamTarget primary = buildTarget(primaryId, model);
        if (primary == null) {
            throw new UpstreamException(
                    "provider not configured: " + primaryId + "（请检查对应 API Key 环境变量）", null);
        }
        chain.add(primary);

        for (GatewayProperties.Fallback fb : properties.effectiveFallbacks()
                .getOrDefault(primaryId, List.of())) {
            UpstreamTarget fallback = buildTarget(fb.provider(), fb.model());
            if (fallback == null) {
                log.debug("[fallback] 备用供应商 {} 未配置（缺 API Key），跳过", fb.provider());
            } else {
                chain.add(fallback);
            }
        }
        return chain;
    }

    private UpstreamTarget buildTarget(String providerId, String model) {
        GatewayProperties.Provider provider = properties.effectiveProviders().get(providerId);
        if (provider == null || provider.baseUrl() == null
                || provider.apiKey() == null || provider.apiKey().isBlank()) {
            return null;
        }
        return new UpstreamTarget(providerId, provider.baseUrl(), provider.apiKey(), model);
    }

    // ---------------------------------------------------------------- HTTP 细节

    private HttpRequest buildRequest(UpstreamTarget target, Map<String, Object> originalBody) {
        Map<String, Object> body = new LinkedHashMap<>(originalBody);
        body.put("model", target.model()); // 降级时映射为目标供应商的模型名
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

    private boolean isRetryable(int statusCode) {
        return statusCode == 429 || statusCode == 500 || statusCode == 502
                || statusCode == 503 || statusCode == 504;
    }

    /** 指数退避：500ms * 2^n，上限 4s；上游给了 Retry-After 则取其小者 */
    private void backoff(int attempt, Optional<String> retryAfter) {
        long delay = Math.min(BACKOFF_CAP_MS, BACKOFF_BASE_MS * (1L << (attempt - 1)));
        if (retryAfter.isPresent()) {
            try {
                delay = Math.min(delay, Long.parseLong(retryAfter.get().trim()) * 1000);
            } catch (NumberFormatException ignore) {
                // Retry-After 非 HTTP-date/秒数格式则忽略
            }
        }
        try {
            Thread.sleep(delay);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new UpstreamException("backoff interrupted", e);
        }
    }

    private long elapsedMs(long startNano) {
        return (System.nanoTime() - startNano) / 1_000_000;
    }

    // ---------------------------------------------------------------- 用量

    /** 从响应体/SSE chunk 中提取 usage tokens；缺失返回 {null, null} */
    private Integer[] extractTokens(String json) {
        try {
            JsonNode root = objectMapper.readTree(json);
            JsonNode usage = root.path("usage");
            Integer in = usage.path("prompt_tokens").isInt() ? usage.path("prompt_tokens").asInt() : null;
            Integer out = usage.path("completion_tokens").isInt() ? usage.path("completion_tokens").asInt() : null;
            return new Integer[]{in, out};
        } catch (Exception e) {
            return new Integer[]{null, null};
        }
    }

    private void recordUsage(String model, String providerId, int status, Long firstTokenMs,
                             long totalMs, Integer[] tokens) {
        try {
            usageRecorder.record(new UsageEvent(java.time.Instant.now(), model, providerId,
                    status, firstTokenMs, totalMs, tokens[0], tokens[1]));
        } catch (Exception e) {
            log.warn("usage record failed: {}", e.getMessage());
        }
    }

    /** 上游调用目标：providerId + baseUrl + apiKey + 实际发送的模型名 */
    private record UpstreamTarget(String providerId, String baseUrl, String apiKey, String model) {
    }

    /** 打包受检异常以便穿过熔断器的 Supplier 接口；cause 必为 IOException/InterruptedException */
    private static final class TransportException extends RuntimeException {
        TransportException(Exception cause) {
            super(cause);
        }
    }
}
