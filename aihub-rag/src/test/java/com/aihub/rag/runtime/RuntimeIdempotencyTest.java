package com.aihub.rag.runtime;

import com.aihub.rag.support.TestDatabase;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

import com.aihub.rag.config.RagProperties;
import com.aihub.rag.runtime.tools.CalculatorTool;
import com.aihub.rag.runtime.tools.CreateTicketTool;
import com.aihub.rag.runtime.tools.TicketStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 用独立业务记录与重新加载的文件快照验证崩溃窗口，不把同一个内存对象当成恢复证据。 */
class RuntimeIdempotencyTest {

    @TempDir Path dir;
    private final ObjectMapper mapper = new ObjectMapper();
    private final RuntimeSettings settings = RuntimeSettings.of(20, 20, 100_000, 60_000, true, "");
    private final List<AgentRuntime> runtimes = new ArrayList<>();

    @AfterEach
    void close() {
        runtimes.forEach(AgentRuntime::close);
    }

    @Test
    @DisplayName("写成功但结果未落盘时，重启只读核实原工单，重复恢复不重复写入")
    void repeatedResumeDoesNotDuplicateWrite() {
        TicketStore tickets = new TicketStore(TestDatabase.jdbc());
        FailingStore before = new FailingStore(disk());
        AgentRuntime runtime = runtime(before, awaitingWrite(), new CreateTicketTool(tickets));
        AgentRun run = runtime.submit("kb", "创建一条记录", null);
        await(run, RunState.WAITING_APPROVAL);
        before.arm(resultOf("c1"), false);
        assertThrows(IllegalStateException.class, () -> runtime.approve(run.id, "c1", true, null));
        assertEquals(1, tickets.size());
        String key = run.toolExecutions.get("c1").idempotencyKey();

        FileRunStore after = disk();
        AgentRun loaded = after.get(run.id);
        assertEquals(ToolExecution.INTENT, loaded.toolExecutions.get("c1").status());
        TestModels.Scripted model = new TestModels.Scripted(TestModels.text("已核实创建"));
        AgentRuntime restarted = runtime(after, model, new CreateTicketTool(tickets));
        restarted.recover();
        assertEquals(RunState.NEEDS_RECONCILE, loaded.stateEnum());
        restarted.resume(run.id);
        await(loaded, RunState.SUCCEEDED);
        restarted.resume(run.id);
        assertEquals(1, tickets.size());
        assertEquals(key, loaded.toolExecutions.get("c1").idempotencyKey());
        assertEquals(1, loaded.toolCalls, "核实结果不算再次执行工具");
        assertEquals(1, model.requestCount());
        assertEquals(List.of("c1"), resultIds(loaded));
        assertTrue(loaded.events.stream().anyMatch(e -> "tool_result_recovered".equals(e.type())));
    }

    @Test
    @DisplayName("存在意图而没有结果时保持未知，多次恢复不执行写工具或请求模型")
    void intentWithoutResultIsMarkedUnknown() {
        AtomicInteger writes = new AtomicInteger();
        FileRunStore before = disk();
        AgentRun run = checkpointWithCall(before, "write", true);
        AgentRuntime restarted = runtime(disk(), new TestModels.Scripted(), writeTool(writes, false));
        restarted.recover();
        AgentRun loaded = restarted.get(run.id);
        assertEquals(RunState.NEEDS_RECONCILE, loaded.stateEnum());
        for (int i = 0; i < 3; i++) {
            restarted.resume(run.id);
            await(loaded, RunState.NEEDS_RECONCILE);
        }
        assertEquals(0, writes.get());
        assertEquals(0, loaded.modelCalls);
        assertTrue(resultIds(loaded).isEmpty());
        assertFalse(RunView.of(loaded, settings).uncertainCalls().isEmpty());
    }

    @Test
    @DisplayName("意图落盘失败时工具绝不执行，磁盘保留原来的待审批记录")
    void intentSaveFailureNeverExecutesTool() {
        TicketStore tickets = new TicketStore(TestDatabase.jdbc());
        FailingStore store = new FailingStore(disk());
        AgentRuntime runtime = runtime(store, awaitingWrite(), new CreateTicketTool(tickets));
        AgentRun run = runtime.submit("kb", "创建记录", null);
        await(run, RunState.WAITING_APPROVAL);
        store.arm(r -> r.toolExecutions.values().stream()
                .anyMatch(e -> ToolExecution.INTENT.equals(e.status())), false);
        assertThrows(IllegalStateException.class, () -> runtime.approve(run.id, "c1", true, null));
        assertEquals(0, tickets.size());
        AgentRun loaded = disk().get(run.id);
        assertEquals(RunState.WAITING_APPROVAL, loaded.stateEnum());
        assertEquals(List.of("c1"), loaded.pendingApprovals);
        assertTrue(loaded.toolExecutions.isEmpty());
    }

    @Test
    @DisplayName("原子替换已经成功再报错时，不用FAILED覆盖磁盘确认结果")
    void committedResultSurvivesSaveException() {
        TicketStore tickets = new TicketStore(TestDatabase.jdbc());
        FailingStore store = new FailingStore(disk());
        AgentRuntime runtime = runtime(store, awaitingWrite(), new CreateTicketTool(tickets));
        AgentRun run = runtime.submit("kb", "创建记录", null);
        await(run, RunState.WAITING_APPROVAL);
        store.arm(resultOf("c1"), true);
        assertThrows(IllegalStateException.class, () -> runtime.approve(run.id, "c1", true, null));
        FileRunStore after = disk();
        AgentRun loaded = after.get(run.id);
        assertTrue(loaded.toolExecutions.get("c1").completed());
        assertEquals(1, tickets.size());
        assertTrue(resultIds(loaded).isEmpty(), "模拟结果落盘后、整批回填前的崩溃");
        // 即便没有可用工具，已落盘结果也足以完成旧批次，不必查询或重写业务系统。
        AgentRuntime restarted = runtime(after, new TestModels.Scripted(TestModels.text("完成")));
        restarted.recover();
        restarted.resume(run.id);
        await(loaded, RunState.SUCCEEDED);
        assertEquals(List.of("c1"), resultIds(loaded));
        assertEquals(1, tickets.size());
    }

    @Test
    @DisplayName("无只读核查能力的写入必须人工确认，不能把未知变成普通工具错误")
    void unknownWriteRequiresExplicitReconciliation() {
        AtomicInteger writes = new AtomicInteger();
        FailingStore store = new FailingStore(disk());
        AgentRuntime runtime = runtime(store, new TestModels.Scripted(
                TestModels.plan("写入", "write"), TestModels.toolCalls("c1", "write", "{}")),
                writeTool(writes, false));
        AgentRun run = runtime.submit("kb", "写入", null);
        await(run, RunState.WAITING_APPROVAL);
        store.arm(resultOf("c1"), false);
        assertThrows(IllegalStateException.class, () -> runtime.approve(run.id, "c1", true, null));
        assertEquals(1, writes.get());
        FileRunStore after = disk();
        TestModels.Scripted model = new TestModels.Scripted(TestModels.text("人工核查后完成"));
        AgentRuntime restarted = runtime(after, model, writeTool(writes, false));
        restarted.recover();
        AgentRun loaded = restarted.get(run.id);
        restarted.resume(run.id);
        await(loaded, RunState.NEEDS_RECONCILE);
        assertEquals(1, writes.get());
        assertEquals(0, model.requestCount());

        restarted.reconcile(run.id, "c1", "业务记录 B-1 已核查存在");
        assertEquals(RunState.INTERRUPTED, loaded.stateEnum());
        assertEquals(0, model.requestCount(), "人工记录事实后仍需显式恢复");
        restarted.reconcile(run.id, "c1", "业务记录 B-1 已核查存在");
        assertThrows(IllegalStateException.class,
                () -> restarted.reconcile(run.id, "c1", "覆盖为另一个结果"));
        restarted.resume(run.id);
        await(loaded, RunState.SUCCEEDED);
        assertEquals(1, writes.get());
        assertEquals(List.of("c1"), resultIds(loaded));
        assertTrue(model.lastRequest().toString().contains("业务记录 B-1 已核查存在"));
    }

    @Test
    @DisplayName("写工具产生副作用后抛异常必须暂停核实，而不是让模型自动再写")
    void writeExceptionIsUnknownNotOrdinaryFailure() {
        AtomicInteger writes = new AtomicInteger();
        FileRunStore store = disk();
        TestModels.Scripted model = new TestModels.Scripted(
                TestModels.plan("写入", "write"), TestModels.toolCalls("c1", "write", "{}"));
        AgentRuntime runtime = runtime(store, model, writeTool(writes, true));
        AgentRun run = runtime.submit("kb", "写入", null);
        await(run, RunState.WAITING_APPROVAL);
        runtime.approve(run.id, "c1", true, null);
        assertEquals(RunState.NEEDS_RECONCILE, run.stateEnum());
        assertEquals(ToolExecution.UNKNOWN, disk().get(run.id).toolExecutions.get("c1").status());
        assertEquals(1, writes.get());
        assertEquals(2, model.requestCount());
        assertTrue(resultIds(run).isEmpty());
    }

    @Test
    @DisplayName("部分审批重启后保留未授权调用，已确认调用不重做且按原序回填")
    void partialApprovalSurvivesRestartWithoutReexecutingCompletedCall() {
        TicketStore tickets = new TicketStore(TestDatabase.jdbc());
        FileRunStore store = disk();
        AgentRuntime runtime = runtime(store, twoWrites(), new CreateTicketTool(tickets));
        AgentRun run = runtime.submit("kb", "创建两条记录", null);
        await(run, RunState.WAITING_APPROVAL);
        runtime.approve(run.id, "c2", true, null);
        assertTrue(resultIds(run).isEmpty());

        AgentRuntime restarted = runtime(disk(), new TestModels.Scripted(TestModels.text("完成")),
                new CreateTicketTool(tickets));
        restarted.recover();
        AgentRun loaded = restarted.get(run.id);
        assertEquals(RunState.WAITING_APPROVAL, loaded.stateEnum());
        assertEquals(List.of("c1"), loaded.pendingApprovals);
        assertThrows(IllegalStateException.class, () -> restarted.resume(run.id));
        restarted.approve(run.id, "c1", true, null);
        await(loaded, RunState.SUCCEEDED);
        assertEquals(2, tickets.size());
        assertEquals(List.of("c1", "c2"), resultIds(loaded));
    }

    @Test
    @DisplayName("部分审批中的未知写入也会被启动扫描发现，核实后仍保留其他待审批调用")
    void partialApprovalUnknownIsNotMissedByRecovery() {
        TicketStore tickets = new TicketStore(TestDatabase.jdbc());
        FailingStore store = new FailingStore(disk());
        AgentRuntime runtime = runtime(store, twoWrites(), new CreateTicketTool(tickets));
        AgentRun run = runtime.submit("kb", "创建两条记录", null);
        await(run, RunState.WAITING_APPROVAL);
        store.arm(resultOf("c2"), false);
        assertThrows(IllegalStateException.class, () -> runtime.approve(run.id, "c2", true, null));
        FileRunStore after = disk();
        assertEquals(RunState.WAITING_APPROVAL, after.get(run.id).stateEnum());
        TestModels.Scripted model = new TestModels.Scripted(TestModels.text("完成"));
        AgentRuntime restarted = runtime(after, model, new CreateTicketTool(tickets));
        restarted.recover();
        AgentRun loaded = after.get(run.id);
        assertEquals(RunState.NEEDS_RECONCILE, loaded.stateEnum());
        restarted.resume(run.id);
        await(loaded, RunState.WAITING_APPROVAL);
        assertEquals(List.of("c1"), loaded.pendingApprovals);
        assertEquals(1, tickets.size());
        assertEquals(0, model.requestCount());
        restarted.approve(run.id, "c1", true, null);
        await(loaded, RunState.SUCCEEDED);
        assertEquals(2, tickets.size());
        assertEquals(List.of("c1", "c2"), resultIds(loaded));
    }

    @Test
    @DisplayName("只读工具的未完成意图可安全恢复，补齐tool消息后才请求模型")
    void readOnlyIntentCanResumeAndPairMessages() {
        FileRunStore before = disk();
        AgentRun run = checkpointWithCall(before, "calculator", false);
        TestModels.Scripted model = new TestModels.Scripted(TestModels.text("结果为3"));
        AgentRuntime restarted = runtime(disk(), model, new CalculatorTool());
        restarted.recover();
        AgentRun loaded = restarted.get(run.id);
        assertEquals(RunState.INTERRUPTED, loaded.stateEnum());
        restarted.resume(run.id);
        await(loaded, RunState.SUCCEEDED);
        assertEquals(List.of("c1"), resultIds(loaded));
        assertTrue(model.lastRequest().toString().contains("= 3"));
    }

    @Test
    @DisplayName("批内重复调用ID在工具执行前拒绝，防止幂等键碰撞和协议错配")
    void duplicateCallIdsAreRejectedBeforeExecution() {
        TicketStore tickets = new TicketStore(TestDatabase.jdbc());
        AgentRuntime runtime = runtime(disk(), new TestModels.Scripted(
                TestModels.plan("创建", "create_ticket"),
                TestModels.toolCalls("c1", "create_ticket", "{\"title\":\"a\"}",
                        "c1", "create_ticket", "{\"title\":\"b\"}")), new CreateTicketTool(tickets));
        AgentRun run = runtime.submit("kb", "创建", null);
        await(run, RunState.FAILED);
        assertEquals(0, tickets.size());
        assertTrue(run.toolExecutions.isEmpty());
        assertTrue(run.error.contains("ID"));
    }

    @Test
    @DisplayName("已拒绝调用的ID也不能在下一轮复用为另一项操作")
    void rejectedCallIdCannotBeReusedInLaterRound() {
        TicketStore tickets = new TicketStore(TestDatabase.jdbc());
        AgentRuntime runtime = runtime(disk(), new TestModels.Scripted(
                TestModels.plan("创建", "create_ticket"),
                TestModels.toolCalls("c1", "create_ticket", "{\"title\":\"第一次\"}"),
                TestModels.toolCalls("c1", "create_ticket", "{\"title\":\"另一项\"}")),
                new CreateTicketTool(tickets));
        AgentRun run = runtime.submit("kb", "创建", null);
        await(run, RunState.WAITING_APPROVAL);
        runtime.approve(run.id, "c1", false, "拒绝");
        await(run, RunState.FAILED);
        assertEquals(0, tickets.size());
        assertTrue(run.error.contains("ID"));
    }

    @Test
    @DisplayName("恢复时当前审批策略变严，旧只读意图必须停下等待审批")
    void changedApprovalPolicyCannotBeBypassedOnResume() {
        FileRunStore before = disk();
        AgentRun run = checkpointWithCall(before, "calculator", false);
        RuntimeSettings stricter = RuntimeSettings.of(20, 20, 100_000, 60_000, true, "calculator");
        TestModels.Scripted model = new TestModels.Scripted(TestModels.text("结果为3"));
        AtomicInteger executions = new AtomicInteger();
        RuntimeTool counted = new RuntimeTool() {
            public ToolSpec spec() {
                return new ToolSpec("calculator", "可计数的只读工具", mapper.createObjectNode(), false);
            }
            public String execute(Map<String, Object> args, ToolContext ctx) {
                executions.incrementAndGet();
                return "1+2 = 3";
            }
        };
        AgentRuntime restarted = new AgentRuntime(disk(), model,
                new ToolRegistry(List.of(counted), List.of(), stricter), stricter,
                new RagProperties(null, null, null, null, null), mapper,
                com.aihub.rag.support.TestMemory.empty(), com.aihub.rag.support.TestMemory.contexts(mapper));
        runtimes.add(restarted);
        restarted.recover();
        AgentRun loaded = restarted.get(run.id);
        restarted.resume(run.id);
        await(loaded, RunState.WAITING_APPROVAL);
        assertEquals(List.of("c1"), loaded.pendingApprovals);
        assertTrue(resultIds(loaded).isEmpty());
        assertEquals(0, model.requestCount());
        assertEquals(0, executions.get(), "新审批要求生效前不能提前执行工具");
        restarted.approve(run.id, "c1", true, null);
        await(loaded, RunState.SUCCEEDED);
        assertEquals(List.of("c1"), resultIds(loaded));
        assertEquals(1, executions.get());
    }

    @Test
    @DisplayName("取消未知写入后仍可记录核实事实，但保持取消终态且不再执行")
    void cancelledUnknownWriteCanBeReconciledWithoutResuming() {
        AtomicInteger writes = new AtomicInteger();
        TestModels.Scripted model = new TestModels.Scripted(
                TestModels.plan("写入", "write"), TestModels.toolCalls("c1", "write", "{}"));
        AgentRuntime runtime = runtime(disk(), model, writeTool(writes, true));
        AgentRun run = runtime.submit("kb", "写入", null);
        await(run, RunState.WAITING_APPROVAL);
        runtime.approve(run.id, "c1", true, null);
        runtime.cancel(run.id);
        runtime.reconcile(run.id, "c1", "B-1 已经存在");
        runtime.resume(run.id);
        assertEquals(RunState.CANCELLED, run.stateEnum());
        assertTrue(disk().get(run.id).toolExecutions.get("c1").completed());
        assertEquals(1, writes.get());
        assertEquals(2, model.requestCount());
    }

    private FileRunStore disk() {
        return new FileRunStore(new ObjectMapper(), dir.toString());
    }

    private AgentRuntime runtime(RunStore store, ChatModel model, RuntimeTool... available) {
        AgentRuntime runtime = new AgentRuntime(store, model,
                new ToolRegistry(List.of(available), List.of(), settings), settings,
                new RagProperties(null, null, null, null, null), mapper,
                com.aihub.rag.support.TestMemory.empty(), com.aihub.rag.support.TestMemory.contexts(mapper));
        runtimes.add(runtime);
        return runtime;
    }

    private TestModels.Scripted awaitingWrite() {
        return new TestModels.Scripted(TestModels.plan("创建", "create_ticket"),
                TestModels.toolCalls("c1", "create_ticket", "{\"title\":\"记录\"}"));
    }

    private TestModels.Scripted twoWrites() {
        return new TestModels.Scripted(TestModels.plan("创建", "create_ticket"),
                TestModels.toolCalls("c1", "create_ticket", "{\"title\":\"第一条\"}",
                        "c2", "create_ticket", "{\"title\":\"第二条\"}"));
    }

    private AgentRun checkpointWithCall(FileRunStore store, String tool, boolean write) {
        AgentRun run = store.create("kb", "恢复旧批次", null);
        run.messages.add(Map.of("role", "system", "content", "sys"));
        run.messages.add(Map.of("role", "user", "content", "恢复旧批次"));
        String args = write ? "{}" : "{\"expression\":\"1+2\"}";
        run.messages.add(mapper.convertValue(mapperValue(TestModels.toolCalls("c1", tool, args))
                .path("choices").path(0).path("message"), new com.fasterxml.jackson.core.type.TypeReference<>() { }));
        run.plan = List.of(PlanStep.of(0, "恢复", tool));
        ToolContext ctx = ToolContext.forCall(run.id, run.kbId, "c1");
        run.toolExecutions.put("c1", new ToolExecution("c1", tool,
                write ? Map.of() : Map.of("expression", "1+2"), ctx.idempotencyKey(), write,
                ToolExecution.INTENT, null));
        run.toolCalls = 1;
        run.transition(RunState.ACTING);
        store.save(run);
        return run;
    }

    private com.fasterxml.jackson.databind.JsonNode mapperValue(String value) {
        try {
            return mapper.readTree(value);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private RuntimeTool writeTool(AtomicInteger writes, boolean throwAfterWrite) {
        return new RuntimeTool() {
            public ToolSpec spec() {
                return new ToolSpec("write", "写记录", mapper.createObjectNode(), true);
            }
            public String execute(Map<String, Object> args, ToolContext ctx) {
                writes.incrementAndGet();
                if (throwAfterWrite) {
                    throw new IllegalStateException("远端写入后连接中断");
                }
                return "业务记录 B-1";
            }
        };
    }

    private static List<String> resultIds(AgentRun run) {
        return run.messages.stream().filter(m -> "tool".equals(m.get("role")))
                .map(m -> String.valueOf(m.get("tool_call_id"))).toList();
    }

    private static Predicate<AgentRun> resultOf(String id) {
        return r -> r.toolExecutions.containsKey(id) && r.toolExecutions.get(id).completed();
    }

    private static void await(AgentRun run, RunState state) {
        long end = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < end) {
            if (run.stateEnum() == state) return;
            if (run.stateEnum().terminal()) fail("提前终态: " + run.state + " " + run.error);
            try { Thread.sleep(10); } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        }
        fail("未到达 " + state + "，当前 " + run.state + " " + run.error);
    }

    /** 在真实文件保存的前/后精确注入一次故障，保留当时实际磁盘状态。 */
    private static class FailingStore implements RunStore {
        private final FileRunStore delegate;
        private Predicate<AgentRun> failWhen;
        private boolean afterCommit;
        FailingStore(FileRunStore delegate) { this.delegate = delegate; }
        void arm(Predicate<AgentRun> predicate, boolean afterCommit) {
            this.failWhen = predicate;
            this.afterCommit = afterCommit;
        }
        public void save(AgentRun run) {
            if (failWhen != null && failWhen.test(run)) {
                failWhen = null;
                if (afterCommit) delegate.save(run);
                throw new IllegalStateException("模拟结果检查点保存失败");
            }
            delegate.save(run);
        }
        public AgentRun create(String kb, String q, String c) { return delegate.create(kb, q, c); }
        public AgentRun get(String id) { return delegate.get(id); }
        public List<AgentRun> list() { return delegate.list(); }
        public List<AgentRun> findUnfinished() { return delegate.findUnfinished(); }
    }
}
