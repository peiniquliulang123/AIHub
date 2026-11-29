package com.aihub.rag.memory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import com.aihub.rag.chat.GatewayChatClient;
import com.aihub.rag.config.RagProperties;
import com.aihub.rag.embed.EmbeddingClient;
import com.aihub.rag.store.JdbcRecordStore;
import com.aihub.rag.support.TestDatabase;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;

class ConversationMemoryTest {
    @Test
    void immutableHistoryOutlivesTheWorkingWindowAndNewConnections() {
        Fixture f = new Fixture();
        String originalToolResult = "设备报告".repeat(5000);
        List<Map<String, Object>> toolTurn = List.of(
                Map.of("role", "system", "content", "transient system"),
                Map.of("role", "user", "content", "诊断设备"),
                Map.of("role", "assistant", "tool_calls", List.of(Map.of("id", "call-1"))),
                Map.of("role", "tool", "tool_call_id", "call-1", "content", originalToolResult),
                Map.of("role", "assistant", "content", "结论"));
        f.memory.archive("kb", "conversation", "turn-0", toolTurn);
        f.memory.archive("kb", "conversation", "turn-0", toolTurn);
        for (int i = 1; i < 9; i++) {
            f.memory.archive("kb", "conversation", "turn-" + i, turn("问题" + i, "回答" + i));
        }
        ConversationMemory reopened = f.reopen();
        assertThat(reopened.status("kb", "conversation").archivedTurns()).isEqualTo(9);
        assertThat(reopened.context("kb", "conversation", "下一问").turns())
                .extracting(ConversationMemory.Turn::turnId).containsExactly(
                        "turn-3", "turn-4", "turn-5", "turn-6", "turn-7", "turn-8");
        var first = reopened.turns("kb", "conversation", 0, 1).get(0);
        assertThat(first.messages()).hasSize(4).noneMatch(m -> "system".equals(m.get("role")));
        assertThat(first.messages().get(2).get("content")).isEqualTo(originalToolResult);
        assertThat(reopened.turns("kb", "conversation", first.sequence(), 100)).hasSize(8);
        assertThatThrownBy(() -> reopened.archive("kb", "conversation", "turn-0", turn("changed", "answer")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> reopened.context("other-kb", "conversation", "问题"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("其他知识库");
        verify(f.chat, never()).blocking(any(), any(Duration.class));
        verify(f.embeddings, never()).embed(any(), any(Duration.class), anyInt());
    }

    @Test
    void rawArchiveRejectsOrphanToolResultsAndIncompleteTurns() {
        Fixture f = new Fixture();
        assertThatThrownBy(() -> f.memory.archive("kb", "c", "orphan", List.of(
                Map.of("role", "user", "content", "question"),
                Map.of("role", "tool", "tool_call_id", "missing", "content", "result"),
                Map.of("role", "assistant", "content", "answer"))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("没有匹配");
        assertThatThrownBy(() -> f.memory.archive("kb", "c", "pending", List.of(
                Map.of("role", "user", "content", "question"),
                Map.of("role", "assistant", "tool_calls", List.of(Map.of("id", "pending"))))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("尚未配齐");
        List<Map<String, Object>> twoTurns = new ArrayList<>(turn("a", "a"));
        twoTurns.addAll(turn("b", "b"));
        assertThatThrownBy(() -> f.memory.archive("kb", "c", "two-turns", twoTurns))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("当前一轮");
    }

    @Test
    void automaticFactsNeedVerbatimUserEvidenceAndAreRecalledBeyondRecentTurns() {
        Fixture f = new Fixture();
        f.memory.archive("kb", "c", "original", turn("我使用 Java，喜欢咖啡", "我推断用户喜欢 Python 和茶"));
        when(f.chat.blocking(any(), any(Duration.class))).thenReturn(f.response("用户使用 Java。", List.of(
                fact("language", "Java", "我使用 Java", "original"),
                fact("drink", "茶", "用户喜欢 Python 和茶", "original"),
                fact("inference", "Rust", "我使用 Java", "original"),
                fact("missing-source", "Java", "我使用 Java", "not-a-turn"))));
        f.memory.maintain("kb", "c");
        assertThat(f.memory.facts("kb", "c")).singleElement().satisfies(fact -> {
            assertThat(fact.key()).isEqualTo("language");
            assertThat(fact.value()).isEqualTo("Java");
            assertThat(fact.sourceTurnId()).isEqualTo("original");
            assertThat(fact.embeddingReady()).isTrue();
        });
        for (int i = 0; i < 7; i++) {
            f.memory.archive("kb", "c", "filler-" + i, turn("无关的新任务" + i, "完成"));
        }
        var context = f.reopen().context("kb", "c", "JDK 编程偏好是什么");
        assertThat(context.turns()).noneMatch(t -> t.turnId().equals("original"));
        assertThat(context.memories()).singleElement().satisfies(memory -> {
            assertThat(memory.value()).isEqualTo("Java");
            assertThat(memory.score()).isGreaterThan(0.8);
        });
        // JDK shares no lexical term with language/Java: the vector path must be responsible.
        verify(f.embeddings).embed(org.mockito.ArgumentMatchers.eq(List.of("JDK 编程偏好是什么")),
                org.mockito.ArgumentMatchers.eq(Duration.ofSeconds(10)), org.mockito.ArgumentMatchers.eq(1));
        assertThat(context.summary()).isEqualTo("用户使用 Java。");
        assertThat(f.memory.context("other-kb", "isolated", "JDK 编程偏好是什么").memories()).isEmpty();
    }

    @Test
    void maintenanceFailureLeavesARecoverableWatermarkAndDoesNotLoseTheAnswer() {
        Fixture f = new Fixture();
        f.memory.archive("kb", "c", "turn", turn("我使用 Java", "已记住"));
        when(f.chat.blocking(any(), any(Duration.class)))
                .thenThrow(new IllegalStateException("upstream unavailable SECRET"))
                .thenReturn(f.response("用户使用 Java。", List.of(fact("language", "Java", "我使用 Java", "turn"))));
        f.memory.maintain("kb", "c");
        var failed = f.memory.status("kb", "c");
        assertThat(failed.summaryThrough()).isZero();
        assertThat(failed.pendingTurns()).isEqualTo(1);
        assertThat(failed.maintenanceError()).contains("IllegalStateException").doesNotContain("SECRET");
        assertThat(f.reopen().turns("kb", "c", 0, 20).get(0).messages()).isEqualTo(turn("我使用 Java", "已记住"));
        f.memory.maintain("kb", "c");
        assertThat(f.memory.status("kb", "c").pendingTurns()).isZero();
        assertThat(f.memory.status("kb", "c").maintenanceError()).isNull();
        verify(f.chat, org.mockito.Mockito.times(2)).blocking(any(),
                org.mockito.ArgumentMatchers.eq(Duration.ofSeconds(20)));
    }

    @Test
    void deletionPreventsAnAlreadyRunningExtractionFromResurrectingTheFact() throws Exception {
        Fixture f = new Fixture();
        f.memory.archive("kb", "c", "first", turn("我使用 Java", "已记住"));
        CountDownLatch modelEntered = new CountDownLatch(1);
        CountDownLatch modelReleased = new CountDownLatch(1);
        when(f.chat.blocking(any(), any(Duration.class))).thenAnswer(call -> {
            modelEntered.countDown();
            if (!modelReleased.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("test timed out");
            }
            return f.response("用户使用 Java。", List.of(fact("language", "Java", "我使用 Java", "first")));
        });
        var executor = Executors.newSingleThreadExecutor();
        try {
            var pending = executor.submit(() -> f.memory.maintain("kb", "c"));
            assertThat(modelEntered.await(5, TimeUnit.SECONDS)).isTrue();
            f.memory.deleteFact("kb", "c", "language");
            modelReleased.countDown();
            pending.get(5, TimeUnit.SECONDS);
            assertThat(f.memory.facts("kb", "c")).isEmpty();
        } finally {
            modelReleased.countDown();
            executor.shutdownNow();
        }
        f.memory.archive("kb", "c", "new-statement", turn("我现在使用 Kotlin", "已更新"));
        when(f.chat.blocking(any(), any(Duration.class))).thenReturn(f.response("用户现在使用 Kotlin。",
                List.of(fact("language", "Kotlin", "我现在使用 Kotlin", "new-statement"))));
        f.memory.maintain("kb", "c");
        assertThat(f.memory.facts("kb", "c")).singleElement().extracting(ConversationMemory.Fact::value).isEqualTo("Kotlin");
    }

    @Test
    void hugeTurnsAreProjectedForMaintenanceButNeverTruncatedInStorage() throws Exception {
        Fixture f = new Fixture();
        String user = "原始问题，包含转义引号\"和中文。".repeat(5000);
        String tool = "工具结果".repeat(10000);
        f.memory.archive("kb", "c", "large", List.of(Map.of("role", "user", "content", user),
                Map.of("role", "assistant", "tool_calls", List.of(Map.of("id", "call"))),
                Map.of("role", "tool", "tool_call_id", "call", "content", tool),
                Map.of("role", "assistant", "content", "结论".repeat(10000))));
        when(f.chat.blocking(any(), any(Duration.class))).thenReturn(f.response("有一轮很长的诊断。", List.of()));
        f.memory.maintain("kb", "c");
        @SuppressWarnings("rawtypes")
        ArgumentCaptor<Map> request = ArgumentCaptor.forClass(Map.class);
        verify(f.chat).blocking(request.capture(), any(Duration.class));
        assertThat(f.mapper.writeValueAsString(request.getValue()).getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(6000);
        assertThat(f.memory.status("kb", "c").pendingTurns()).isZero();
        var raw = f.reopen().turns("kb", "c", 0, 1).get(0).messages();
        assertThat(raw.get(0).get("content")).isEqualTo(user);
        assertThat(raw.get(2).get("content")).isEqualTo(tool);
    }

    @Test
    void unavailableOrChangedEmbeddingsHaveLexicalFallbackAndCanBeRebuilt() {
        Fixture f = new Fixture();
        when(f.embeddings.embed(any(), any(Duration.class), anyInt())).thenThrow(new IllegalStateException("offline"));
        f.memory.putFact("kb", "c", "language", "Java");
        assertThat(f.memory.facts("kb", "c").get(0).embeddingReady()).isFalse();
        assertThat(f.memory.context("kb", "c", "Java 语言").memories()).hasSize(1);
        assertThat(f.memory.context("kb", "c", "没有相关词面证据").memories()).isEmpty();
        f.stubEmbeddings();
        f.memory.maintain("kb", "c");
        assertThat(f.memory.facts("kb", "c").get(0).embeddingReady()).isTrue();
        ConversationMemory changed = new ConversationMemory(f.jdbc, f.mapper, f.chat, f.embeddings,
                properties("different-model"), MemorySettings.defaults());
        assertThat(changed.facts("kb", "c").get(0).embeddingReady()).isFalse();
        assertThat(changed.context("kb", "c", "JDK 偏好").memories()).isEmpty();
        changed.maintain("kb", "c");
        assertThat(changed.context("kb", "c", "JDK 偏好").memories()).hasSize(1);
        verify(f.chat, never()).blocking(any(), any(Duration.class));
    }

    @Test
    void importsLegacySnapshotsIdempotentlyWithoutCallingProviders() {
        Fixture f = new Fixture();
        List<Map<String, Object>> messages = new ArrayList<>();
        messages.add(Map.of("role", "system", "content", "old prompt"));
        messages.addAll(turn("第一问", "第一答"));
        messages.addAll(turn("第二问", "第二答"));
        new JdbcRecordStore(f.jdbc, f.mapper).put("conversation", "legacy-id", Map.of("kbId", "kb", "messages", messages));
        f.memory.importLegacyConversations();
        f.reopen().importLegacyConversations();
        assertThat(f.memory.turns("kb", "legacy-id", 0, 100))
                .extracting(ConversationMemory.Turn::turnId).containsExactly("legacy:legacy-id:0", "legacy:legacy-id:1");
        assertThat(f.memory.status("kb", "legacy-id").pendingTurns()).isEqualTo(2);
        verify(f.chat, never()).blocking(any(), any(Duration.class));
        verify(f.embeddings, never()).embed(any(), any(Duration.class), anyInt());
    }

    @Test
    void anOrdinaryLaterTurnRepairsFactsWhoseInitialEmbeddingFailed() {
        Fixture f = new Fixture();
        f.memory.archive("kb", "c", "original", turn("我使用 Java", "已记住"));
        when(f.chat.blocking(any(), any(Duration.class))).thenReturn(f.response("用户使用 Java。",
                List.of(fact("language", "Java", "我使用 Java", "original"))));
        when(f.embeddings.embed(any(), any(Duration.class), anyInt())).thenThrow(new IllegalStateException("offline"));
        f.memory.maintain("kb", "c");
        assertThat(f.memory.facts("kb", "c").get(0).embeddingReady()).isFalse();
        assertThat(f.memory.status("kb", "c").pendingTurns()).isZero();
        f.stubEmbeddings();
        f.memory.archive("kb", "c", "later", turn("另一个普通问题", "完成"));
        when(f.chat.blocking(any(), any(Duration.class))).thenReturn(f.response("用户使用 Java，后续任务完成。", List.of()));
        f.memory.maintain("kb", "c");
        assertThat(f.memory.facts("kb", "c").get(0).embeddingReady()).isTrue();
        assertThat(f.memory.status("kb", "c").maintenanceError()).isNull();
    }

    @Test
    void concurrentCompletionsAppendEveryTurnInsteadOfOverwritingASnapshot() throws Exception {
        Fixture f = new Fixture();
        var executor = Executors.newFixedThreadPool(4);
        try {
            var futures = new ArrayList<java.util.concurrent.Future<?>>();
            for (int i = 0; i < 16; i++) {
                int id = i;
                futures.add(executor.submit(() -> f.memory.archive("kb", "c", "turn-" + id, turn("问题" + id, "答"))));
            }
            for (var future : futures) {
                future.get(10, TimeUnit.SECONDS);
            }
        } finally {
            executor.shutdownNow();
        }
        assertThat(f.reopen().turns("kb", "c", 0, 100)).hasSize(16)
                .extracting(ConversationMemory.Turn::turnId).doesNotHaveDuplicates();
    }

    @Test
    void activeFactCapacityEvictsTheOldestSourceAndManualUpdatesKeepTheirEvidence() {
        Fixture f = new Fixture();
        ConversationMemory limited = new ConversationMemory(f.jdbc, f.mapper, f.chat, f.embeddings,
                properties("test-model"), new MemorySettings(6, 2, 2, 0.65, 6000, 1200, 20, 8));
        limited.putFact("kb", "c", "first", "Java");
        limited.archive("kb", "c", "turn-1", turn("新任务", "答"));
        limited.putFact("kb", "c", "second", "Rust");
        limited.archive("kb", "c", "turn-2", turn("又一任务", "答"));
        limited.putFact("kb", "c", "third", "Kotlin");
        assertThat(limited.facts("kb", "c")).extracting(ConversationMemory.Fact::key).containsExactly("third", "second");
        var updated = limited.putFact("kb", "c", "second", "Java");
        assertThat(updated.evidence()).isEqualTo("Java");
        assertThat(updated.sourceTurnId()).startsWith("manual:");
        assertThat(limited.facts("kb", "c")).hasSize(2);
    }

    @Test
    void laterMaintenanceContinuesFromItsDurableWatermarkInsteadOfReprocessingTheBacklog() throws Exception {
        Fixture f = new Fixture();
        for (int i = 0; i < 21; i++) {
            f.memory.archive("kb", "c", "pending-" + i, turn("question-" + i, "answer"));
        }
        when(f.chat.blocking(any(), any(Duration.class)))
                .thenReturn(f.response("首批完成。", List.of()))
                .thenReturn(f.response("全部完成。", List.of()));
        f.memory.maintain("kb", "c");
        assertThat(f.memory.status("kb", "c").pendingTurns()).isEqualTo(1);
        f.reopen().maintain("kb", "c");
        assertThat(f.memory.status("kb", "c").pendingTurns()).isZero();
        @SuppressWarnings("rawtypes")
        ArgumentCaptor<Map> requests = ArgumentCaptor.forClass(Map.class);
        verify(f.chat, org.mockito.Mockito.times(2)).blocking(requests.capture(), any(Duration.class));
        JsonNode second = f.mapper.valueToTree(requests.getAllValues().get(1));
        JsonNode input = f.mapper.readTree(second.path("messages").path(1).path("content").asText());
        assertThat(input.path("previousSummary").asText()).isEqualTo("首批完成。");
        assertThat(input.path("turns").size()).isEqualTo(1);
        assertThat(input.path("turns").path(0).path("turnId").asText()).isEqualTo("pending-20");
    }

    @Test
    void aLateAutomaticExtractionCannotOverwriteAManualCorrection() {
        Fixture f = new Fixture();
        f.memory.archive("kb", "c", "original", turn("我使用 Java", "已记住"));
        when(f.chat.blocking(any(), any(Duration.class))).thenAnswer(call -> {
            // The explicit edit commits after maintenance read its source and before the provider returns.
            f.memory.putFact("kb", "c", "language", "Kotlin");
            return f.response("旧轮提及 Java。", List.of(fact("language", "Java", "我使用 Java", "original")));
        });
        f.memory.maintain("kb", "c");
        assertThat(f.memory.facts("kb", "c")).singleElement().satisfies(fact -> {
            assertThat(fact.value()).isEqualTo("Kotlin");
            assertThat(fact.evidence()).isEqualTo("Kotlin");
            assertThat(fact.sourceTurnId()).startsWith("manual:");
        });
    }

    private static List<Map<String, Object>> turn(String user, String answer) {
        return List.of(Map.of("role", "user", "content", user), Map.of("role", "assistant", "content", answer));
    }

    private static Map<String, Object> fact(String key, String value, String evidence, String turnId) {
        return Map.of("key", key, "value", value, "evidence", evidence, "sourceTurnId", turnId);
    }

    private static RagProperties properties(String model) {
        return new RagProperties(List.of(), null, new RagProperties.Dashscope("http://embedding.test", "test-key", model, 3,
                null, null, false), null, null);
    }

    private static class Fixture {
        final JdbcTemplate jdbc = TestDatabase.jdbc();
        final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
        final GatewayChatClient chat = mock(GatewayChatClient.class);
        final EmbeddingClient embeddings = mock(EmbeddingClient.class);
        final ConversationMemory memory;

        Fixture() {
            stubEmbeddings();
            memory = reopen();
        }

        void stubEmbeddings() {
            when(embeddings.embed(any(), any(Duration.class), anyInt())).thenAnswer(call -> {
                List<String> texts = call.getArgument(0);
                return texts.stream().map(text -> text.contains("Java") || text.contains("JDK")
                        ? new float[]{1, 0, 0} : new float[]{0, 1, 0}).toArray(float[][]::new);
            });
        }

        ConversationMemory reopen() {
            // A new JdbcTemplate uses fresh H2 connections to the same durable fixture.
            return new ConversationMemory(new JdbcTemplate(jdbc.getDataSource()), mapper, chat, embeddings,
                    properties("test-model"), MemorySettings.defaults());
        }

        JsonNode response(String summary, List<Map<String, Object>> facts) {
            try {
                return mapper.valueToTree(Map.of("choices", List.of(Map.of("message", Map.of("content",
                        mapper.writeValueAsString(Map.of("summary", summary, "memories", facts)))))));
            } catch (java.io.IOException failure) {
                throw new AssertionError(failure);
            }
        }
    }
}
