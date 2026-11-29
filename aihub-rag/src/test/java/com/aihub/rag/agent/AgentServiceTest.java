package com.aihub.rag.agent;

import com.aihub.rag.support.TestMemory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.aihub.rag.chat.GatewayChatClient;
import com.aihub.rag.config.RagProperties;
import com.aihub.rag.memory.ConversationMemory;
import com.aihub.rag.store.InMemoryRagStore;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/** 使用模型协议消息作输入，验证工具循环和真实消息历史，而非实现中的内部计数。 */
class AgentServiceTest {

    private final ObjectMapper json = new ObjectMapper();
    private final GatewayChatClient gateway = mock(GatewayChatClient.class);
    private final McpClient mcp = mock(McpClient.class);
    private final InMemoryRagStore store = new InMemoryRagStore();
    private final ConversationMemory memory = TestMemory.empty();
    private final String kbId = store.createKb("运维").id();

    private AgentService agent(int maxRounds) {
        var properties = new RagProperties(null, null, null, null,
                new RagProperties.Agent("http://localhost/mcp", true, maxRounds));
        return new AgentService(properties, gateway, mcp, store, memory, json, TestMemory.contexts(json));
    }

    private JsonNode answer(String content) {
        return json.valueToTree(Map.of("choices", List.of(Map.of("message", Map.of("role", "assistant", "content", content)))));
    }

    private JsonNode call(String name, String arguments) {
        return json.valueToTree(Map.of("choices", List.of(Map.of("message", Map.of("role", "assistant", "tool_calls",
                List.of(Map.of("id", "call-1", "type", "function", "function", Map.of("name", name, "arguments", arguments))))))));
    }

    @Test
    void kbSearchUsesMcpAndFeedsItsResultBackWithMatchingCallId() {
        when(mcp.listTools()).thenReturn(List.of(new McpClient.McpTool("kb_search", "检索", json.createObjectNode())));
        when(mcp.callTool(eq("kb_search"), anyMap())).thenReturn("[1] 冷却水泵：检查压力表");
        List<JsonNode> requests = new ArrayList<>();
        when(gateway.blocking(any())).thenAnswer(invocation -> {
            requests.add(json.valueToTree(invocation.getArgument(0)));
            return requests.size() == 1 ? call("kb_search", "{\"query\":\"水泵\"}") : answer("检查冷却水泵[1]");
        });
        AgentService.AgentResult result = agent(3).chat(kbId, "水泵怎么检查", null, null);
        assertThat(result.answer()).contains("冷却水泵");
        assertThat(result.trace()).hasSize(1);
        assertThat(result.trace().get(0).tool()).isEqualTo("kb_search");
        verify(mcp).callTool("kb_search", Map.of("query", "水泵", "kbId", kbId));
        JsonNode tool = java.util.stream.StreamSupport.stream(
                requests.get(1).path("messages").spliterator(), false)
                .filter(m -> "tool".equals(m.path("role").asText())).findFirst().orElseThrow();
        assertThat(tool.path("role").asText()).isEqualTo("tool");
        assertThat(tool.path("tool_call_id").asText()).isEqualTo("call-1");
        assertThat(tool.path("content").asText()).contains("检查压力表");
    }

    @Test
    void toolFailureBecomesAResultForModelSelfCorrection() {
        when(mcp.listTools()).thenReturn(List.of(new McpClient.McpTool("kb_search", "检索", json.createObjectNode())));
        when(mcp.callTool(anyString(), anyMap())).thenThrow(new IllegalStateException("上游不可用"));
        when(gateway.blocking(any())).thenReturn(call("kb_search", "{\"query\":\"水泵\"}"), answer("检索暂不可用"));
        var result = agent(3).chat(kbId, "查询", null, null);
        assertThat(result.trace().get(0).resultPreview()).contains("工具执行失败", "上游不可用");
        assertThat(result.answer()).isEqualTo("检索暂不可用");
    }

    @Test
    void roundLimitSavesFinalAnswerAndDoesNotPersistTheOneOffStopInstruction() {
        List<JsonNode> requests = new ArrayList<>();
        when(gateway.blocking(any())).thenAnswer(invocation -> {
            requests.add(json.valueToTree(invocation.getArgument(0)));
            return requests.size() == 1 ? call("get_today_inspection", "{}") : answer("这只是演示巡检数据");
        });
        var result = agent(1).chat(kbId, "巡检", null, null);
        assertThat(result.trace().get(0).resultPreview()).contains("演示数据", "非实时");
        assertThat(requests.get(1).has("tools")).isFalse();
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Map<String, Object>>> transcript = ArgumentCaptor.forClass(List.class);
        verify(memory).archive(eq(kbId), eq(result.conversationId()), anyString(), transcript.capture());
        assertThat(transcript.getValue()).anyMatch(m -> "这只是演示巡检数据".equals(m.get("content")));
        assertThat(transcript.getValue()).noneMatch(m -> String.valueOf(m.get("content")).contains("已达工具调用轮次上限"));
    }

    @Test
    void inventedToolsCannotReachMcp() {
        when(gateway.blocking(any())).thenReturn(call("unregistered", "{}"), answer("无法调用该工具"));
        var result = agent(2).chat(kbId, "调用未注册工具", null, null);
        assertThat(result.trace().get(0).resultPreview()).contains("工具未注册");
        verify(mcp, never()).callTool(anyString(), anyMap());
    }
}
