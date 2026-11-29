package com.aihub.rag.store;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Three real application JVMs, with abrupt exits between them. Default: disk-backed H2;
 * AIHUB_TEST_MYSQL_URL opts into an isolated real MySQL database using exactly the same test.
 * The model is a local protocol fixture, never a paid API.
 */
class PersistenceRestartHttpTest {
    @TempDir Path dir;
    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private final AtomicInteger embeddings = new AtomicInteger();
    private final AtomicBoolean holdEmbeddings = new AtomicBoolean(true);
    private final CountDownLatch embeddingEntered = new CountDownLatch(1);
    private final CountDownLatch releaseEmbedding = new CountDownLatch(1);
    private Process app;
    private int appPort;
    private int starts;

    @Test
    void dataRemainsUsableAcrossAbruptApplicationRestarts() throws Exception {
        var threads = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "persistence-model-fixture");
            t.setDaemon(true);
            return t;
        });
        HttpServer model = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        model.setExecutor(threads);
        model.createContext("/", exchange -> {
            try {
                JsonNode body = json.readTree(exchange.getRequestBody());
                Object response;
                if (exchange.getRequestURI().getPath().endsWith("/embeddings")) {
                    embeddings.incrementAndGet();
                    if (body.path("input").toString().contains("RESTART_BLOCK") && holdEmbeddings.get()) {
                        embeddingEntered.countDown();
                        releaseEmbedding.await(40, TimeUnit.SECONDS);
                    }
                    List<Object> data = new ArrayList<>();
                    for (int i = 0; i < body.path("input").size(); i++) {
                        data.add(Map.of("index", i, "embedding", List.of(1.0, 0.0, 0.0)));
                    }
                    response = Map.of("data", data);
                } else {
                    response = completion(body);
                }
                byte[] bytes = json.writeValueAsBytes(response);
                exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            } catch (IOException closedAfterCrash) {
                // The first JVM deliberately dies while one request is in flight.
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });
        model.start();
        try {
            start(model.getAddress().getPort());
            String kb = post("/v1/kb", Map.of("name", "持久化重启验收")).path("id").asText();
            String doc = upload(kb, "运维.md", "# 运维手册\n## E203\n"
                    + "E203 告警时先停止设备，检查冷却水泵和接线，然后按安全规程联系维修。"
                    + "确认电源隔离和现场状态，记录故障码、设备编号与处置过程，未经许可不要再次启动设备。");
            waitField(docPath(kb, doc), "status", "READY");
            var invalidRetry = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + appPort + docPath(kb, doc) + "/retry"))
                    .header("Authorization", "Bearer restart-fixture")
                    .POST(HttpRequest.BodyPublishers.noBody()).build();
            assertThat(client.send(invalidRetry, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(409);
            assertThat(post(chatPath(kb), Map.of("question", "E203 怎样处理？", "stream", false))
                    .path("sources")).isNotEmpty();

            JsonNode conversation = post("/v1/agent/chat", Map.of("kbId", kb,
                    "question", "请记住暗号 PERSIST_MARKER", "stream", false));
            String conversationId = conversation.path("conversationId").asText();
            assertThat(conversation.path("answer").asText()).contains("PERSIST_MARKER");

            String workflow = post("/v1/workflow/run", Map.of("dsl", Map.of("version", "1.0",
                    "nodes", List.of(Map.of("id", "start", "type", "start", "config", Map.of()),
                            Map.of("id", "out", "type", "template", "config", Map.of("template", "saved:{{start.output}}"))),
                    "edges", List.of(Map.of("from", "start", "to", "out"))),
                    "inputs", Map.of("query", "workflow-marker"))).path("runId").asText();
            waitField("/v1/workflow/runs/" + workflow, "status", "SUCCEEDED");

            post("/v1/kb/" + kb + "/eval/dataset/generate", Map.of("questionsPerChunk", 1));
            waitField("/v1/kb/" + kb + "/eval/dataset", "status", "READY");
            String report = post("/v1/kb/" + kb + "/eval/run", Map.of("modes", List.of("BM25_ONLY"), "judge", false))
                    .path("runId").asText();
            waitField("/v1/kb/" + kb + "/eval/runs/" + report, "status", "FINISHED");

            String run = post("/v1/runtime/runs", Map.of("kbId", kb, "question", "创建持久化工单"))
                    .path("id").asText();
            JsonNode waiting = waitField("/v1/runtime/runs/" + run, "state", "WAITING_APPROVAL");
            String callId = waiting.path("pendingApprovals").get(0).asText();

            String interrupted = upload(kb, "中断.txt", "RESTART_BLOCK 原始上传在重启后仍应能够用于重新入库。");
            assertThat(embeddingEntered.await(15, TimeUnit.SECONDS)).isTrue();
            waitField(docPath(kb, interrupted), "status", "EMBEDDING");
            int beforeRestart = embeddings.get();
            crash();
            holdEmbeddings.set(false);
            releaseEmbedding.countDown();

            start(model.getAddress().getPort());
            assertThat(embeddings.get()).as("启动应从已保存向量恢复，不能重新请求模型向量化").isEqualTo(beforeRestart);
            assertThat(get("/v1/kb/" + kb).path("documents")).hasSize(2);
            assertThat(get(docPath(kb, interrupted)).path("status").asText()).isEqualTo("FAILED");
            post(docPath(kb, interrupted) + "/retry", Map.of());
            waitField(docPath(kb, interrupted), "status", "READY");
            assertThat(post(chatPath(kb), Map.of("question", "E203 怎样处理？", "stream", false))
                    .path("sources")).isNotEmpty();

            JsonNode remembered = post("/v1/agent/chat", Map.of("kbId", kb, "question", "之前的暗号是什么？",
                    "conversationId", conversationId, "stream", false));
            assertThat(remembered.path("answer").asText()).contains("PERSIST_MARKER");
            JsonNode savedWorkflow = get("/v1/workflow/runs/" + workflow);
            assertThat(savedWorkflow.path("nodeRuns").path("out").path("output").asText()).isEqualTo("saved:workflow-marker");
            assertThat(raw("GET", "/v1/workflow/runs/" + workflow + "/events?after=0", null))
                    .contains("run_finished", "[DONE]");
            assertThat(get("/v1/kb/" + kb + "/eval/runs/" + report).path("status").asText()).isEqualTo("FINISHED");
            String secondReport = post("/v1/kb/" + kb + "/eval/run", Map.of("modes", List.of("BM25_ONLY"), "judge", false))
                    .path("runId").asText();
            JsonNode ranking = waitField("/v1/kb/" + kb + "/eval/runs/" + secondReport, "status", "FINISHED");
            assertThat(ranking.path("report").path("BM25_ONLY").path("recallAt5").asDouble()).isEqualTo(1.0);

            JsonNode restored = get("/v1/runtime/runs/" + run);
            assertThat(restored.path("state").asText()).isEqualTo("WAITING_APPROVAL");
            assertThat(restored.path("pendingApprovals").get(0).asText()).isEqualTo(callId);
            post("/v1/runtime/runs/" + run + "/approve", Map.of("toolCallId", callId, "approved", true));
            JsonNode completed = waitField("/v1/runtime/runs/" + run, "state", "SUCCEEDED");
            assertThat(completed.path("answer").asText()).contains("工单已创建");
            crash();

            start(model.getAddress().getPort());
            assertThat(get("/v1/runtime/runs/" + run).path("state").asText()).isEqualTo("SUCCEEDED");
            post("/v1/runtime/runs/" + run + "/resume", Map.of());
            String search = post("/v1/runtime/runs", Map.of("kbId", kb, "question", "查询持久化工单"))
                    .path("id").asText();
            JsonNode found = waitField("/v1/runtime/runs/" + search, "state", "SUCCEEDED");
            assertThat(found.path("answer").asText()).contains("匹配到 1 条工单", "持久化工单");
        } finally {
            releaseEmbedding.countDown();
            crash();
            model.stop(0);
            threads.shutdownNow();
        }
    }

    private Object completion(JsonNode body) {
        JsonNode messages = body.path("messages");
        String first = messages.path(0).path("content").asText();
        JsonNode last = messages.path(messages.size() - 1);
        if (first.contains("任务规划器")) { return text("{\"steps\":[{\"goal\":\"完成任务\",\"tool\":null}]}"); }
        if (first.contains("生成一个用户")) { return text("E203 怎样处理？"); }
        if (first.contains("评测裁判")) { return text("{\"correct\":true}"); }
        if ("tool".equals(last.path("role").asText())) { return text(last.path("content").asText()); }
        String question = "";
        for (JsonNode message : messages) {
            if ("user".equals(message.path("role").asText())) { question = message.path("content").asText(); }
        }
        if (body.has("tools") && question.contains("创建持久化工单")) {
            return call("create_ticket", "{\"title\":\"持久化工单\",\"detail\":\"重启验收\",\"severity\":\"high\"}");
        }
        if (body.has("tools") && question.contains("查询持久化工单")) {
            return call("search_tickets", "{\"keyword\":\"持久化工单\"}");
        }
        if (question.contains("暗号")) { return text(messages.toString().contains("PERSIST_MARKER") ? "PERSIST_MARKER" : "NOT_FOUND"); }
        return text("停止设备，检查冷却水泵和接线，并按安全规程联系维修。[1]");
    }

    private static Object text(String content) {
        return Map.of("choices", List.of(Map.of("message", Map.of("role", "assistant", "content", content))));
    }

    private static Object call(String name, String arguments) {
        return Map.of("choices", List.of(Map.of("message", Map.of("role", "assistant", "content", "",
                "tool_calls", List.of(Map.of("id", "call_1", "type", "function", "function",
                        Map.of("name", name, "arguments", arguments)))))));
    }

    private void start(int modelPort) throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) { appPort = socket.getLocalPort(); }
        String mysql = System.getenv("AIHUB_TEST_MYSQL_URL");
        boolean realMysql = mysql != null && !mysql.isBlank();
        // H2 normally delays disk writes; crash tests require synchronous commit durability.
        String url = realMysql ? mysql : "jdbc:h2:file:" + dir.resolve("database")
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;WRITE_DELAY=0";
        String username = realMysql ? System.getenv().getOrDefault("AIHUB_TEST_MYSQL_USER", "root") : "sa";
        String password = realMysql ? System.getenv().getOrDefault("AIHUB_TEST_MYSQL_PASSWORD", "") : "";
        String model = "http://127.0.0.1:" + modelPort;
        List<String> command = List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xmx256m", "-cp", System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                "com.aihub.rag.RagApplication", "--server.port=" + appPort,
                "--spring.datasource.url=" + url, "--spring.datasource.username=" + username,
                "--spring.datasource.password=" + password,
                "--spring.datasource.driver-class-name=" + (realMysql ? "com.mysql.cj.jdbc.Driver" : "org.h2.Driver"),
                "--aihub.storage.index-dir=" + dir.resolve("lucene"),
                "--aihub.runtime.store-dir=" + dir.resolve("legacy"), "--aihub.runtime.mcp-tools=false",
                "--aihub.rag.agent.mcp-enabled=false", "--aihub.rag.api-keys[0]=restart-fixture",
                "--aihub.rag.gateway.base-url=" + model, "--aihub.rag.gateway.api-key=fixture",
                "--aihub.rag.dashscope.base-url=" + model, "--aihub.rag.dashscope.api-key=fixture",
                "--aihub.rag.dashscope.rerank-enabled=false");
        Path log = dir.resolve("app-" + (++starts) + ".log");
        app = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(45);
        while (System.nanoTime() < until && app.isAlive()) {
            try {
                if (client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + appPort + "/actuator/health"))
                        .timeout(Duration.ofSeconds(1)).build(), HttpResponse.BodyHandlers.discarding()).statusCode() == 200) { return; }
            } catch (IOException ignored) { }
            Thread.sleep(100);
        }
        throw new AssertionError("Application did not start:\n" + Files.readString(log));
    }

    private void crash() throws Exception {
        if (app != null && app.isAlive()) {
            app.destroyForcibly();
            assertThat(app.waitFor(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    private String upload(String kb, String title, String content) throws Exception {
        return post("/v1/kb/" + kb + "/documents/text", Map.of("title", title, "content", content)).path("id").asText();
    }
    private static String docPath(String kb, String doc) { return "/v1/kb/" + kb + "/documents/" + doc; }
    private static String chatPath(String kb) { return "/v1/kb/" + kb + "/chat"; }
    private JsonNode get(String path) throws Exception { return json.readTree(raw("GET", path, null)); }
    private JsonNode post(String path, Object value) throws Exception { return json.readTree(raw("POST", path, value)); }

    private String raw(String method, String path, Object value) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + appPort + path))
                .timeout(Duration.ofSeconds(10)).header("Authorization", "Bearer restart-fixture");
        if (value == null) { request.method(method, HttpRequest.BodyPublishers.noBody()); }
        else { request.header("Content-Type", "application/json").method(method,
                HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(value))); }
        var response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).withFailMessage("%s %s: %s", method, path, response.body()).isBetween(200, 299);
        return response.body();
    }

    private JsonNode waitField(String path, String field, String expected) throws Exception {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        JsonNode value;
        do {
            value = get(path);
            if (expected.equals(value.path(field).asText())) { return value; }
            if (List.of("FAILED", "EXPIRED", "CANCELLED", "NEEDS_RECONCILE").contains(value.path(field).asText())) {
                throw new AssertionError("Unexpected state: " + value);
            }
            Thread.sleep(50);
        } while (System.nanoTime() < until);
        throw new AssertionError("Timed out waiting for " + expected + ": " + value);
    }
}
