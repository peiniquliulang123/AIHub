package com.aihub.rag.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import com.aihub.rag.config.RagProperties;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 持久化与恢复：这是「运行时」区别于「同步方法循环」的核心证据。
 *
 * <p>验证两件事：
 * <ol>
 *   <li>状态、计划、消息轨迹能完整落盘并重新读回</li>
 *   <li>进程重启后，半路中断的运行会被标记为 INTERRUPTED，并由 resume 从检查点继续，
 *       而不是从头重跑（消息轨迹保留，已执行的工具不重复执行）</li>
 * </ol>
 */
class RunStoreRecoveryTest {

    private static final RagProperties PROPS = new RagProperties(null, null, null, null, null);

    @TempDir
    Path dir;

    private final ObjectMapper mapper = new ObjectMapper();
    private final RuntimeSettings settings =
            RuntimeSettings.of(8, 8, 100_000, 60_000, true, "create_ticket");

    @Test
    @DisplayName("运行快照完整往返：状态、计划、消息、事件都保留")
    void snapshotRoundTripsThroughDisk() {
        FileRunStore store = new FileRunStore(mapper, dir.toString());
        AgentRun created = store.create("kb-1", "查 E203", "conv-1");
        created.messages.add(Map.of("role", "system", "content", "sys"));
        created.messages.add(Map.of("role", "user", "content", "查 E203"));
        created.plan = List.of(PlanStep.of(0, "检索告警处理流程", "kb_search"));
        created.transition(RunState.ACTING);
        created.event("plan_created", "1 步");
        store.save(created);

        FileRunStore reloaded = new FileRunStore(new ObjectMapper(), dir.toString());
        AgentRun run = reloaded.get(created.id);

        assertEquals("kb-1", run.kbId);
        assertEquals("conv-1", run.conversationId);
        assertEquals(RunState.ACTING, run.stateEnum());
        assertEquals(2, run.messages.size());
        assertEquals(1, run.plan.size());
        assertEquals("检索告警处理流程", run.plan.get(0).goal());
        assertEquals("kb_search", run.plan.get(0).tool());
        assertEquals(PlanStep.PENDING, run.plan.get(0).status());
        assertEquals(1, run.events.size(), "历史事件要能在重启后重放");
        assertEquals(1L, run.events.get(0).seq());
        assertNotNull(run.lock, "反序列化后驱动锁必须可用");
    }

    @Test
    @DisplayName("重启后未完成的运行标记为 INTERRUPTED，resume 从检查点继续且不重跑已完成步骤")
    void interruptedRunResumesFromCheckpoint() {
        // 1) 模拟「上一个进程」：建了运行、写了 user 消息和计划，然后进程挂掉
        FileRunStore beforeRestart = new FileRunStore(mapper, dir.toString());
        AgentRun half = beforeRestart.create("kb-1", "E203 告警怎么处理", null);
        half.messages.add(Map.of("role", "system", "content", "sys"));
        half.messages.add(Map.of("role", "user", "content", "E203 告警怎么处理"));
        half.plan = List.of(PlanStep.of(0, "检索处理流程", "calculator"));
        half.toolCalls = 0;
        half.transition(RunState.ACTING);
        half.event("run_created", "kbId=kb-1");
        beforeRestart.save(half);
        String runId = half.id;

        // 2) 模拟重启：新 store 从磁盘加载，新运行时做恢复扫描
        FileRunStore afterRestart = new FileRunStore(new ObjectMapper(), dir.toString());
        TestModels.Scripted model = new TestModels.Scripted(TestModels.text("E203：先复位再观察"));
        ToolRegistry registry = new ToolRegistry(List.of(), List.of(), settings);
        AgentRuntime runtime = new AgentRuntime(afterRestart, model, registry, settings,
                PROPS, mapper, com.aihub.rag.support.TestMemory.empty(),
                com.aihub.rag.support.TestMemory.contexts(mapper));

        runtime.recover();
        AgentRun reloaded = afterRestart.get(runId);
        assertEquals(RunState.INTERRUPTED, reloaded.stateEnum());
        assertTrue(reloaded.events.stream().anyMatch(e -> "run_interrupted".equals(e.type())));

        // 3) 恢复：计划已存在，因此直接进入执行阶段，不重新规划
        runtime.resume(runId);
        awaitTerminal(reloaded);

        assertEquals(RunState.SUCCEEDED, reloaded.stateEnum());
        assertEquals("E203：先复位再观察", reloaded.answer);
        assertEquals(3, reloaded.messages.size(), "原有 2 条消息保留，只追加最终答案");
        assertEquals(PlanStep.SKIPPED, reloaded.plan.get(0).status());
        assertEquals(1, model.requestCount(), "恢复后不需要重新规划，只调一次模型");
        assertTrue(reloaded.events.stream().anyMatch(e -> "run_resumed".equals(e.type())));
    }

    @Test
    @DisplayName("已终态的运行不会被恢复扫描改写")
    void finishedRunIsNotInterruptedByRecovery() {
        FileRunStore store = new FileRunStore(mapper, dir.toString());
        AgentRun done = store.create("kb-1", "已完成", null);
        done.answer = "答案";
        done.transition(RunState.SUCCEEDED);
        store.save(done);

        FileRunStore reloaded = new FileRunStore(new ObjectMapper(), dir.toString());
        AgentRuntime runtime = new AgentRuntime(reloaded, new TestModels.Scripted(), 
                new ToolRegistry(List.of(), List.of(), settings), settings, PROPS, mapper,
                com.aihub.rag.support.TestMemory.empty(), com.aihub.rag.support.TestMemory.contexts(mapper));
        runtime.recover();

        assertEquals(RunState.SUCCEEDED, reloaded.get(done.id).stateEnum());
    }

    @Test
    @DisplayName("列表按开始时间倒序；损坏的文件只跳过，不阻止启动")
    void listIsSortedAndCorruptFileIsSkipped() throws Exception {
        FileRunStore store = new FileRunStore(mapper, dir.toString());
        AgentRun first = store.create("kb-1", "第一个", null);
        first.startedAtMs = 1_000L;
        store.save(first);
        AgentRun second = store.create("kb-1", "第二个", null);
        second.startedAtMs = 2_000L;
        store.save(second);

        Files.writeString(dir.resolve("broken.json"), "{ 这不是 JSON");

        FileRunStore reloaded = new FileRunStore(new ObjectMapper(), dir.toString());
        List<AgentRun> runs = reloaded.list();
        assertEquals(2, runs.size());
        assertEquals("第二个", runs.get(0).question);
        assertEquals("第一个", runs.get(1).question);
        assertThrows(IllegalArgumentException.class, () -> reloaded.get("missing"));
    }

    private static void awaitTerminal(AgentRun run) {
        long deadline = System.currentTimeMillis() + 5_000;
        while (System.currentTimeMillis() < deadline) {
            if (run.stateEnum().terminal()) {
                return;
            }
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        fail("等待终态超时，当前为 " + run.state);
    }
}
