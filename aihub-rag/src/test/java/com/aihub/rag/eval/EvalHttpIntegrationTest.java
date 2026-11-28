package com.aihub.rag.eval;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * 真 HTTP + 入库/索引/检索/异步评测；仅模型端点用本地协议桩。
 * 验证请求契约和结果完整性，不证明真实模型质量或网关治理。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class EvalHttpIntegrationTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final AtomicInteger EMBEDDING_CALLS = new AtomicInteger();
    private static final HttpServer UPSTREAM = upstream();
    private final HttpClient client = HttpClient.newHttpClient();

    @LocalServerPort
    private int port;

    @DynamicPropertySource
    static void endpoints(DynamicPropertyRegistry registry) {
        String base = "http://127.0.0.1:" + UPSTREAM.getAddress().getPort();
        registry.add("aihub.rag.gateway.base-url", () -> base);
        registry.add("aihub.rag.gateway.api-key", () -> "fixture");
        registry.add("aihub.rag.dashscope.base-url", () -> base);
        registry.add("aihub.rag.dashscope.api-key", () -> "fixture");
        registry.add("aihub.rag.dashscope.rerank-base-url", () -> base + "/rerank");
        registry.add("aihub.rag.dashscope.rerank-enabled", () -> true);
        registry.add("aihub.rag.api-keys[0]", () -> "fixture-inbound");
    }

    private static HttpServer upstream() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", exchange -> {
                JsonNode body = JSON.readTree(exchange.getRequestBody());
                Object response;
                String path = exchange.getRequestURI().getPath();
                if (path.endsWith("/embeddings")) {
                    EMBEDDING_CALLS.incrementAndGet();
                    List<Object> data = new ArrayList<>();
                    for (int i = 0; i < body.path("input").size(); i++) {
                        data.add(Map.of("index", i, "embedding", List.of(1.0, 0.0, 0.0)));
                    }
                    response = Map.of("data", data);
                } else if (path.equals("/rerank")) {
                    List<Object> results = new ArrayList<>();
                    int count = Math.min(body.path("parameters").path("top_n").asInt(),
                            body.path("input").path("documents").size());
                    for (int i = 0; i < count; i++) {
                        results.add(Map.of("index", i, "relevance_score", 1.0 / (i + 1)));
                    }
                    response = Map.of("output", Map.of("results", results));
                } else if (path.equals("/v1/chat/completions")) {
                    String prompt = body.path("messages").path(0).path("content").asText();
                    String text = prompt.contains("评测裁判") ? "{\"correct\":true}"
                            : prompt.contains("生成一个用户") ? "1. “E203 告警如何处理？”"
                            : "检查冷却水泵并遵循运维规程。[1]";
                    response = Map.of("choices", List.of(Map.of("message", Map.of("content", text))));
                } else {
                    exchange.sendResponseHeaders(404, -1);
                    exchange.close();
                    return;
                }
                byte[] bytes = JSON.writeValueAsBytes(response);
                exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
                exchange.close();
            });
            server.start();
            return server;
        } catch (IOException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    @AfterAll
    static void stopUpstream() {
        UPSTREAM.stop(0);
    }

    private JsonNode request(String method, String path, Object body) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .timeout(Duration.ofSeconds(10)).header("Authorization", "Bearer fixture-inbound");
        if (body == null) {
            builder.GET();
        } else {
            builder.header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(body)));
        }
        HttpResponse<String> response = client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).withFailMessage(response.body()).isBetween(200, 299);
        return JSON.readTree(response.body());
    }

    private JsonNode waitStatus(String path, String expected, String pending) {
        final JsonNode[] last = new JsonNode[1];
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
            last[0] = request("GET", path, null);
            assertThat(last[0].path("status").asText()).isIn(expected, pending);
            assertThat(last[0].path("status").asText()).isEqualTo(expected);
        });
        return last[0];
    }

    @Test
    void sampleCorpusGeneratesDatasetAndFourModeReportOverHttp() throws Exception {
        String kb = request("POST", "/v1/kb", Map.of("name", "离线协议验收")).path("id").asText();
        Path samples = Path.of("..", "docs", "sample");
        int chunkCount = 0;
        try (var paths = Files.list(samples)) {
            for (Path sample : paths.filter(p -> p.toString().endsWith(".md")).sorted().toList()) {
                JsonNode doc = request("POST", "/v1/kb/" + kb + "/documents/text",
                        Map.of("title", sample.getFileName().toString(), "content", Files.readString(sample, StandardCharsets.UTF_8)));
                JsonNode ready = waitStatus("/v1/kb/" + kb + "/documents/" + doc.path("id").asText(), "READY", "INDEXING");
                chunkCount += ready.path("chunkCount").asInt();
            }
        }
        assertThat(chunkCount).isPositive();
        String eval = "/v1/kb/" + kb + "/eval";
        request("POST", eval + "/dataset/generate", Map.of("questionsPerChunk", 1));
        JsonNode dataset = waitStatus(eval + "/dataset", "READY", "GENERATING");
        int cases = dataset.path("cases").size();
        assertThat(cases).isPositive().isLessThanOrEqualTo(chunkCount);
        assertThat(dataset.path("targetSize").asInt()).isEqualTo(cases);
        for (JsonNode tc : dataset.path("cases")) {
            assertThat(tc.path("goldenChunkIds").size()).isEqualTo(1);
            assertThat(tc.path("question").asText()).isEqualTo("E203 告警如何处理？");
        }
        int before = EMBEDDING_CALLS.get();
        JsonNode run = request("POST", eval + "/run", Map.of("modes",
                List.of("FULL", "NO_RERANK", "VECTOR_ONLY", "BM25_ONLY"), "judge", true));
        JsonNode report = waitStatus(eval + "/runs/" + run.path("runId").asText(), "FINISHED", "RUNNING");
        assertThat(EMBEDDING_CALLS.get() - before).isEqualTo(cases);
        assertThat(report.path("report").size()).isEqualTo(4);
        for (String mode : List.of("FULL", "NO_RERANK", "VECTOR_ONLY", "BM25_ONLY")) {
            JsonNode metrics = report.path("report").path(mode);
            assertThat(metrics.path("caseCount").asInt()).isEqualTo(cases);
            assertThat(metrics.path("recallAt5").asDouble()).isBetween(0.0, 1.0);
            assertThat(metrics.path("mrr10").asDouble()).isBetween(0.0, 1.0);
            if (mode.equals("FULL")) {
                assertThat(metrics.path("answerAccuracy").asDouble()).isEqualTo(1.0);
                assertThat(metrics.path("rerankAppliedCount").asInt()).isEqualTo(cases);
            } else {
                assertThat(metrics.path("answerAccuracy").isNull()).isTrue();
                assertThat(metrics.path("rerankAppliedCount").asInt()).isZero();
            }
        }
        assertThat(request("GET", eval + "/runs", null).size()).isEqualTo(1);
    }

    @Test
    void emptyCorpusGenerationTerminatesWithFailure() throws Exception {
        String kb = request("POST", "/v1/kb", Map.of("name", "空语料")).path("id").asText();
        String eval = "/v1/kb/" + kb + "/eval";
        request("POST", eval + "/dataset/generate", Map.of("questionsPerChunk", 1));
        JsonNode failed = waitStatus(eval + "/dataset", "FAILED", "GENERATING");
        assertThat(failed.path("cases").size()).isZero();
        assertThat(failed.path("error").asText()).isNotBlank();
    }

    @Test
    void invalidModeAndMissingDatasetReturnActionableClientErrors() throws Exception {
        String kb = request("POST", "/v1/kb", Map.of("name", "非法请求验收")).path("id").asText();
        String path = "http://localhost:" + port + "/v1/kb/" + kb + "/eval/run";
        for (String mode : List.of("UNKNOWN", "FULL")) {
            HttpRequest req = HttpRequest.newBuilder(URI.create(path))
                    .header("Authorization", "Bearer fixture-inbound")
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"modes\":[\"" + mode + "\"]}")).build();
            HttpResponse<String> response = client.send(req, HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).isEqualTo(mode.equals("UNKNOWN") ? 400 : 409);
            assertThat(JSON.readTree(response.body()).path("error").asText()).isNotBlank();
        }
    }
}
