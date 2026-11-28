package com.aihub.rag.agent;

import java.util.List;
import java.util.Map;

import com.aihub.rag.chat.RagChatService;
import com.aihub.rag.store.InMemoryRagStore;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.NullNode;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 自托管 MCP Server：把「知识库检索」注册为 MCP 工具，供本应用 Agent（MCP Client）或其他
 * MCP 宿主调用。协议方法与负载遵循 MCP 规范（JSON-RPC 2.0）：
 * <pre>
 *   initialize              -> 协议版本与能力协商
 *   notifications/initialized -> 202（通知无响应体）
 *   tools/list              -> 工具清单（JSON Schema inputSchema）
 *   tools/call              -> 工具执行，返回 content[].text
 * </pre>
 *
 * <p>简化说明：传输采用「无状态 JSON 响应」模式（每个请求独立 POST，不维持会话、不走 SSE
 * 下行流），协议语义与官方 streamable HTTP 一致的子集——生产接入多客户端时可平滑升级。
 */
@RestController
@RequestMapping("/mcp")
public class McpServerController {

    private static final Logger log = LoggerFactory.getLogger(McpServerController.class);
    private static final String PROTOCOL_VERSION = "2024-11-05";

    private final RagChatService ragChatService;
    private final InMemoryRagStore store;
    private final ObjectMapper objectMapper;

    public McpServerController(RagChatService ragChatService, InMemoryRagStore store,
                               ObjectMapper objectMapper) {
        this.ragChatService = ragChatService;
        this.store = store;
        this.objectMapper = objectMapper;
    }

    @PostMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> handle(@RequestBody(required = false) String body) {
        JsonNode req;
        try {
            req = body == null ? null : objectMapper.readTree(body);
        } catch (Exception e) {
            return error(null, -32700, "Parse error");
        }
        if (req == null || !req.isObject() || !"2.0".equals(req.path("jsonrpc").asText())
                || !req.path("method").isTextual() || req.path("method").asText().isBlank()) {
            return error(null, -32600, "Invalid Request");
        }
        String method = req.path("method").asText("");
        JsonNode id = req.path("id");
        if (!id.isMissingNode() && !id.isNull() && !id.isTextual() && !id.isNumber()) {
            return error(null, -32600, "Invalid Request id");
        }
        boolean isNotification = id.isMissingNode();
        // 通知不产生 JSON-RPC 响应；本服务只需接收初始化通知，不执行无返回值的检索。
        if (isNotification) {
            return ResponseEntity.status(HttpStatus.ACCEPTED).build();
        }

        try {
            return switch (method) {
                case "initialize" -> ok(id, Map.of(
                        "protocolVersion", PROTOCOL_VERSION,
                        "capabilities", Map.of("tools", Map.of()),
                        "serverInfo", Map.of("name", "aihub-kb-mcp", "version", "0.1.0")));
                case "notifications/initialized" ->
                        ResponseEntity.status(HttpStatus.ACCEPTED).build();
                case "ping" -> ok(id, Map.of());
                case "tools/list" -> ok(id, Map.of("tools", List.of(kbSearchTool())));
                case "tools/call" -> toolsCall(id, req.path("params"));
                default -> error(id, -32601, "Method not found: " + method);
            };
        } catch (IllegalArgumentException e) {
            return error(id, -32602, "Invalid params: " + e.getMessage());
        } catch (Exception e) {
            log.error("[mcp] 工具执行异常", e);
            return error(id, -32603, "Internal error: " + e.getMessage());
        }
    }

    private Object kbSearchTool() {
        return Map.of(
                "name", "kb_search",
                "description", "在企业知识库中检索与查询最相关的资料片段（含标题路径与编号），"
                        + "用于回答设备运维、安全规程、备件管理等问题",
                "inputSchema", Map.of(
                        "type", "object",
                        "properties", Map.of(
                                "query", Map.of("type", "string", "description", "检索问题或关键词"),
                                "kbId", Map.of("type", "string", "description", "知识库 ID"),
                                "topN", Map.of("type", "integer", "description", "返回片段数，默认 3")),
                        "required", List.of("query", "kbId")));
    }

    private ResponseEntity<String> toolsCall(JsonNode id, JsonNode params) {
        String name = params.path("name").asText("");
        JsonNode args = params.path("arguments");
        if (!"kb_search".equals(name)) {
            return error(id, -32602, "Unknown tool: " + name);
        }
        String query = args.path("query").asText("");
        String kbId = args.path("kbId").asText("");
        int topN = args.path("topN").asInt(3);
        if (query.isBlank() || kbId.isBlank()) {
            throw new IllegalArgumentException("query 与 kbId 不能为空");
        }
        if (topN < 1 || topN > 20) {
            throw new IllegalArgumentException("topN 必须在 1..20 之间");
        }
        store.kb(kbId).orElseThrow(() -> new IllegalArgumentException("知识库不存在: " + kbId));
        String snippets = ragChatService.searchSnippets(kbId, query, topN);
        return ok(id, Map.of(
                "content", List.of(Map.of("type", "text", "text", snippets)),
                "isError", false));
    }

    private ResponseEntity<String> ok(JsonNode id, Object result) {
        try {
            var resp = objectMapper.createObjectNode().put("jsonrpc", "2.0");
            resp.set("id", id == null || id.isMissingNode() ? NullNode.instance : id);
            resp.set("result", objectMapper.valueToTree(result));
            return ResponseEntity.ok(objectMapper.writeValueAsString(resp));
        } catch (Exception e) {
            return error(id, -32603, "serialize failed");
        }
    }

    private ResponseEntity<String> error(JsonNode id, int code, String message) {
        try {
            // 解析失败没有可关联的 id，必须返回 JSON null，而不是编造 id 或抛 NPE。
            var resp = objectMapper.createObjectNode().put("jsonrpc", "2.0");
            resp.set("id", id == null || id.isMissingNode() ? NullNode.instance : id);
            resp.set("error", objectMapper.valueToTree(Map.of("code", code, "message", message)));
            return ResponseEntity.ok(objectMapper.writeValueAsString(resp));
        } catch (Exception e) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body("{}");
        }
    }
}
