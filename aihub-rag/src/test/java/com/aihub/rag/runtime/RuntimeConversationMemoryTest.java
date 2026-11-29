package com.aihub.rag.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import com.aihub.rag.agent.AgentService;
import com.aihub.rag.agent.McpClient;
import com.aihub.rag.chat.GatewayChatClient;
import com.aihub.rag.config.RagProperties;
import com.aihub.rag.embed.EmbeddingClient;
import com.aihub.rag.memory.ConversationMemory;
import com.aihub.rag.memory.MemorySettings;
import com.aihub.rag.store.JdbcRagStore;
import com.aihub.rag.support.TestDatabase;
import com.aihub.rag.support.TestMemory;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Tests the two actual consumers against the same SQL memory, independent of model quality. */
class RuntimeConversationMemoryTest {
    @TempDir Path dir;
    private final ObjectMapper mapper = new ObjectMapper();
    private final RagProperties properties = new RagProperties(null, null, null, null,
            new RagProperties.Agent("http://unused/mcp", false, 3));
    private final RuntimeSettings settings = RuntimeSettings.of(8, 8, 100_000, 60_000, true, "create_ticket");

    @Test
    void legacyAndRuntimeShareTurnsWithoutArchivingProjectedHistoryAgain() throws Exception {
        var jdbc = TestDatabase.jdbc();
        var store = new JdbcRagStore(jdbc);
        String kb = store.createKb("shared conversation").id();
        GatewayChatClient gateway = gateway();
        List<JsonNode> legacyRequests = new ArrayList<>();
        when(gateway.blocking(anyMap())).thenAnswer(call -> {
            legacyRequests.add(mapper.valueToTree(call.getArgument(0)));
            return mapper.readTree(TestModels.text("LEGACY_REPLY"));
        });
        var memory = memory(jdbc, gateway);
        var legacy = new AgentService(properties, gateway, mock(McpClient.class), store, memory,
                mapper, TestMemory.contexts(mapper));
        String conversation = legacy.chat(kb, "USER_JAVA_MARKER", null, null).conversationId();
        var model = new TestModels.Scripted(TestModels.plan("continue", null), TestModels.text("RUNTIME_REPLY"));
        var runs = new FileRunStore(mapper, dir.toString());
        AgentRuntime runtime = runtime(runs, model, memory);
        try {
            AgentRun run = runtime.submit(kb, "继续刚才的话题", conversation);
            await(run);
            assertThat(run.stateEnum()).isEqualTo(RunState.SUCCEEDED);
            assertThat(RunView.of(run, settings).conversationId()).isEqualTo(conversation);
            assertThat(model.requests()).allSatisfy(request ->
                    assertThat(request.get("messages").toString()).contains("USER_JAVA_MARKER", "LEGACY_REPLY"));
            assertThat(run.messages).noneMatch(message -> "LEGACY_REPLY".equals(message.get("content")));
            assertThat(run.memoryContext.turns()).hasSize(1);
            AgentRun loaded = new FileRunStore(mapper, dir.toString()).get(run.id);
            assertThat(loaded.memoryContext).isEqualTo(run.memoryContext);

            legacy.chat(kb, "现在接回同步入口", conversation, null);
            assertThat(legacyRequests.get(1).path("messages").toString()).contains("RUNTIME_REPLY");
            var turns = memory.turns(kb, conversation, 0, 100);
            assertThat(turns).hasSize(3);
            assertThat(turns).allSatisfy(turn -> assertThat(turn.messages().stream()
                    .filter(message -> "user".equals(message.get("role"))).count()).isEqualTo(1));
        } finally {
            runtime.close();
        }
    }

    @Test
    void bootRepairsCommittedCompletionWithoutCallingModelOrDuplicatingTurns() {
        var jdbc = TestDatabase.jdbc();
        String kb = new JdbcRagStore(jdbc).createKb("repair publication").id();
        var memory = memory(jdbc, gateway());
        var runs = new FileRunStore(mapper, dir.toString());
        AgentRun done = runs.create(kb, "问题", "repair-conversation");
        done.messages.add(Map.of("role", "user", "content", "问题"));
        done.messages.add(Map.of("role", "assistant", "content", "COMMITTED_ANSWER"));
        done.answer = "COMMITTED_ANSWER";
        done.transition(RunState.SUCCEEDED);
        runs.save(done); // Simulates a crash immediately after the terminal checkpoint, before archive().
        AgentRun failed = runs.create(kb, "失败任务", "repair-conversation");
        failed.messages.add(Map.of("role", "user", "content", "失败任务"));
        failed.messages.add(Map.of("role", "assistant", "content", "不应进入已完成会话"));
        failed.answer = "不应进入已完成会话";
        failed.transition(RunState.FAILED);
        runs.save(failed);
        var model = new TestModels.Scripted();
        AgentRuntime restarted = runtime(new FileRunStore(mapper, dir.toString()), model, memory);
        try {
            restarted.recoverOnBoot();
            restarted.recoverOnBoot();
            assertThat(memory.turns(kb, "repair-conversation", 0, 100)).singleElement()
                    .satisfies(turn -> assertThat(turn.turnId()).isEqualTo(done.id));
            assertThat(memory.status(kb, "repair-conversation").pendingTurns()).isEqualTo(1);
            assertThat(model.requestCount()).isZero();
        } finally {
            restarted.close();
        }
    }

    private GatewayChatClient gateway() {
        GatewayChatClient gateway = mock(GatewayChatClient.class);
        try {
            when(gateway.blocking(anyMap(), any(Duration.class)))
                    .thenReturn(mapper.readTree(TestModels.text("{\"summary\":\"已交流，后续以原文为准\",\"memories\":[]}")));
        } catch (java.io.IOException failure) {
            throw new AssertionError(failure);
        }
        return gateway;
    }

    private ConversationMemory memory(org.springframework.jdbc.core.JdbcTemplate jdbc, GatewayChatClient gateway) {
        return new ConversationMemory(jdbc, mapper, gateway, mock(EmbeddingClient.class), properties,
                MemorySettings.defaults());
    }

    private AgentRuntime runtime(RunStore store, ChatModel model, ConversationMemory memory) {
        return new AgentRuntime(store, model, new ToolRegistry(List.of(), List.of(), settings), settings,
                properties, mapper, memory, TestMemory.contexts(mapper));
    }

    private static void await(AgentRun run) throws InterruptedException {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < until) {
            if (run.stateEnum().terminal()) {
                return;
            }
            Thread.sleep(10);
        }
        throw new AssertionError("Runtime did not finish: " + run.state);
    }
}
