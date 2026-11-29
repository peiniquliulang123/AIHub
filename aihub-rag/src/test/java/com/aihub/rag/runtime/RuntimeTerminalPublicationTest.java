package com.aihub.rag.runtime;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import com.aihub.rag.config.RagProperties;
import com.aihub.rag.store.JdbcRecordStore;
import com.aihub.rag.support.TestDatabase;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** A completed API response must imply a committed SQL terminal checkpoint. */
class RuntimeTerminalPublicationTest {
    @TempDir Path directory;
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private final ExecutorService queries = Executors.newFixedThreadPool(4);
    private final List<AgentRuntime> runtimes = new ArrayList<>();
    private final List<CountDownLatch> releases = new ArrayList<>();

    @AfterEach
    void close() throws InterruptedException {
        releases.forEach(CountDownLatch::countDown);
        runtimes.forEach(AgentRuntime::close);
        queries.shutdownNow();
        queries.awaitTermination(5, TimeUnit.SECONDS);
    }

    @ParameterizedTest
    @EnumSource(value = RunState.class, names = {"SUCCEEDED", "FAILED", "EXPIRED", "CANCELLED"})
    void terminalQueriesAndEventsWaitForTheSqlCheckpoint(RunState terminal) throws Exception {
        verifyTerminalBoundary(terminal, false);
    }

    @Test
    void failedSuccessCheckpointPublishesInterruptionWithoutASuccessEvent() throws Exception {
        verifyTerminalBoundary(RunState.SUCCEEDED, true);
    }

    private void verifyTerminalBoundary(RunState terminal, boolean failCommit) throws Exception {
        JdbcRecordStore records = TestDatabase.records();
        JdbcRunStore sql = new JdbcRunStore(records, mapper, directory.toString());
        BlockedCheckpointStore store = new BlockedCheckpointStore(sql, terminal, failCommit);
        releases.add(store.release);
        RuntimeSettings settings = RuntimeSettings.of(terminal == RunState.EXPIRED ? 1 : 8,
                8, 100_000, 60_000, true, "");
        TestModels.Scripted model = terminal == RunState.FAILED ? new TestModels.Scripted()
                : new TestModels.Scripted(TestModels.plan("回答问题", null), TestModels.text("完成"));
        AgentRuntime runtime = runtime(store, model, settings);
        AgentRun run;
        Future<AgentRun> cancellation = null;
        if (terminal == RunState.CANCELLED) {
            run = store.create("kb", "取消任务", null);
            cancellation = queries.submit(() -> runtime.cancel(run.id));
        } else {
            run = runtime.submit("kb", "直接回答", null);
        }

        assertTrue(store.entered.await(5, TimeUnit.SECONDS), "运行必须已经开始提交终态检查点");
        AgentRun committedBefore = records.find(JdbcRunStore.RECORD_TYPE, run.id, AgentRun.class).orElseThrow();
        assertFalse(committedBefore.stateEnum().terminal(), "数据库此刻仍只有旧的非终态检查点");

        CountDownLatch queriesStarted = new CountDownLatch(3);
        Future<RunView> view = queries.submit(() -> {
            queriesStarted.countDown();
            return RunView.of(run, settings);
        });
        Future<RunState> state = queries.submit(() -> {
            queriesStarted.countDown();
            return run.stateEnum();
        });
        Future<List<RunEvent>> events = queries.submit(() -> {
            queriesStarted.countDown();
            return run.eventsAfter(0);
        });
        assertTrue(queriesStarted.await(5, TimeUnit.SECONDS));
        assertThrows(TimeoutException.class, () -> view.get(100, TimeUnit.MILLISECONDS),
                "API 不能在检查点提交前返回终态");
        assertThrows(TimeoutException.class, () -> state.get(100, TimeUnit.MILLISECONDS));
        assertThrows(TimeoutException.class, () -> events.get(100, TimeUnit.MILLISECONDS),
                "SSE 也不能提前看到终态事件");

        store.release.countDown();
        RunView published = view.get(5, TimeUnit.SECONDS);
        RunState publishedState = state.get(5, TimeUnit.SECONDS);
        List<RunEvent> publishedEvents = events.get(5, TimeUnit.SECONDS);
        if (cancellation != null) cancellation.get(5, TimeUnit.SECONDS);

        AgentRun committedAfter = records.find(JdbcRunStore.RECORD_TYPE, run.id, AgentRun.class).orElseThrow();
        if (failCommit) {
            assertEquals(RunState.INTERRUPTED.name(), published.state());
            assertEquals(RunState.INTERRUPTED, publishedState);
            assertTrue(published.error().contains("检查点保存失败"));
            assertEquals(0, published.finishedAtMs(), "未确认终态不能留下完成时间");
            assertNotEquals(RunState.SUCCEEDED, committedAfter.stateEnum());
            assertTrue(publishedEvents.stream().noneMatch(event -> "run_succeeded".equals(event.type())));
        } else {
            assertEquals(terminal.name(), published.state());
            assertEquals(terminal, publishedState);
            assertEquals(terminal, committedAfter.stateEnum());
            assertTrue(published.finishedAtMs() > 0);
            String eventType = switch (terminal) {
                case SUCCEEDED -> "run_succeeded";
                case FAILED -> "run_failed";
                case EXPIRED -> "run_expired";
                case CANCELLED -> "run_cancelled";
                default -> throw new AssertionError(terminal);
            };
            assertTrue(publishedEvents.stream().anyMatch(event -> eventType.equals(event.type())));
            assertEquals(committedAfter.events, publishedEvents);
        }
    }

    @Test
    void progressQueriesRemainAvailableDuringABlockedModelCall() throws Exception {
        JdbcRecordStore records = TestDatabase.records();
        JdbcRunStore store = new JdbcRunStore(records, mapper, directory.toString());
        RuntimeSettings settings = RuntimeSettings.of(8, 8, 100_000, 60_000, true, "");
        CountDownLatch modelEntered = new CountDownLatch(1);
        CountDownLatch modelRelease = new CountDownLatch(1);
        releases.add(modelRelease);
        TestModels.Scripted responses = new TestModels.Scripted(
                TestModels.plan("回答问题", null), TestModels.text("完成"));
        AtomicInteger calls = new AtomicInteger();
        ChatModel model = request -> {
            if (calls.incrementAndGet() == 2) {
                modelEntered.countDown();
                awaitRelease(modelRelease);
            }
            return responses.chat(request);
        };
        AgentRun run = runtime(store, model, settings).submit("kb", "直接回答", null);
        assertTrue(modelEntered.await(5, TimeUnit.SECONDS));
        RunView progress = queries.submit(() -> RunView.of(run, settings)).get(1, TimeUnit.SECONDS);
        assertEquals(RunState.ACTING.name(), progress.state());
        assertEquals(RunState.ACTING, queries.submit(() -> { return run.stateEnum(); }).get(1, TimeUnit.SECONDS));
        modelRelease.countDown();
        org.awaitility.Awaitility.await().atMost(5, TimeUnit.SECONDS).untilAsserted(() ->
                assertEquals(RunState.SUCCEEDED,
                        records.find(JdbcRunStore.RECORD_TYPE, run.id, AgentRun.class).orElseThrow().stateEnum()));
    }

    private AgentRuntime runtime(RunStore store, ChatModel model, RuntimeSettings settings) {
        AgentRuntime runtime = new AgentRuntime(store, model,
                new ToolRegistry(List.of(), List.of(), settings), settings,
                new RagProperties(null, null, null, null, null), mapper,
                com.aihub.rag.support.TestMemory.empty(), com.aihub.rag.support.TestMemory.contexts(mapper));
        runtimes.add(runtime);
        return runtime;
    }

    private static void awaitRelease(CountDownLatch release) {
        try {
            if (!release.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("等待测试释放超时");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("测试等待被中断", e);
        }
    }

    /** Pauses at the persistence boundary before SQL can commit the terminal checkpoint. */
    private static final class BlockedCheckpointStore implements RunStore {
        private final RunStore sql;
        private final RunState terminal;
        private final boolean failCommit;
        private final AtomicBoolean blocked = new AtomicBoolean();
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);

        private BlockedCheckpointStore(RunStore sql, RunState terminal, boolean failCommit) {
            this.sql = sql;
            this.terminal = terminal;
            this.failCommit = failCommit;
        }

        public AgentRun create(String kbId, String question, String conversationId) {
            return sql.create(kbId, question, conversationId);
        }

        public void save(AgentRun run) {
            if (run.stateEnum() == terminal && blocked.compareAndSet(false, true)) {
                entered.countDown();
                awaitRelease(release);
                if (failCommit) throw new IllegalStateException("模拟终态 SQL 提交失败");
            }
            sql.save(run);
        }

        public AgentRun get(String id) { return sql.get(id); }
        public List<AgentRun> list() { return sql.list(); }
        public List<AgentRun> findUnfinished() { return sql.findUnfinished(); }
    }
}
