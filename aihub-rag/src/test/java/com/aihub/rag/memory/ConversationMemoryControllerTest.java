package com.aihub.rag.memory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import com.aihub.rag.chat.GatewayChatClient;
import com.aihub.rag.config.RagProperties;
import com.aihub.rag.embed.EmbeddingClient;
import com.aihub.rag.kb.KnowledgeBase;
import com.aihub.rag.store.RagStore;
import com.aihub.rag.support.TestDatabase;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class ConversationMemoryControllerTest {
    @Test
    void managesEvidenceBackedFactsAndPaginatesRawHistoryThroughTheHttpContract() throws Exception {
        Fixture f = new Fixture();
        f.memory.archive("kb", "chat", "first", turn("原文第一问", "原文第一答"));
        f.memory.archive("kb", "chat", "second", turn("原文第二问", "原文第二答"));
        f.http.perform(get("/v1/conversations/chat").param("kbId", "kb"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.archivedTurns").value(2))
                .andExpect(jsonPath("$.pendingTurns").value(2));
        var firstPage = f.http.perform(get("/v1/conversations/chat/turns").param("kbId", "kb").param("limit", "1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$[0].turnId").value("first"))
                .andExpect(jsonPath("$[0].messages[0].content").value("原文第一问"))
                .andReturn().getResponse().getContentAsString();
        long after = f.mapper.readTree(firstPage).path(0).path("sequence").asLong();
        f.http.perform(get("/v1/conversations/chat/turns").param("kbId", "kb").param("afterSequence", Long.toString(after)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].turnId").value("second"));
        f.http.perform(put("/v1/conversations/chat/memories/language").param("kbId", "kb")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"value\":\"Java\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.value").value("Java"))
                .andExpect(jsonPath("$.evidence").value("Java"))
                .andExpect(jsonPath("$.embeddingReady").value(true));
        f.http.perform(get("/v1/conversations/chat/memories").param("kbId", "kb"))
                .andExpect(status().isOk()).andExpect(jsonPath("$[0].key").value("language"));
        f.http.perform(delete("/v1/conversations/chat/memories/language").param("kbId", "kb"))
                .andExpect(status().isNoContent());
        f.http.perform(get("/v1/conversations/chat/memories").param("kbId", "kb"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(0));
        // Removing a long-term fact deliberately leaves the original transcript available.
        assertThat(f.memory.turns("kb", "chat", 0, 100)).hasSize(2);
    }

    @Test
    void rejectsCrossKnowledgeBaseReadsUnknownKnowledgeBasesAndInvalidPagination() throws Exception {
        Fixture f = new Fixture();
        f.memory.context("kb", "chat", "初始化");
        f.http.perform(get("/v1/conversations/chat").param("kbId", "other-kb"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error").value("conversationId 属于其他知识库，请创建新会话"));
        f.http.perform(get("/v1/conversations/chat").param("kbId", "missing"))
                .andExpect(status().isBadRequest());
        f.http.perform(get("/v1/conversations/chat/turns").param("kbId", "kb").param("limit", "101"))
                .andExpect(status().isBadRequest());
        f.http.perform(put("/v1/conversations/chat/memories/language").param("kbId", "kb")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"value\":\"\"}"))
                .andExpect(status().isBadRequest());
    }

    private static List<Map<String, Object>> turn(String user, String answer) {
        return List.of(Map.of("role", "user", "content", user), Map.of("role", "assistant", "content", answer));
    }

    private static class Fixture {
        final ObjectMapper mapper = new ObjectMapper();
        final ConversationMemory memory;
        final MockMvc http;

        Fixture() {
            EmbeddingClient embeddings = mock(EmbeddingClient.class);
            when(embeddings.embed(any(), any(Duration.class), anyInt())).thenAnswer(call -> {
                List<String> texts = call.getArgument(0);
                return texts.stream().map(text -> new float[]{1, 0, 0}).toArray(float[][]::new);
            });
            RagProperties properties = new RagProperties(List.of(), null,
                    new RagProperties.Dashscope("http://test", "test", "test", 3, null, null, false), null, null);
            memory = new ConversationMemory(TestDatabase.jdbc(), mapper, mock(GatewayChatClient.class), embeddings,
                    properties, MemorySettings.defaults());
            RagStore store = mock(RagStore.class);
            when(store.kb("kb")).thenReturn(Optional.of(new KnowledgeBase("kb", "测试知识库", Instant.now())));
            when(store.kb("other-kb")).thenReturn(Optional.of(new KnowledgeBase("other-kb", "其他知识库", Instant.now())));
            http = MockMvcBuilders.standaloneSetup(new ConversationMemoryController(memory, store)).build();
        }
    }
}
