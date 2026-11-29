package com.aihub.rag.agent;

import com.aihub.rag.support.TestDatabase;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.aihub.rag.store.JdbcRecordStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

/** 截窗必须保留完整用户轮次，否则 OpenAI 会拒绝孤立的 tool 消息。 */
class ConversationStoreTest {

    @Test
    void oldTurnsAreRemovedAtUserBoundaryWithToolPairsIntact() {
        ConversationStore store = new ConversationStore(TestDatabase.records());
        List<Map<String, Object>> messages = new ArrayList<>();
        messages.add(Map.of("role", "system", "content", "系统提示"));
        for (int i = 0; i < 8; i++) {
            messages.add(Map.of("role", "user", "content", "问题" + i));
            messages.add(Map.of("role", "assistant", "tool_calls", List.of(Map.of("id", "call-" + i))));
            messages.add(Map.of("role", "tool", "tool_call_id", "call-" + i, "content", "结果"));
            messages.add(Map.of("role", "assistant", "content", "回答" + i));
        }
        store.save("conversation", "kb", messages);
        var loaded = store.load("conversation", "kb", "下一问");
        assertThat(loaded.get(0).get("role")).isEqualTo("system");
        assertThat(loaded.get(1).get("role")).isEqualTo("user");
        assertThat(loaded).hasSizeLessThanOrEqualTo(15);
        Set<String> pending = new HashSet<>();
        for (Map<String, Object> message : loaded) {
            if (message.get("tool_calls") instanceof List<?> calls) {
                calls.forEach(c -> pending.add(String.valueOf(((Map<?, ?>) c).get("id"))));
            }
            if ("tool".equals(message.get("role"))) {
                assertThat(pending.remove(message.get("tool_call_id"))).isTrue();
            }
        }
        assertThat(pending).isEmpty();
    }

    @Test
    void aLongSingleTurnIsNeverCutThroughItsToolCalls() {
        ConversationStore store = new ConversationStore(TestDatabase.records());
        List<Map<String, Object>> messages = new ArrayList<>();
        messages.add(Map.of("role", "system", "content", "提示"));
        messages.add(Map.of("role", "user", "content", "复杂问题"));
        for (int i = 0; i < 10; i++) {
            messages.add(Map.of("role", "assistant", "tool_calls", List.of(Map.of("id", "c" + i))));
            messages.add(Map.of("role", "tool", "tool_call_id", "c" + i, "content", "结果"));
        }
        messages.add(Map.of("role", "assistant", "content", "最终答案"));
        store.save("conversation", "kb", messages);
        var loaded = store.load("conversation", "kb", "下一问");
        // 载入新一轮可整体淘汰过长的旧轮，但绝不能留下被截断的旧工具结果。
        assertThat(loaded.get(1).get("role")).isEqualTo("user");
        assertThat(loaded).noneMatch(m -> "tool".equals(m.get("role")));
    }

    @Test
    void conversationCannotBeReusedForAnotherKnowledgeBase() {
        ConversationStore store = new ConversationStore(TestDatabase.records());
        store.save("conversation", "kb-a", store.load(null, "kb-a", "问题"));
        assertThrows(IllegalArgumentException.class, () -> store.load("conversation", "kb-b", "问题"));
    }

    @Test
    void messagesAndKnowledgeBaseBindingSurviveFreshStore() {
        JdbcTemplate jdbc = TestDatabase.jdbc();
        ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
        ConversationStore original = new ConversationStore(new JdbcRecordStore(jdbc, mapper));
        var messages = original.load(null, "kb-a", "先查 E203");
        messages.add(Map.of("role", "assistant", "tool_calls", List.of(Map.of("id", "lookup"))));
        messages.add(Map.of("role", "tool", "tool_call_id", "lookup", "content", "处理流程"));
        messages.add(Map.of("role", "assistant", "content", "根据资料检查设备"));
        original.save("durable-conversation", "kb-a", messages);

        ConversationStore restarted = new ConversationStore(new JdbcRecordStore(
                new JdbcTemplate(jdbc.getDataSource()), mapper));
        var loaded = restarted.load("durable-conversation", "kb-a", "接下来呢？");
        assertThat(loaded).hasSize(6);
        assertThat(loaded.get(1).get("content")).isEqualTo("先查 E203");
        assertThat(loaded.get(3).get("tool_call_id")).isEqualTo("lookup");
        assertThat(loaded.get(5).get("content")).isEqualTo("接下来呢？");
        assertThrows(IllegalArgumentException.class,
                () -> restarted.load("durable-conversation", "kb-b", "跨库问题"));
        assertThrows(IllegalArgumentException.class,
                () -> restarted.save("durable-conversation", "kb-b", List.of(Map.of("role", "user"))));
        assertThat(original.load("durable-conversation", "kb-a", "再次查询").get(1).get("content"))
                .isEqualTo("先查 E203");
    }
}
