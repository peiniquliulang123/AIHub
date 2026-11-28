package com.aihub.rag.workflow;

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

/** 真实 HTTP、入库索引与节点调用；模型端点使用协议桩，仅验证流程而不评价模型质量。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class WorkflowHttpIntegrationTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpServer UPSTREAM = upstream();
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
        registry.add("aihub.rag.api-keys[0]", () -> "workflow-fixture");
    }

    private static HttpServer upstream() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", exchange -> {
                JsonNode body = JSON.readTree(exchange.getRequestBody());
                Object reply;
                if (exchange.getRequestURI().getPath().endsWith("/embeddings")) {
                    List<Object> data = new ArrayList<>();
                    for (int i = 0; i < body.path("input").size(); i++) {
                        data.add(Map.of("index", i, "embedding", List.of(1.0, 0.0, 0.0)));
                    }
                    reply = Map.of("data", data);
                } else {
                    String prompt = body.path("messages").path(0).path("content").asText();
                    assertThat(prompt).contains("冷却水泵");
                    reply = Map.of("choices", List.of(Map.of("message", Map.of("content", "告警：检查冷却水泵。[1]"))));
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

    @AfterAll
    static void stop() {
        UPSTREAM.stop(0);
    }

    private HttpResponse<String> response(String path, Object body) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .timeout(Duration.ofSeconds(10)).header("Authorization", "Bearer workflow-fixture");
        if (body == null) {
            request.GET();
        } else {
            request.header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(body)));
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode request(String path, Object body) throws Exception {
        HttpResponse<String> response = response(path, body);
        assertThat(response.statusCode()).withFailMessage(response.body()).isBetween(200, 299);
        return JSON.readTree(response.body());
    }

    private JsonNode finished(String id, String status) {
        JsonNode[] latest = new JsonNode[1];
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            latest[0] = request("/v1/workflow/runs/" + id, null);
            assertThat(latest[0].path("status").asText()).isEqualTo(status);
        });
        return latest[0];
    }

    @Test
    void retrievalLlmConditionJoinAndEventReplayCrossHttpBoundary() throws Exception {
        String kb = request("/v1/kb", Map.of("name", "工作流验收")).path("id").asText();
        JsonNode doc = request("/v1/kb/" + kb + "/documents/text", Map.of("title", "水泵手册.md",
                "content", "# 冷却水泵\n" + "E203 告警需要检查冷却水泵、阀门与压力表，处理前遵守停机和上锁挂牌规程。".repeat(3)));
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(request(
                "/v1/kb/" + kb + "/documents/" + doc.path("id").asText(), null).path("status").asText()).isEqualTo("READY"));
        WorkflowDsl dsl = new WorkflowDsl("1.0", List.of(
                new WorkflowDsl.NodeDef("start", "start", Map.of()),
                new WorkflowDsl.NodeDef("retrieve", "knowledge_retrieval", Map.of("kb_id", kb, "query_ref", "{{start.output}}")),
                new WorkflowDsl.NodeDef("llm", "llm", Map.of("prompt_template", "仅根据资料回答：{{retrieve.output}}")),
                new WorkflowDsl.NodeDef("cond", "condition", Map.of("left", "{{llm.output}}", "right", "告警",
                        "trueTarget", "yes", "falseTarget", "no")),
                new WorkflowDsl.NodeDef("yes", "template", Map.of("template", "处理：{{llm}}")),
                new WorkflowDsl.NodeDef("no", "template", Map.of("template", "不应执行")),
                new WorkflowDsl.NodeDef("join", "template", Map.of("template", "{{yes}}|{{no}}"))),
                List.of(new WorkflowDsl.EdgeDef("start", "retrieve"), new WorkflowDsl.EdgeDef("retrieve", "llm"),
                        new WorkflowDsl.EdgeDef("llm", "cond"), new WorkflowDsl.EdgeDef("cond", "yes"),
                        new WorkflowDsl.EdgeDef("cond", "no"), new WorkflowDsl.EdgeDef("yes", "join"),
                        new WorkflowDsl.EdgeDef("no", "join")));
        assertThat(request("/v1/workflow/validate", Map.of("dsl", dsl)).path("valid").asBoolean()).isTrue();
        String id = request("/v1/workflow/run", Map.of("dsl", dsl, "inputs", Map.of("query", "E203 告警怎么处理？")))
                .path("runId").asText();
        JsonNode run = finished(id, "SUCCEEDED");
        assertThat(run.path("id").asText()).isEqualTo(id);
        assertThat(run.path("nodeRuns").path("llm").path("output").asText()).contains("冷却水泵");
        assertThat(run.path("nodeRuns").path("no").path("status").asText()).isEqualTo("SKIPPED");
        assertThat(run.path("nodeRuns").path("join").path("output").asText()).startsWith("处理：").endsWith("|");
        assertThat(run.has("context")).isFalse();
        HttpResponse<String> events = response("/v1/workflow/runs/" + id + "/events", null);
        assertThat(events.statusCode()).isEqualTo(200);
        assertThat(events.body()).contains("event:node_started", "event:node_finished", "event:run_finished", "[DONE]");
        HttpResponse<String> replay = client.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port
+                "/v1/workflow/runs/" + id + "/events"))
                .header("Authorization", "Bearer workflow-fixture").header("Last-Event-ID", "2").GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(replay.body()).doesNotContain("id:1\n", "id:2\n").contains("id:3\n");
        JsonNode resumed = request("/v1/workflow/runs/" + id + "/resume", Map.of());
        assertThat(resumed.path("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(resumed.path("nodeRuns").path("llm").path("attempt").asInt()).isEqualTo(1);
    }

    @Test
    void failedRunResumesThroughHttpWithoutRepeatingSuccessfulNodes() throws Exception {
        WorkflowDsl dsl = new WorkflowDsl("1.0", List.of(
                new WorkflowDsl.NodeDef("start", "start", Map.of()),
                new WorkflowDsl.NodeDef("flaky", "fail", Map.of("fail_once", true))),
                List.of(new WorkflowDsl.EdgeDef("start", "flaky")));
        String id = request("/v1/workflow/run", Map.of("dsl", dsl, "inputs", Map.of("query", "恢复验收")))
                .path("runId").asText();
        assertThat(finished(id, "FAILED").path("error").asText()).contains("flaky");
        request("/v1/workflow/runs/" + id + "/resume", Map.of());
        JsonNode run = finished(id, "SUCCEEDED");
        assertThat(run.path("nodeRuns").path("start").path("attempt").asInt()).isEqualTo(1);
        assertThat(run.path("nodeRuns").path("flaky").path("attempt").asInt()).isEqualTo(2);
    }

    @Test
    void invalidDslIsRejectedBeforeRunCreation() throws Exception {
        Map<String, Object> invalid = Map.of("dsl", Map.of("nodes", List.of(Map.of("id", "start", "type", "start"),
                Map.of("id", "bad", "type", "template", "config", Map.of("template", "{{absent}}"))),
                "edges", List.of(Map.of("from", "start", "to", "bad"))));
        assertThat(request("/v1/workflow/validate", invalid).path("valid").asBoolean()).isFalse();
        assertThat(response("/v1/workflow/run", invalid).statusCode()).isEqualTo(400);
    }
}
