package com.aihub.rag.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * 运行时 HTTP 端到端：真实入库/建库、真实状态轮询、真实审批回调。
 *
 * <p>模型端点仍是本地协议桩（按请求内容返回计划 / 工具调用 / 最终答案），
 * 因此验证的是<b>运行时与接口契约</b>，不是模型质量。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class RuntimeHttpIntegrationTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpServer UPSTREAM = upstream();
    private static final String KEY = "runtime-fixture";

    private final HttpClient client = HttpClient.newHttpClient();

    @LocalServerPort
    private int port;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        String base = "http://127.0.0.1:" + UPSTREAM.getAddress().getPort();
        registry.add("aihub.rag.gateway.base-url", () -> base);
        registry.add("aihub.rag.gateway.api-key", () -> "fixture");
        registry.add("aihub.rag.dashscope.base-url", () -> base);
        registry.add("aihub.rag.dashscope.api-key", () -> "fixture");
        registry.add("aihub.rag.dashscope.rerank-enabled", () -> false);
        registry.add("aihub.rag.api-keys[0]", () -> KEY);
        registry.add("aihub.runtime.store-dir", () -> "target/runtime-it");
        registry.add("aihub.runtime.mcp-tools", () -> "false");
    }

    /** 协议桩：按请求内容决定返回计划、工具调用还是最终答案。 */
    private static HttpServer upstream() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", exchange -> {
                JsonNode body = JSON.readTree(exchange.getRequestBody());
                List<JsonNode> messages = new ArrayList<>();
                body.path("messages").forEach(messages::add);
                String first = messages.isEmpty() ? "" : messages.get(0).path("content").asText();
                JsonNode last = messages.isEmpty() ? null : messages.get(messages.size() - 1);
                String lastRole = last == null ? "" : last.path("role").asText();
                String question = "";
                for (JsonNode m : messages) {
                    if ("user".equals(m.path("role").asText())) {
                        question = m.path("content").asText();
                    }
                }
                Object reply;
                if (first.contains("任务规划器")) {
                    reply = text("{\"steps\":[{\"goal\":\"执行用户请求\",\"tool\":null}]}");
                } else if ("tool".equals(lastRole)) {
                    // 把工具结果带进最终答案，测试就能从 HTTP 响应里断言写操作真的发生了
                    reply = text("完成，工具返回：" + last.path("content").asText());
                } else if (question.contains("工单")) {
                    reply = toolCall("c1", "create_ticket",
                            "{\"title\":\"磁盘告警待处理\",\"severity\":\"high\"}");
                } else if (question.contains("算")) {
                    reply = toolCall("c1", "calculator", "{\"expression\":\"6*7\"}");
                } else {
                    reply = text("直接回答，无需工具");
                }
                byte[] data = JSON.writeValueAsBytes(reply);
                exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
                exchange.sendResponseHeaders(200, data.length);
                exchange.getResponseBody().write(data);
                exchange.close();
            });
            server.start();
            return server;
        } catch (IOException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private static Map<String, Object> text(String content) {
        return Map.of("choices", List.of(Map.of("message", Map.of("role", "assistant",
                "content", content))));
    }

    private static Map<String, Object> toolCall(String id, String name, String args) {
        Map<String, Object> function = new LinkedHashMap<>();
        function.put("name", name);
        function.put("arguments", args);
        Map<String, Object> call = new LinkedHashMap<>();
        call.put("id", id);
        call.put("type", "function");
        call.put("function", function);
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", "assistant");
        message.put("content", "");
        message.put("tool_calls", List.of(call));
        return Map.of("choices", List.of(Map.of("message", message)));
    }

    @AfterAll
    static void stop() {
        UPSTREAM.stop(0);
    }

    // ---------------------------------------------------------------- 用例

    @Test
    void runCompletesEndToEndWithToolCallAndBudgetUsage() throws Exception {
        String kbId = createKb("运行时验证库");
        String runId = submit(kbId, "算一下 6 乘 7");

        JsonNode run = awaitState(runId, "SUCCEEDED");
        assertThat(run.path("answer").asText()).contains("= 42");
        assertThat(run.path("toolCalls").asInt()).isEqualTo(1);
        assertThat(run.path("plan")).hasSize(1);
        assertThat(run.path("messagesCount").asInt()).isGreaterThanOrEqualTo(4);
        assertThat(run.path("budget").path("maxToolCalls").asInt()).isGreaterThan(0);

        JsonNode tools = json(get("/v1/runtime/tools"));
        boolean sawTicket = false;
        boolean sawCalculator = false;
        for (JsonNode tool : tools) {
            if ("create_ticket".equals(tool.path("name").asText())) {
                sawTicket = true;
                assertThat(tool.path("approvalRequired").asBoolean()).isTrue();
                assertThat(tool.path("sideEffect").asBoolean()).isTrue();
            }
            if ("calculator".equals(tool.path("name").asText())) {
                sawCalculator = true;
                assertThat(tool.path("approvalRequired").asBoolean()).isFalse();
            }
        }
        assertThat(sawTicket).isTrue();
        assertThat(sawCalculator).isTrue();
    }

    @Test
    void writeToolSuspendsForApprovalAndResumesOverHttp() throws Exception {
        String kbId = createKb("审批验证库");
        String runId = submit(kbId, "给磁盘告警建个工单");

        JsonNode waiting = awaitState(runId, "WAITING_APPROVAL");
        assertThat(waiting.path("pendingApprovals")).hasSize(1);
        String toolCallId = waiting.path("pendingApprovals").get(0).asText();

        HttpResponse<String> approved = post("/v1/runtime/runs/" + runId + "/approve",
                Map.of("toolCallId", toolCallId, "approved", true, "note", "确认登记"));
        assertThat(approved.statusCode()).isEqualTo(200);

        JsonNode finished = awaitState(runId, "SUCCEEDED");
        // 最终答案里带出了工具结果，说明写操作确实执行并回填成功
        assertThat(finished.path("answer").asText()).contains("T-");

        // 已终态的运行再次审批应冲突（409）
        HttpResponse<String> conflict = post("/v1/runtime/runs/" + runId + "/approve",
                Map.of("toolCallId", toolCallId, "approved", true));
        assertThat(conflict.statusCode()).isEqualTo(409);
    }

    // ---------------------------------------------------------------- HTTP 辅助

    private String createKb(String name) throws Exception {
        HttpResponse<String> response = post("/v1/kb", Map.of("name", name));
        assertThat(response.statusCode()).isEqualTo(200);
        return JSON.readTree(response.body()).path("id").asText();
    }

    private String submit(String kbId, String question) throws Exception {
        HttpResponse<String> response = post("/v1/runtime/runs",
                Map.of("kbId", kbId, "question", question));
        assertThat(response.statusCode()).isEqualTo(202);
        return JSON.readTree(response.body()).path("id").asText();
    }

    private JsonNode awaitState(String runId, String expected) throws Exception {
        await().atMost(Duration.ofSeconds(15)).pollInterval(Duration.ofMillis(100))
                .untilAsserted(() -> assertThat(json(get("/v1/runtime/runs/" + runId))
                        .path("state").asText()).isEqualTo(expected));
        return json(get("/v1/runtime/runs/" + runId));
    }

    private static JsonNode json(HttpResponse<String> response) throws Exception {
        return JSON.readTree(response.body());
    }

    private HttpResponse<String> get(String path) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .timeout(Duration.ofSeconds(10))
                .header("Authorization", "Bearer " + KEY)
                .GET()
                .build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String path, Object body) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .timeout(Duration.ofSeconds(10))
                .header("Authorization", "Bearer " + KEY)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)))
                .build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }
}
