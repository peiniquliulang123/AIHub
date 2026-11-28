package com.aihub.rag.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

/** 截窗必须保留完整用户轮次，否则 OpenAI 会拒绝孤立的 tool 消息。 */
class ConversationStoreTest {

    @Test
    void oldTurnsAreRemovedAtUserBoundaryWithToolPairsIntact() {
        ConversationStore store = new ConversationStore();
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
        ConversationStore store = new ConversationStore();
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
        ConversationStore store = new ConversationStore();
        store.save("conversation", "kb-a", store.load(null, "kb-a", "问题"));
        assertThrows(IllegalArgumentException.class, () -> store.load("conversation", "kb-b", "问题"));
    }
}
