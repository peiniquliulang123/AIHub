package com.aihub.rag.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.verify;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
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
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/**
 * 实际 HTTP 请求穿过 Agent -> MCP Client -> 本应用 MCP Server -> RAG 检索。
 * 只有模型端点使用确定性协议桩，不能据此判断真实模型调用工具的成功率。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
class AgentHttpIntegrationTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int PORT = freePort();
    private static final HttpServer MODEL = model();
    private final HttpClient http = HttpClient.newHttpClient();

    @MockitoSpyBean
    private McpServerController mcpServer;

    @DynamicPropertySource
    static void config(DynamicPropertyRegistry registry) {
        String upstream = "http://127.0.0.1:" + MODEL.getAddress().getPort();
        registry.add("server.port", () -> PORT);
        registry.add("aihub.rag.api-keys[0]", () -> "agent-http-fixture");
        registry.add("aihub.rag.gateway.base-url", () -> upstream);
        registry.add("aihub.rag.gateway.api-key", () -> "model-fixture");
        registry.add("aihub.rag.dashscope.base-url", () -> upstream);
        registry.add("aihub.rag.dashscope.api-key", () -> "model-fixture");
        registry.add("aihub.rag.dashscope.rerank-enabled", () -> false);
        registry.add("aihub.rag.agent.mcp-enabled", () -> true);
        registry.add("aihub.rag.agent.mcp-server-url", () -> "http://127.0.0.1:" + PORT + "/mcp");
        registry.add("aihub.rag.agent.mcp-api-key", () -> "agent-http-fixture");
    }

    private static int freePort() {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (IOException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private static HttpServer model() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", exchange -> {
                JsonNode request = JSON.readTree(exchange.getRequestBody());
                Object response;
                if (exchange.getRequestURI().getPath().endsWith("/embeddings")) {
                    List<Object> vectors = new ArrayList<>();
                    for (int i = 0; i < request.path("input").size(); i++) {
                        vectors.add(Map.of("index", i, "embedding", List.of(1.0, 0.0)));
                    }
                    response = Map.of("data", vectors);
                } else {
                    JsonNode messages = request.path("messages");
                    JsonNode last = messages.path(messages.size() - 1);
                    Map<String, Object> message;
                    if ("tool".equals(last.path("role").asText())) {
                        StringBuilder result = new StringBuilder("根据工具结果：");
                        for (JsonNode m : messages) {
                            if ("tool".equals(m.path("role").asText())) {
                                result.append(m.path("content").asText()).append('\n');
                            }
                        }
                        message = Map.of("role", "assistant", "content", result.toString());
                    } else if (last.path("content").asText().contains("追问")) {
                        String previous = "未找到上一轮答案";
                        for (JsonNode m : messages) {
                            if ("assistant".equals(m.path("role").asText()) && m.path("content").isTextual()) {
                                previous = m.path("content").asText();
                            }
                        }
                        message = Map.of("role", "assistant", "content", "沿用上一轮：" + previous);
                    } else {
                        message = Map.of("role", "assistant", "tool_calls", List.of(
                                tool("search-1", "kb_search", "{\"query\":\"冷却水泵 E203\"}"),
                                tool("count-1", "count_kb_documents", "{}")));
                    }
                    response = Map.of("choices", List.of(Map.of("message", message)));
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

    private static Object tool(String id, String name, String arguments) {
        return Map.of("id", id, "type", "function", "function", Map.of("name", name, "arguments", arguments));
    }

    @AfterAll
    static void stopModel() {
        MODEL.stop(0);
    }

    private HttpResponse<String> request(String path, Object body, boolean auth) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + PORT + path))
                .timeout(Duration.ofSeconds(20)).header("Content-Type", "application/json");
        if (auth) {
            builder.header("Authorization", "Bearer agent-http-fixture");
        }
        if (body == null) {
            builder.GET();
        } else {
            builder.POST(HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(body)));
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode post(String path, Object body) throws Exception {
        HttpResponse<String> response = request(path, body, true);
        assertThat(response.statusCode()).withFailMessage(response.body()).isBetween(200, 299);
        return JSON.readTree(response.body());
    }

    @Test
    void fullAgentPathCallsMcpAndBuiltinsKeepsMemoryAndStreamsEvents() throws Exception {
        String kb = post("/v1/kb", Map.of("name", "Agent HTTP 验收")).path("id").asText();
        String doc = post("/v1/kb/" + kb + "/documents/text", Map.of("title", "水泵规程.md", "content",
                "# 冷却水泵\nE203 告警表示冷却水泵出口压力偏低，应先停机检查过滤器和压力表，确认水路畅通后按规程复位。".repeat(3)))
                .path("id").asText();
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            JsonNode state = JSON.readTree(request("/v1/kb/" + kb + "/documents/" + doc, null, true).body());
            assertThat(state.path("status").asText()).isEqualTo("READY");
        });
        JsonNode first = post("/v1/agent/chat", Map.of("kbId", kb, "question", "检索 E203 并统计文档"));
        assertThat(first.path("conversationId").asText()).isNotBlank();
        assertThat(first.path("answer").asText()).contains("水泵规程.md", "过滤器", "共 1 个文档");
        assertThat(first.path("trace").size()).isEqualTo(2);
        verify(mcpServer, atLeastOnce()).handle(argThat(body -> body != null && body.contains("\"method\":\"tools/call\"")));

        JsonNode second = post("/v1/agent/chat", Map.of("kbId", kb, "question", "追问：沿用刚才的规程", "conversationId",
                first.path("conversationId").asText()));
        assertThat(second.path("conversationId").asText()).isEqualTo(first.path("conversationId").asText());
        assertThat(second.path("answer").asText()).contains("沿用上一轮", "过滤器");

        HttpResponse<String> stream = request("/v1/agent/chat", Map.of("kbId", kb, "question", "检索冷却水泵", "stream", true), true);
        assertThat(stream.statusCode()).isEqualTo(200);
        assertThat(stream.body()).contains("event:tool_call", "event:tool_result", "event:answer", "[DONE]", "水泵规程.md");
    }

    @Test
    void mcpRequiresAuthenticationAndProtocolErrorsStayJsonRpc() throws Exception {
        var ping = Map.of("jsonrpc", "2.0", "id", 1, "method", "ping");
        assertThat(request("/mcp", ping, false).statusCode()).isEqualTo(401);
        assertThat(post("/mcp", ping).path("result").isObject()).isTrue();
        JsonNode unknown = post("/mcp", Map.of("jsonrpc", "2.0", "id", 77, "method", "unknown"));
        assertThat(unknown.path("id").asInt()).isEqualTo(77);
        assertThat(unknown.path("error").path("code").asInt()).isEqualTo(-32601);
        HttpResponse<String> invalidKb = request("/v1/agent/chat", Map.of("kbId", "missing", "question", "查询"), true);
        assertThat(invalidKb.statusCode()).isEqualTo(400);
    }
}
