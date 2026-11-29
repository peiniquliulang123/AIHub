package com.aihub.rag.workflow;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import com.aihub.rag.store.JdbcRecordStore;
import com.aihub.rag.support.TestDatabase;
import com.aihub.rag.workflow.exec.StartNodeExecutor;
import com.aihub.rag.workflow.exec.TemplateNodeExecutor;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

/** Fresh engines and freshly opened SQL connections exercise checkpoint recovery, not shared run objects. */
class WorkflowPersistenceTest {
    @TempDir Path dir;
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private final List<WorkflowEngine> engines = new java.util.ArrayList<>();

    @AfterEach
    void closeEngines() {
        engines.forEach(WorkflowEngine::close);
    }

    @Test
    void restartPreservesInputsOutputsAttemptsAndReplayEventsBeforeResuming() throws Exception {
        AtomicInteger captured = new AtomicInteger();
        AtomicInteger called = new AtomicInteger();
        AtomicBoolean failFirst = new AtomicBoolean(true);
        NodeExecutor capture = new NodeExecutor() {
            public String type() { return "capture"; }
            public String execute(WorkflowDsl.NodeDef node, Map<String, Object> context) {
                captured.incrementAndGet();
                return "已保存资料";
            }
        };
        NodeExecutor flaky = new NodeExecutor() {
            public String type() { return "flaky"; }
            public String execute(WorkflowDsl.NodeDef node, Map<String, Object> context) {
                called.incrementAndGet();
                if (failFirst.getAndSet(false)) {
                    throw new IllegalStateException("暂时不可用");
                }
                return context.get("capture") + "，恢复后完成";
            }
        };
        List<NodeExecutor> executors = List.of(new StartNodeExecutor(), capture, flaky,
                new TemplateNodeExecutor());
        WorkflowDsl dsl = new WorkflowDsl("1.0", List.of(
                new WorkflowDsl.NodeDef("start", "start", Map.of()),
                new WorkflowDsl.NodeDef("capture", "capture", Map.of()),
                new WorkflowDsl.NodeDef("flaky", "flaky", Map.of()),
                new WorkflowDsl.NodeDef("done", "template", Map.of("template", "{{flaky}}"))),
                List.of(new WorkflowDsl.EdgeDef("start", "capture"),
                        new WorkflowDsl.EdgeDef("capture", "flaky"),
                        new WorkflowDsl.EdgeDef("flaky", "done")));

        WorkflowEngine before = engine(executors, fileRecords());
        WorkflowRun original = before.start(dsl, Map.of("query", "告警", "value", 3));
        awaitStopped(original);
        assertEquals(WorkflowRun.FAILED, original.status());
        List<WorkflowRun.Event> oldEvents = original.eventsAfter(0);
        long cursor = oldEvents.get(oldEvents.size() - 1).sequence();
        before.close();

        WorkflowEngine after = engine(executors, fileRecords());
        WorkflowRun loaded = after.get(original.id());
        assertNotSame(original, loaded);
        assertEquals(original.snapshot(), loaded.snapshot());
        assertEquals(original.context(), loaded.context());
        assertEquals(oldEvents, loaded.eventsAfter(0));
        assertEquals(1, captured.get(), "loading a workflow must not execute a node");

        after.resume(loaded.id());
        awaitStopped(loaded);
        assertEquals(WorkflowRun.SUCCEEDED, loaded.status());
        assertEquals("已保存资料，恢复后完成", loaded.nodeRun("done", "template").output());
        assertEquals(1, captured.get(), "successful nodes must keep their durable output");
        assertEquals(2, called.get());
        assertEquals(1, loaded.nodeRun("capture", "capture").attempt());
        assertEquals(2, loaded.nodeRun("flaky", "flaky").attempt());
        assertEquals("run_resumed", loaded.eventsAfter(cursor).get(0).type());
        List<WorkflowRun.Event> all = loaded.eventsAfter(0);
        for (int i = 0; i < all.size(); i++) {
            assertEquals(i + 1L, all.get(i).sequence());
        }

        after.close();
        WorkflowRun completed = engine(executors, fileRecords()).get(loaded.id());
        assertEquals(loaded.snapshot(), completed.snapshot());
        assertEquals(all, completed.eventsAfter(0));
        assertEquals(2, called.get(), "completed runs must not restart during boot");
    }

    @Test
    void aRunningCheckpointBecomesInterruptedAndWaitsForExplicitResume() throws Exception {
        AtomicInteger executions = new AtomicInteger();
        NodeExecutor countedStart = new NodeExecutor() {
            public String type() { return "start"; }
            public String execute(WorkflowDsl.NodeDef node, Map<String, Object> context) {
                executions.incrementAndGet();
                return "不能重新执行";
            }
        };
        WorkflowDsl dsl = simpleDsl();
        WorkflowRun checkpoint = new WorkflowRun("interrupted-run", dsl, Map.of("query", "旧输入"));
        NodeRun start = checkpoint.nodeRun("start", "start");
        start.incAttempt();
        start.output("持久输出");
        start.status(NodeRunStatus.SUCCEEDED);
        checkpoint.context().put("start", "持久输出");
        NodeRun done = checkpoint.nodeRun("done", "template");
        done.incAttempt();
        done.status(NodeRunStatus.RUNNING);
        checkpoint.event("run_started", null, WorkflowRun.RUNNING);
        checkpoint.event("node_finished", start, start.status().name());
        checkpoint.event("node_started", done, done.status().name());
        fileRecords().put("workflow_run", checkpoint.id(), checkpoint.persisted());

        WorkflowEngine recovered = engine(List.of(countedStart, new TemplateNodeExecutor()), fileRecords());
        WorkflowRun loaded = recovered.get(checkpoint.id());
        assertEquals(WorkflowRun.INTERRUPTED, loaded.status());
        assertEquals(0, executions.get());
        assertEquals(NodeRunStatus.RUNNING, loaded.nodeRun("done", "template").status());
        assertEquals("run_interrupted", loaded.eventsAfter(3).get(0).type());
        assertEquals(WorkflowRun.INTERRUPTED,
                fileRecords().find("workflow_run", loaded.id(), WorkflowRun.Persisted.class).orElseThrow().status());

        recovered.resume(loaded.id());
        awaitStopped(loaded);
        assertEquals(WorkflowRun.SUCCEEDED, loaded.status());
        assertEquals("持久输出", loaded.nodeRun("done", "template").output());
        assertEquals(2, loaded.nodeRun("done", "template").attempt());
        assertEquals(0, executions.get());
    }

    @Test
    void terminalStatusAndEventArePublishedOnlyAfterTheSqlCommit() throws Exception {
        JdbcTemplate jdbc = TestDatabase.jdbc();
        CountDownLatch commitReached = new CountDownLatch(1);
        CountDownLatch allowCommit = new CountDownLatch(1);
        JdbcRecordStore blocking = new JdbcRecordStore(jdbc, mapper) {
            @Override
            public void put(String type, String id, Object value) {
                if (value instanceof WorkflowRun.Persisted saved && WorkflowRun.SUCCEEDED.equals(saved.status())) {
                    commitReached.countDown();
                    try {
                        if (!allowCommit.await(5, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("test did not release commit");
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(e);
                    }
                }
                super.put(type, id, value);
            }
        };
        WorkflowRun run = engine(List.of(new StartNodeExecutor(), new TemplateNodeExecutor()), blocking)
                .start(simpleDsl(), Map.of("query", "已完成计算"));
        try {
            assertTrue(commitReached.await(5, TimeUnit.SECONDS));
            assertEquals(WorkflowRun.RUNNING, run.status());
            WorkflowRun.Persisted stored = new JdbcRecordStore(jdbc, mapper)
                    .find("workflow_run", run.id(), WorkflowRun.Persisted.class).orElseThrow();
            assertEquals(WorkflowRun.RUNNING, stored.status());
            assertTrue(stored.events().stream().noneMatch(e -> "run_finished".equals(e.type())));
        } finally {
            allowCommit.countDown();
        }
        awaitStopped(run);
        assertEquals(WorkflowRun.SUCCEEDED, run.status());
        WorkflowRun.Persisted stored = new JdbcRecordStore(jdbc, mapper)
                .find("workflow_run", run.id(), WorkflowRun.Persisted.class).orElseThrow();
        assertEquals(WorkflowRun.SUCCEEDED, stored.status());
        assertEquals(run.eventsAfter(0), stored.events());
    }

    @Test
    void failedFinalCheckpointStopsWithoutOverwritingTheLastCommittedState() throws Exception {
        JdbcTemplate jdbc = TestDatabase.jdbc();
        JdbcRecordStore failing = new JdbcRecordStore(jdbc, mapper) {
            @Override
            public void put(String type, String id, Object value) {
                if (value instanceof WorkflowRun.Persisted saved && WorkflowRun.SUCCEEDED.equals(saved.status())) {
                    throw new IllegalStateException("模拟提交失败");
                }
                super.put(type, id, value);
            }
        };
        WorkflowRun original = engine(List.of(new StartNodeExecutor(), new TemplateNodeExecutor()), failing)
                .start(simpleDsl(), Map.of("query", "持久结果"));
        awaitStopped(original);
        assertEquals(WorkflowRun.INTERRUPTED, original.status());
        assertTrue(original.eventsAfter(0).stream().noneMatch(e -> "run_finished".equals(e.type())));
        JdbcRecordStore durable = new JdbcRecordStore(jdbc, mapper);
        WorkflowRun.Persisted saved = durable.find("workflow_run", original.id(), WorkflowRun.Persisted.class)
                .orElseThrow();
        assertEquals(WorkflowRun.RUNNING, saved.status());
        assertEquals(NodeRunStatus.SUCCEEDED, saved.nodeRuns().get("done").status());

        WorkflowEngine restarted = engine(List.of(new StartNodeExecutor(), new TemplateNodeExecutor()), durable);
        WorkflowRun loaded = restarted.get(original.id());
        assertEquals(WorkflowRun.INTERRUPTED, loaded.status());
        restarted.resume(loaded.id());
        awaitStopped(loaded);
        assertEquals(WorkflowRun.SUCCEEDED, loaded.status());
        assertEquals(1, loaded.nodeRun("done", "template").attempt());
    }

    @Test
    void failedResumeCheckpointPreservesThePreviouslyPublishedSnapshot() throws Exception {
        JdbcTemplate jdbc = TestDatabase.jdbc();
        JdbcRecordStore durable = new JdbcRecordStore(jdbc, mapper);
        WorkflowRun previous = new WorkflowRun("failed-resume", simpleDsl(), Map.of("query", "原始输入"));
        NodeRun start = previous.nodeRun("start", "start");
        start.incAttempt();
        start.output("成功输出");
        start.status(NodeRunStatus.SUCCEEDED);
        previous.context().put("start", "成功输出");
        NodeRun done = previous.nodeRun("done", "template");
        done.incAttempt();
        done.status(NodeRunStatus.FAILED);
        done.error("原始失败");
        previous.error("原始失败");
        previous.finishedAt(Instant.now());
        previous.status(WorkflowRun.FAILED);
        previous.event("run_finished", null, WorkflowRun.FAILED);
        durable.put("workflow_run", previous.id(), previous.persisted());
        AtomicBoolean rejectResume = new AtomicBoolean(true);
        JdbcRecordStore failing = new JdbcRecordStore(jdbc, mapper) {
            @Override
            public void put(String type, String id, Object value) {
                if (rejectResume.get() && value instanceof WorkflowRun.Persisted saved
                        && WorkflowRun.RUNNING.equals(saved.status())) {
                    throw new IllegalStateException("恢复检查点无法提交");
                }
                super.put(type, id, value);
            }
        };
        WorkflowEngine engine = engine(List.of(new StartNodeExecutor(), new TemplateNodeExecutor()), failing);
        WorkflowRun run = engine.get(previous.id());
        assertThrows(IllegalStateException.class, () -> engine.resume(run.id()));
        assertEquals(previous.snapshot(), run.snapshot());
        assertEquals(previous.eventsAfter(0), run.eventsAfter(0));
        assertEquals(previous.context(), run.context());
        assertEquals(previous.persisted(), durable.find("workflow_run", run.id(), WorkflowRun.Persisted.class)
                .orElseThrow());

        rejectResume.set(false);
        engine.resume(run.id());
        awaitStopped(run);
        assertEquals(WorkflowRun.SUCCEEDED, run.status());
        assertEquals("成功输出", run.nodeRun("done", "template").output());
        assertEquals(2, run.nodeRun("done", "template").attempt());
    }

    @Test
    void resumeKeepsATerminalCheckpointThatCommittedBeforeTheSaveReportedFailure() throws Exception {
        JdbcTemplate jdbc = TestDatabase.jdbc();
        JdbcRecordStore durable = new JdbcRecordStore(jdbc, mapper);
        AtomicBoolean failAfterCommit = new AtomicBoolean(true);
        JdbcRecordStore uncertain = new JdbcRecordStore(jdbc, mapper) {
            @Override
            public void put(String type, String id, Object value) {
                super.put(type, id, value);
                if (value instanceof WorkflowRun.Persisted saved && WorkflowRun.SUCCEEDED.equals(saved.status())
                        && failAfterCommit.getAndSet(false)) {
                    throw new IllegalStateException("提交成功后连接报告失败");
                }
            }
        };
        WorkflowEngine engine = engine(List.of(new StartNodeExecutor(), new TemplateNodeExecutor()), uncertain);
        WorkflowRun run = engine.start(simpleDsl(), Map.of("query", "不可覆盖的结果"));
        awaitStopped(run);
        assertEquals(WorkflowRun.INTERRUPTED, run.status());
        WorkflowRun.Persisted committed = durable.find("workflow_run", run.id(), WorkflowRun.Persisted.class)
                .orElseThrow();
        assertEquals(WorkflowRun.SUCCEEDED, committed.status());

        engine.resume(run.id());
        assertEquals(WorkflowRun.SUCCEEDED, run.status());
        assertEquals(committed, run.persisted());
        assertEquals(committed, durable.find("workflow_run", run.id(), WorkflowRun.Persisted.class).orElseThrow());
        assertTrue(run.eventsAfter(0).stream().noneMatch(e -> "run_resumed".equals(e.type())));
        assertEquals(1, run.nodeRun("done", "template").attempt());
    }

    private JdbcRecordStore fileRecords() {
        JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:file:" + dir.resolve("workflow")
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH");
        source.setUser("sa");
        new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(source);
        return new JdbcRecordStore(new JdbcTemplate(source), mapper);
    }

    private WorkflowEngine engine(List<NodeExecutor> executors, JdbcRecordStore records) {
        WorkflowEngine engine = new WorkflowEngine(executors, mapper, records);
        engines.add(engine);
        return engine;
    }

    private WorkflowDsl simpleDsl() {
        return new WorkflowDsl("1.0", List.of(
                new WorkflowDsl.NodeDef("start", "start", Map.of()),
                new WorkflowDsl.NodeDef("done", "template", Map.of("template", "{{start}}"))),
                List.of(new WorkflowDsl.EdgeDef("start", "done")));
    }

    private void awaitStopped(WorkflowRun run) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (WorkflowRun.RUNNING.equals(run.status()) && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertNotEquals(WorkflowRun.RUNNING, run.status(), "workflow did not reach a stopped state");
    }
}
