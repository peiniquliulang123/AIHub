package com.aihub.rag.agent;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

import com.aihub.rag.chat.GatewayChatClient;
import com.aihub.rag.config.RagProperties;
import com.aihub.rag.memory.ContextAssembler;
import com.aihub.rag.memory.ConversationMemory;
import com.aihub.rag.store.RagStore;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.stereotype.Component;

/**
 * Agent 核心：Function Calling 任务循环。
 *
 * <p>循环语义：
 * <ul>
 *   <li>每轮把「助手消息（含 tool_calls）+ 工具结果消息（role=tool）」回填给模型，实现自纠错</li>
 *   <li>终止条件：模型不再发起工具调用（产出最终回答）/ 达到最大轮次</li>
 *   <li>轮次耗尽后强制收尾：追加 system 指令并去掉 tools 重新请求，保证必有答案</li>
 *   <li>工具执行失败把错误信息作为工具结果回传，由模型决定重试或换路</li>
 *   <li>工具来源：内置工具（巡检查询/文档统计）+ MCP 协议工具（kb_search，经 MCP Client 调用）</li>
 * </ul>
 */
@Component
public class AgentService {

    private static final Logger log = LoggerFactory.getLogger(AgentService.class);

    private final RagProperties properties;
    private final GatewayChatClient gatewayChatClient;
    private final McpClient mcpClient;
    private final RagStore store;
    private final ConversationMemory memory;
    private final ContextAssembler contexts;
    private final ObjectMapper objectMapper;

    public AgentService(RagProperties properties, GatewayChatClient gatewayChatClient,
                        McpClient mcpClient,
                        RagStore store, ConversationMemory memory,
                        ObjectMapper objectMapper, ContextAssembler contexts) {
        this.properties = properties;
        this.gatewayChatClient = gatewayChatClient;
        this.mcpClient = mcpClient;
        this.store = store;
        this.memory = memory;
        this.contexts = contexts;
        this.objectMapper = objectMapper;
    }

    public record TraceStep(int round, String tool, String argsJson, String resultPreview, long durationMs) {
    }

    public record AgentResult(String conversationId, String answer, List<TraceStep> trace) {
    }

    public AgentResult chat(String kbId, String question, String conversationIdIn,
                            Consumer<TraceStep> listener) {
        store.kb(kbId).orElseThrow(() -> new IllegalArgumentException("知识库不存在: " + kbId));
        String conversationId = conversationIdIn == null || conversationIdIn.isBlank()
                ? UUID.randomUUID().toString() : conversationIdIn;
        ConversationMemory.Context history = memory.context(kbId, conversationId, question);
        String turnId = UUID.randomUUID().toString();
        // 原文只包含本轮；历史、摘要和召回事实仅在模型投影中加入，避免重复归档。
        List<Map<String, Object>> messages = new ArrayList<>(List.of(
                Map.of("role", "system", "content", systemPrompt(kbId)),
                Map.of("role", "user", "content", question)));
        List<Map<String, Object>> tools = toolSchemas();
        List<TraceStep> trace = new ArrayList<>();
        int maxRounds = properties.effectiveAgent().maxRounds();

        for (int round = 1; round <= maxRounds; round++) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("model", properties.effectiveGateway().model());
            body.put("stream", false);
            body.put("messages", contexts.assemble(messages, history, tools, List.of()).messages());
            body.put("max_tokens", contexts.outputReserveTokens());
            body.put("tools", tools);
            body.put("tool_choice", "auto");

            JsonNode message = gatewayChatClient.blocking(body)
                    .path("choices").path(0).path("message");
            JsonNode toolCalls = message.path("tool_calls");

            if (toolCalls.isArray() && toolCalls.size() > 0) {
                // 助手消息（含 tool_calls）原样入栈，保证 tool_call_id 配对
                @SuppressWarnings("unchecked")
                Map<String, Object> assistantMsg = objectMapper.convertValue(message, Map.class);
                messages.add(assistantMsg);
                for (JsonNode tc : toolCalls) {
                    String toolName = tc.path("function").path("name").asText();
                    String argsJson = tc.path("function").path("arguments").asText("{}");
                    long t0 = System.currentTimeMillis();
                    String result;
                    try {
                        Map<String, Object> args = objectMapper.readValue(
                                argsJson == null || argsJson.isBlank() ? "{}" : argsJson, Map.class);
                        boolean advertised = tools.stream().anyMatch(t ->
                                toolName.equals(((Map<?, ?>) t.get("function")).get("name")));
                        if (!advertised) {
                            throw new IllegalArgumentException("工具未注册: " + toolName);
                        }
                        result = executeTool(toolName, args, kbId);
                    } catch (Exception e) {
                        // 工具失败：错误信息作为工具结果回传，由模型自纠错
                        result = "工具执行失败: " + e.getMessage();
                        log.warn("[agent] 工具 {} 执行失败: {}", toolName, e.getMessage());
                    }
                    long ms = System.currentTimeMillis() - t0;
                    TraceStep step = new TraceStep(round, toolName, argsJson, preview(result), ms);
                    trace.add(step);
                    if (listener != null) {
                        listener.accept(step);
                    }
                    Map<String, Object> toolMsg = new LinkedHashMap<>();
                    toolMsg.put("role", "tool");
                    toolMsg.put("tool_call_id", tc.path("id").asText());
                    toolMsg.put("content", result);
                    messages.add(toolMsg);
                }
                continue; // 带着工具结果进入下一轮
            }

            String answer = message.path("content").asText("");
            messages.add(Map.of("role", "assistant", "content", answer));
            remember(kbId, conversationId, turnId, messages);
            return new AgentResult(conversationId, answer, trace);
        }

        // 轮次耗尽：强制收尾（去掉 tools，模型只能基于已有信息回答）
        List<Map<String, Object>> hints = List.of(Map.of("role", "system",
                "content", "已达工具调用轮次上限。请基于以上工具返回的信息直接回答用户问题，不要再发起调用。"));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", properties.effectiveGateway().model());
        body.put("stream", false);
        body.put("messages", contexts.assemble(messages, history, List.of(), hints).messages());
        body.put("max_tokens", contexts.outputReserveTokens());
        String answer = gatewayChatClient.blocking(body)
                .path("choices").path(0).path("message").path("content").asText("");
        // 收尾指令只针对本轮；将实际答案纳入记忆，下一轮才能正确承接指代。
        messages.add(Map.of("role", "assistant", "content", answer));
        remember(kbId, conversationId, turnId, messages);
        return new AgentResult(conversationId, answer, trace);
    }

    private void remember(String kbId, String conversationId, String turnId,
                          List<Map<String, Object>> messages) {
        memory.archive(kbId, conversationId, turnId, messages);
        // 维护失败由记忆模块记录；原始会话已经提交，不应丢弃可交付的答案。
        try {
            memory.maintain(kbId, conversationId);
        } catch (RuntimeException e) {
            log.warn("[agent] 会话维护待重试 conversationId={}: {}", conversationId,
                    e.getClass().getSimpleName());
        }
    }

    private String systemPrompt(String kbId) {
        return "你是企业运维智能助手。你可以调用工具获取信息："
                + "kb_search 用于检索企业知识库，get_today_inspection 仅提供静态巡检演示数据，"
                + "count_kb_documents 用于统计知识库文档。当前知识库 ID 为 " + kbId + "。"
                + "回答时先调用工具获取事实，回答需简明、可执行，引用知识库内容时注明来源小节。"
                + "不要编造工具未返回的信息，不要将历史记录当作实时状态。";
    }

    // ---------------------------------------------------------------- 工具注册与执行

    private List<Map<String, Object>> toolSchemas() {
        List<Map<String, Object>> tools = new ArrayList<>();
        tools.add(fn("get_today_inspection", "查看巡检演示数据（静态样例，不是今日实时巡检结果）", Map.of(
                "type", "object", "properties", Map.of(), "required", List.of())));
        tools.add(fn("count_kb_documents", "统计知识库内的文档数量与各自入库状态", Map.of(
                "type", "object",
                "properties", Map.of("kbId", Map.of("type", "string", "description", "知识库 ID")),
                "required", List.of("kbId"))));
        if (Boolean.TRUE.equals(properties.effectiveAgent().mcpEnabled())) {
            for (McpClient.McpTool t : mcpClient.listTools()) {
                tools.add(fn(t.name(), t.description(), t.inputSchema()));
            }
        }
        return tools;
    }

    private Map<String, Object> fn(String name, String description, Object parameters) {
        return Map.of("type", "function", "function", Map.of(
                "name", name, "description", description, "parameters", parameters));
    }

    private String executeTool(String name, Map<String, Object> args, String fallbackKbId) {
        return switch (name) {
            case "get_today_inspection" -> ("【演示数据，非实时巡检记录】样例巡检在 08:00 / 20:00 完成："
                    + "水泵压力表、电机温升和接线盒密封正常。不能据此判断今日实际设备状态。");
            case "count_kb_documents" -> {
                String kbId = str(args, "kbId", fallbackKbId);
                requireCurrentKb(kbId, fallbackKbId);
                var docs = store.docsOfKb(kbId);
                StringBuilder sb = new StringBuilder("知识库 " + kbId + " 共 " + docs.size() + " 个文档：");
                docs.forEach(d -> sb.append('\n').append(d.name()).append(" -> ").append(d.status()));
                yield sb.toString();
            }
            case "kb_search" -> {
                String kbId = str(args, "kbId", fallbackKbId);
                requireCurrentKb(kbId, fallbackKbId);
                Map<String, Object> resolved = new LinkedHashMap<>(args);
                resolved.put("kbId", kbId);
                yield mcpClient.callTool(name, resolved);
            }
            default -> mcpClient.callTool(name, args); // 其余一律走 MCP 协议
        };
    }

    private void requireCurrentKb(String requested, String current) {
        if (!current.equals(requested)) {
            throw new IllegalArgumentException("工具只能访问当前会话的知识库");
        }
    }

    private String str(Map<String, Object> args, String key, String def) {
        Object v = args.get(key);
        return v == null || v.toString().isBlank() ? def : v.toString();
    }

    private String preview(String text) {
        String t = text == null ? "" : text.strip();
        return t.length() <= 120 ? t : t.substring(0, 120) + "…";
    }
}
