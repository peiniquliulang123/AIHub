package com.aihub.rag.runtime;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import com.aihub.rag.config.RagProperties;
import com.aihub.rag.runtime.tools.CreateTicketTool;
import com.aihub.rag.runtime.tools.TicketStore;
import com.aihub.rag.store.JdbcRecordStore;
import com.aihub.rag.support.TestDatabase;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;

/** SQL restart evidence uses freshly constructed run, record and business stores. */
class JdbcRunStoreTest {
    @TempDir Path directory;
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private final RuntimeSettings settings = RuntimeSettings.of(20, 20, 100_000, 60_000, true, "");
    private final List<AgentRuntime> runtimes = new ArrayList<>();

    @AfterEach
    void closeRuntimes() {
        runtimes.forEach(AgentRuntime::close);
    }

    @Test
    void snapshotsRetainApprovalMessagesBudgetAndReplayEventsAcrossFreshStores() {
        JdbcTemplate jdbc = TestDatabase.jdbc();
        JdbcRunStore before = store(jdbc);
        AgentRun run = before.create("kb-1", "查告警并创建工单", "conversation-1");
        run.messages.add(Map.of("role", "user", "content", run.question));
        run.messages.add(Map.of("role", "assistant", "tool_calls", List.of(Map.of("id", "c1"))));
        run.plan = List.of(PlanStep.of(0, "创建工单", "create_ticket"));
        run.pendingApprovals.add("c1");
        run.pendingResults.put("c0", "已检索");
        run.toolExecutions.put("c0", new ToolExecution("c0", "kb_search", Map.of("query", "告警"),
                "key", false, ToolExecution.RESULT, "已检索"));
        run.modelCalls = 3;
        run.toolCalls = 1;
        run.tokensEstimated = 1234;
        run.transition(RunState.WAITING_APPROVAL);
        run.event("approval_required", "c1");
        before.save(run);

        JdbcRunStore after = store(new JdbcTemplate(jdbc.getDataSource()));
        AgentRun loaded = after.get(run.id);
        assertNotSame(run, loaded);
        assertSame(loaded, after.get(run.id), "同一进程须复用运行对象及其互斥锁");
        assertNotNull(loaded.lock);
        assertEquals("conversation-1", loaded.conversationId);
        assertEquals(RunState.WAITING_APPROVAL, loaded.stateEnum());
        assertEquals(run.messages, loaded.messages);
        assertEquals(run.plan, loaded.plan);
        assertEquals(List.of("c1"), loaded.pendingApprovals);
        assertEquals(Map.of("c0", "已检索"), loaded.pendingResults);
        assertEquals(run.toolExecutions, loaded.toolExecutions);
        assertEquals(3, loaded.modelCalls);
        assertEquals(1, loaded.toolCalls);
        assertEquals(1234, loaded.tokensEstimated);
        assertEquals(run.eventsAfter(0), loaded.eventsAfter(0));
        assertEquals(List.of(loaded), after.findUnfinished());

        // Loaded containers must remain mutable for approvals and subsequent checkpoints.
        loaded.pendingApprovals.clear();
        loaded.answer = "完成";
        loaded.transition(RunState.SUCCEEDED);
        loaded.event("run_succeeded", "完成");
        after.save(loaded);
        JdbcRunStore finalStore = store(jdbc);
        assertEquals("完成", finalStore.get(run.id).answer);
        assertEquals(1, finalStore.get(run.id).eventsAfter(1).size());
        assertTrue(finalStore.findUnfinished().isEmpty());
        assertThrows(IllegalArgumentException.class, () -> finalStore.get("missing"));
    }

    @Test
    void unknownWriteRecoversFromDurableTicketAfterBothStoresRestartWithoutReexecuting() {
        JdbcTemplate jdbc = TestDatabase.jdbc();
        AtomicBoolean failResultSave = new AtomicBoolean();
        JdbcRecordStore recordsBefore = new JdbcRecordStore(jdbc, mapper) {
            @Override
            public void put(String type, String id, Object value) {
                if (value instanceof AgentRun run && run.toolExecutions.containsKey("c1")
                        && run.toolExecutions.get("c1").completed()
                        && failResultSave.compareAndSet(true, false)) {
                    throw new IllegalStateException("模拟写成功但结果检查点提交失败");
                }
                super.put(type, id, value);
            }
        };
        JdbcRunStore before = new JdbcRunStore(recordsBefore, mapper, legacyDirectory());
        AtomicInteger executions = new AtomicInteger();
        TicketStore ticketsBefore = new TicketStore(jdbc);
        AgentRuntime runtime = runtime(before, new TestModels.Scripted(
                TestModels.plan("创建", "create_ticket"),
                TestModels.toolCalls("c1", "create_ticket", "{\"title\":\"重启核实\"}")),
                countingTool(ticketsBefore, executions));
        AgentRun run = runtime.submit("kb-1", "创建工单", null);
        awaitUnlockedState(run, RunState.WAITING_APPROVAL);
        failResultSave.set(true);
        assertThrows(IllegalStateException.class, () -> runtime.approve(run.id, "c1", true, null));
        assertEquals(1, ticketsBefore.size());
        assertEquals(1, executions.get());
        String key = run.toolExecutions.get("c1").idempotencyKey();
        runtime.close();

        JdbcTemplate jdbcAfter = new JdbcTemplate(jdbc.getDataSource());
        JdbcRecordStore recordsAfter = new JdbcRecordStore(jdbcAfter, new ObjectMapper().findAndRegisterModules());
        JdbcRunStore after = new JdbcRunStore(recordsAfter, mapper, legacyDirectory());
        TicketStore ticketsAfter = new TicketStore(jdbcAfter);
        assertNotSame(ticketsBefore, ticketsAfter);
        assertEquals(1, ticketsAfter.size(), "业务记录与幂等凭证必须来自 SQL，不能保留旧内存对象");
        assertTrue(ticketsAfter.findByIdempotencyKey(key).isPresent());
        AgentRun loaded = after.get(run.id);
        assertEquals(ToolExecution.INTENT, loaded.toolExecutions.get("c1").status());
        TestModels.Scripted finalModel = new TestModels.Scripted(TestModels.text("工单已核实"));
        AgentRuntime restarted = runtime(after, finalModel, countingTool(ticketsAfter, executions));
        restarted.recover();
        assertEquals(RunState.NEEDS_RECONCILE, loaded.stateEnum());
        restarted.resume(run.id);
        awaitUnlockedState(loaded, RunState.SUCCEEDED);

        assertEquals(1, executions.get(), "恢复只能核实，不能再次调用创建工具");
        assertEquals(1, ticketsAfter.size());
        assertEquals(1, loaded.toolCalls);
        assertEquals(1, finalModel.requestCount(), "补齐旧工具消息后只需一次模型收尾");
        assertEquals(List.of("c1"), loaded.messages.stream().filter(m -> "tool".equals(m.get("role")))
                .map(m -> String.valueOf(m.get("tool_call_id"))).toList());
        assertTrue(loaded.events.stream().anyMatch(e -> "tool_result_recovered".equals(e.type())));
        assertEquals(RunState.SUCCEEDED, store(jdbcAfter).get(run.id).stateEnum());
        restarted.resume(run.id);
        assertEquals(1, executions.get());
        assertEquals(1, ticketsAfter.size());
    }

    @Test
    void legacyImportKeepsFilesAndNeverOverwritesNewerSqlCheckpoint() throws Exception {
        JdbcTemplate jdbc = TestDatabase.jdbc();
        FileRunStore legacy = new FileRunStore(mapper, legacyDirectory());
        AgentRun old = legacy.create("kb", "旧文件中的问题", null);
        old.messages.add(Map.of("role", "user", "content", old.question));
        old.transition(RunState.WAITING_APPROVAL);
        old.pendingApprovals.add("c1");
        legacy.save(old);

        JdbcRunStore imported = store(jdbc);
        AgentRun run = imported.get(old.id);
        assertEquals(List.of("c1"), run.pendingApprovals);
        run.answer = "PostgreSQL 中的新结果";
        run.transition(RunState.SUCCEEDED);
        imported.save(run);
        Path file = Path.of(legacyDirectory()).resolve(old.id + ".json");
        assertTrue(Files.exists(file), "导入不得删除旧文件");
        Files.writeString(file, "损坏的旧副本，SQL 已有可信检查点");

        JdbcRunStore again = store(jdbc);
        assertEquals(1, again.list().size());
        assertEquals("PostgreSQL 中的新结果", again.get(old.id).answer);
        assertEquals(RunState.SUCCEEDED, again.get(old.id).stateEnum());
        assertTrue(Files.exists(file));
    }

    @Test
    void damagedOrMisnamedUnimportedFileFailsWithoutDeletingEvidence() throws Exception {
        JdbcTemplate jdbc = TestDatabase.jdbc();
        Path legacy = Files.createDirectories(Path.of(legacyDirectory()));
        Path broken = legacy.resolve("broken.json");
        Files.writeString(broken, "{broken");
        assertThrows(IllegalStateException.class, () -> store(jdbc));
        assertEquals("{broken", Files.readString(broken));

        AgentRun mismatched = new AgentRun();
        mismatched.id = "different-id";
        Files.writeString(broken, mapper.writeValueAsString(mismatched));
        assertThrows(IllegalStateException.class, () -> store(jdbc));
        assertTrue(new JdbcRecordStore(jdbc, mapper).list(JdbcRunStore.RECORD_TYPE, AgentRun.class).isEmpty());
    }

    @Test
    void initialSqlFailureDoesNotPublishAnInMemoryOnlyRun() {
        JdbcRecordStore unavailable = new JdbcRecordStore(TestDatabase.jdbc(), mapper) {
            @Override
            public void put(String type, String id, Object value) {
                throw new IllegalStateException("SQL 不可写");
            }
        };
        JdbcRunStore store = new JdbcRunStore(unavailable, mapper, legacyDirectory());
        assertThrows(IllegalStateException.class, () -> store.create("kb", "任务", null));
        assertTrue(store.list().isEmpty());
        assertFalse(Files.exists(Path.of(legacyDirectory())), "SQL 故障不能回退写本地文件");
    }

    private String legacyDirectory() {
        return directory.resolve("legacy").toString();
    }

    private JdbcRunStore store(JdbcTemplate jdbc) {
        return new JdbcRunStore(new JdbcRecordStore(jdbc, mapper), mapper, legacyDirectory());
    }

    private RuntimeTool countingTool(TicketStore tickets, AtomicInteger executions) {
        return new CreateTicketTool(tickets) {
            @Override
            public String execute(Map<String, Object> arguments, ToolContext context) {
                executions.incrementAndGet();
                return super.execute(arguments, context);
            }
        };
    }

    private AgentRuntime runtime(RunStore store, ChatModel model, RuntimeTool... available) {
        AgentRuntime runtime = new AgentRuntime(store, model,
                new ToolRegistry(List.of(available), List.of(), settings), settings,
                new RagProperties(null, null, null, null, null), mapper,
                com.aihub.rag.support.TestMemory.empty(), com.aihub.rag.support.TestMemory.contexts(mapper));
        runtimes.add(runtime);
        return runtime;
    }

    private static void awaitUnlockedState(AgentRun run, RunState expected) {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            if (run.lock.tryLock()) {
                try {
                    if (run.stateEnum() == expected) return;
                    if (run.stateEnum().terminal()) fail("提前进入终态: " + run.state + " " + run.error);
                } finally {
                    run.lock.unlock();
                }
            }
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        }
        fail("未到达 " + expected + ": " + run.state + " " + run.error);
    }
}
