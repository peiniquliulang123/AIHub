package com.aihub.rag.agent;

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
import java.util.concurrent.atomic.AtomicLong;

import com.aihub.rag.config.RagProperties;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.stereotype.Component;
import org.springframework.beans.factory.annotation.Value;

/**
 * MCP 客户端：连接 MCP Server（本应用自托管或其他实现），完成
 * initialize -> notifications/initialized -> tools/list -> tools/call 协议握手与调用。
 * 工具以 OpenAI Function Calling schema 形式暴露给模型。
 */
@Component
public class McpClient {

    private static final Logger log = LoggerFactory.getLogger(McpClient.class);

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    private final RagProperties properties;
    private final ObjectMapper objectMapper;
    private final String apiKey;
    private final AtomicLong requestId = new AtomicLong();

    public McpClient(RagProperties properties, ObjectMapper objectMapper,
                     @Value("${aihub.rag.agent.mcp-api-key:}") String apiKey) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.apiKey = apiKey;
    }

    /** MCP 工具定义（name/description/inputSchema） */
    public record McpTool(String name, String description, JsonNode inputSchema) {
    }

    private boolean enabled() {
        var agent = properties.effectiveAgent();
        return Boolean.TRUE.equals(agent.mcpEnabled())
                && agent.mcpServerUrl() != null && !agent.mcpServerUrl().isBlank();
    }

    /** 拉取 MCP Server 工具清单（每次会话重新握手，保证工具变更即时生效） */
    public List<McpTool> listTools() {
        if (!enabled()) {
            return List.of();
        }
        try {
            String url = properties.effectiveAgent().mcpServerUrl();
            rpc(url, "initialize", Map.of(
                    "protocolVersion", "2024-11-05",
                    "capabilities", Map.of(),
                    "clientInfo", Map.of("name", "aihub-agent", "version", "0.1.0")));
            notify(url, "notifications/initialized");
            JsonNode result = rpc(url, "tools/list", Map.of());
            List<McpTool> tools = new ArrayList<>();
            for (JsonNode t : result.path("tools")) {
                tools.add(new McpTool(t.path("name").asText(),
                        t.path("description").asText(), t.path("inputSchema")));
            }
            log.info("[mcp] 工具清单获取成功: {}", tools.stream().map(McpTool::name).toList());
            return tools;
        } catch (Exception e) {
            log.warn("[mcp] 工具清单获取失败，Agent 仅使用内置工具: {}", e.getMessage());
            return List.of();
        }
    }

    /** 调用 MCP 工具，返回拼接后的文本内容 */
    public String callTool(String name, Map<String, Object> args) {
        if (!enabled()) {
            throw new IllegalStateException("MCP 未启用");
        }
        String url = properties.effectiveAgent().mcpServerUrl();
        JsonNode result = rpc(url, "tools/call", Map.of("name", name, "arguments", args));
        if (result.path("isError").asBoolean(false)) {
            throw new IllegalStateException("MCP 工具执行失败: " + result.path("content"));
        }
        StringBuilder sb = new StringBuilder();
        for (JsonNode part : result.path("content")) {
            if ("text".equals(part.path("type").asText())) {
                sb.append(part.path("text").asText());
            }
        }
        return sb.toString();
    }

    // ---------------------------------------------------------------- JSON-RPC 细节

    private JsonNode rpc(String url, String method, Map<String, Object> params) {
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("jsonrpc", "2.0");
            body.put("id", requestId.incrementAndGet());
            body.put("method", method);
            if (params != null) {
                body.put("params", params);
            }
            HttpRequest.Builder builder = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(15))
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json, text/event-stream")
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)));
            authenticate(builder);
            HttpRequest request = builder.build();
            HttpResponse<String> resp =
                    httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) {
                throw new IllegalStateException("MCP HTTP " + resp.statusCode() + ": " + resp.body());
            }
            JsonNode root = objectMapper.readTree(resp.body());
            if (!"2.0".equals(root.path("jsonrpc").asText())
                    || !root.path("id").isIntegralNumber()
                    || root.path("id").longValue() != ((Number) body.get("id")).longValue()) {
                throw new IllegalStateException("MCP 响应版本或请求 id 不匹配");
            }
            if (root.has("error")) {
                throw new IllegalStateException("MCP error: " + root.path("error").path("message").asText());
            }
            return root.path("result");
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw new IllegalStateException("MCP 请求失败: " + e.getMessage(), e);
        }
    }

    private void notify(String url, String method) {
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("jsonrpc", "2.0");
            body.put("method", method);
            HttpRequest.Builder builder = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(5))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)));
            authenticate(builder);
            HttpResponse<String> response = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new IllegalStateException("MCP 通知失败 HTTP " + response.statusCode());
            }
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw new IllegalStateException("MCP 初始化通知失败", e);
        }
    }

    private void authenticate(HttpRequest.Builder builder) {
        // 该凭证由用户针对 MCP 端点显式配置，绝不复用网关或入站的密钥。
        if (apiKey != null && !apiKey.isBlank()) {
            builder.header("Authorization", "Bearer " + apiKey);
        }
    }
}
