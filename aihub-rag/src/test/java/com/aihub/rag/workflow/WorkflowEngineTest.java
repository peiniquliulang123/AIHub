package com.aihub.rag.workflow;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.Set;

import com.aihub.rag.support.TestDatabase;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.AfterEach;

/**
 * 引擎调度语义验证（不依赖外部 LLM）：并行分支聚合、条件分支跳过传播、判环、断点恢复。
 */
class WorkflowEngineTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final List<WorkflowEngine> engines = new java.util.ArrayList<>();

    @AfterEach
    void closeEngines() {
        engines.forEach(WorkflowEngine::close);
    }

    private WorkflowEngine engine() {
        WorkflowEngine engine = new WorkflowEngine(
                List.of(new com.aihub.rag.workflow.exec.StartNodeExecutor(),
                        new com.aihub.rag.workflow.exec.TemplateNodeExecutor(),
                        new com.aihub.rag.workflow.exec.FailNodeExecutor()),
                mapper, TestDatabase.records());
        engines.add(engine);
        return engine;
    }

    private static final Set<String> TYPES = Set.of("start", "template", "fail", "condition");

    private void await(WorkflowRun run, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (WorkflowRun.RUNNING.equals(run.status()) && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
        }
        assertTrue(!WorkflowRun.RUNNING.equals(run.status()), "运行超时未结束");
    }

    @Test
    void parallelDiamondJoinsBothBranches() throws Exception {
        WorkflowDsl dsl = new WorkflowDsl("1.0",
                List.of(
                        new WorkflowDsl.NodeDef("start", "start", Map.of()),
                        new WorkflowDsl.NodeDef("a", "template", Map.of("template", "A{{start.output}}")),
                        new WorkflowDsl.NodeDef("b", "template", Map.of("template", "B{{start.output}}")),
                        new WorkflowDsl.NodeDef("join", "template", Map.of("template", "{{a}}+{{b}}"))),
                List.of(
                        new WorkflowDsl.EdgeDef("start", "a"),
                        new WorkflowDsl.EdgeDef("start", "b"),
                        new WorkflowDsl.EdgeDef("a", "join"),
                        new WorkflowDsl.EdgeDef("b", "join")));

        WorkflowRun run = engine().start(dsl, Map.of("query", "x"));
        await(run, 5000);

        assertEquals(WorkflowRun.SUCCEEDED, run.status());
        assertEquals("Ax+Bx", run.nodeRun("join", "template").output(),
                "并行分支结果应在汇聚节点聚合");
        assertEquals(NodeRunStatus.SUCCEEDED, run.nodeRun("a", "template").status());
        assertEquals(NodeRunStatus.SUCCEEDED, run.nodeRun("b", "template").status());
    }

    @Test
    void conditionPicksBranchAndSkipsOther() throws Exception {
        WorkflowDsl dsl = new WorkflowDsl("1.0",
                List.of(
                        new WorkflowDsl.NodeDef("start", "start", Map.of()),
                        new WorkflowDsl.NodeDef("cond", "condition", Map.of(
                                "left", "{{start.output}}", "op", "contains", "right", "告警",
                                "trueTarget", "t", "falseTarget", "f")),
                        new WorkflowDsl.NodeDef("t", "template", Map.of("template", "T{{start.output}}")),
                        new WorkflowDsl.NodeDef("f", "template", Map.of("template", "F{{start.output}}"))),
                List.of(
                        new WorkflowDsl.EdgeDef("start", "cond"),
                        new WorkflowDsl.EdgeDef("cond", "t"),
                        new WorkflowDsl.EdgeDef("cond", "f")));

        WorkflowRun run = engine().start(dsl, Map.of("query", "E203 告警怎么处理"));
        await(run, 5000);

        assertEquals(WorkflowRun.SUCCEEDED, run.status());
        assertEquals(NodeRunStatus.SUCCEEDED, run.nodeRun("t", "template").status());
        assertEquals(NodeRunStatus.SKIPPED, run.nodeRun("f", "template").status(),
                "未选中的分支应被标记 SKIPPED");
        assertTrue(run.nodeRun("t", "template").output().startsWith("T"));
    }

    @Test
    void parserRejectsCycle() throws Exception {
        String cyclic = """
                {"version":"1.0",
                 "nodes":[{"id":"a","type":"template","config":{"template":"x"}},
                          {"id":"b","type":"template","config":{"template":"y"}}],
                 "edges":[{"from":"a","to":"b"},{"from":"b","to":"a"}]}""";
        JsonNode dslJson = mapper.readTree(cyclic);
        assertThrows(IllegalArgumentException.class,
                () -> DslParser.parse(dslJson, TYPES));
    }

    @Test
    void parserRejectsUnknownTypeAndDuplicateStart() throws Exception {
        String bad = """
                {"version":"1.0",
                 "nodes":[{"id":"s1","type":"start","config":{}},
                          {"id":"s2","type":"start","config":{}},
                          {"id":"x","type":"no_such_type","config":{}}],
                 "edges":[{"from":"s1","to":"x"}]}""";
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> DslParser.parse(mapper.readTree(bad), TYPES));
        assertTrue(ex.getMessage().contains("start"), "错误信息应包含 start 数量问题");
        assertTrue(ex.getMessage().contains("no_such_type"), "错误信息应包含未知类型");
    }

    @Test
    void resumeAfterTransientFailure() throws Exception {
        WorkflowDsl dsl = new WorkflowDsl("1.0",
                List.of(
                        new WorkflowDsl.NodeDef("start", "start", Map.of()),
                        new WorkflowDsl.NodeDef("flaky", "fail", Map.of("fail_once", true)),
                        new WorkflowDsl.NodeDef("done", "template", Map.of("template", "D{{flaky.output}}"))),
                List.of(
                        new WorkflowDsl.EdgeDef("start", "flaky"),
                        new WorkflowDsl.EdgeDef("flaky", "done")));

        WorkflowEngine engine = engine();
        WorkflowRun run = engine.start(dsl, Map.of("query", "x"));
        await(run, 5000);
        assertEquals(WorkflowRun.FAILED, run.status(), "首次运行应因 fail 节点失败");
        assertEquals(1, run.nodeRun("flaky", "fail").attempt());
        assertEquals(NodeRunStatus.SUCCEEDED, run.nodeRun("start", "start").status(),
                "已成功节点的输出应保留");

        WorkflowRun resumed = engine.resume(run.id());
        await(resumed, 5000);
        assertEquals(WorkflowRun.SUCCEEDED, resumed.status(), "恢复重跑应成功");
        assertEquals(2, resumed.nodeRun("flaky", "fail").attempt(), "fail_once 节点恢复后放行");
        assertEquals(NodeRunStatus.SUCCEEDED, resumed.nodeRun("done", "template").status());
        assertTrue(resumed.nodeRun("done", "template").output().startsWith("D"));
    }

    @Test
    void manyConcurrentRunsCannotStarveNodeWorkers() throws Exception {
        WorkflowEngine engine = engine();
        WorkflowDsl dsl = new WorkflowDsl("1.0", List.of(
                new WorkflowDsl.NodeDef("start", "start", Map.of()),
                new WorkflowDsl.NodeDef("done", "template", Map.of("template", "{{start}}"))),
                List.of(new WorkflowDsl.EdgeDef("start", "done")));
        List<WorkflowRun> runs = java.util.stream.IntStream.range(0, 12)
                .mapToObj(i -> engine.start(dsl, Map.of("query", "run" + i))).toList();
        for (int i = 0; i < runs.size(); i++) {
            await(runs.get(i), 5000);
            assertEquals(WorkflowRun.SUCCEEDED, runs.get(i).status());
            assertEquals("run" + i, runs.get(i).nodeRun("done", "template").output());
        }
    }

    @Test
    void resumePreservesConditionDecisionAndSkipsUnchosenDescendants() throws Exception {
        WorkflowEngine engine = engine();
        WorkflowDsl dsl = new WorkflowDsl("1.0", List.of(
                new WorkflowDsl.NodeDef("start", "start", Map.of()),
                new WorkflowDsl.NodeDef("cond", "condition", Map.of("left", "{{start}}", "right", "告警",
                        "trueTarget", "flaky", "falseTarget", "other")),
                new WorkflowDsl.NodeDef("flaky", "fail", Map.of("fail_once", true)),
                new WorkflowDsl.NodeDef("other", "template", Map.of("template", "不应执行")),
                new WorkflowDsl.NodeDef("child", "template", Map.of("template", "不应执行")),
                new WorkflowDsl.NodeDef("done", "template", Map.of("template", "{{flaky}}"))),
                List.of(new WorkflowDsl.EdgeDef("start", "cond"), new WorkflowDsl.EdgeDef("cond", "flaky"),
                        new WorkflowDsl.EdgeDef("cond", "other"), new WorkflowDsl.EdgeDef("other", "child"),
                        new WorkflowDsl.EdgeDef("flaky", "done"), new WorkflowDsl.EdgeDef("child", "done")));
        WorkflowRun run = engine.start(dsl, Map.of("query", "告警"));
        await(run, 5000);
        assertEquals(WorkflowRun.FAILED, run.status());
        engine.resume(run.id());
        await(run, 5000);
        assertEquals(WorkflowRun.SUCCEEDED, run.status());
        assertEquals(1, run.nodeRun("cond", "condition").attempt());
        assertEquals(0, run.nodeRun("other", "template").attempt());
        assertEquals(NodeRunStatus.SKIPPED, run.nodeRun("child", "template").status());
        assertEquals(NodeRunStatus.SUCCEEDED, run.nodeRun("done", "template").status());
    }

    @Test
    void retryIsBoundedAndRetainsAttemptTrace() throws Exception {
        WorkflowDsl dsl = new WorkflowDsl("1.0", List.of(
                new WorkflowDsl.NodeDef("start", "start", Map.of()),
                new WorkflowDsl.NodeDef("flaky", "fail", Map.of("fail_once", true), new WorkflowDsl.RetryDef(2, 1000L))),
                List.of(new WorkflowDsl.EdgeDef("start", "flaky")));
        WorkflowRun run = engine().start(dsl, Map.of());
        await(run, 5000);
        assertEquals(WorkflowRun.SUCCEEDED, run.status());
        assertEquals(2, run.nodeRun("flaky", "fail").attempt());
        assertEquals(2, run.eventsAfter(0).stream().filter(e -> "node_started".equals(e.type()) && "flaky".equals(e.nodeId())).count());
    }

    @Test
    void timedOutAttemptCannotCommitLateOutput() throws Exception {
        java.util.concurrent.CountDownLatch returned = new java.util.concurrent.CountDownLatch(1);
        NodeExecutor slow = new NodeExecutor() {
            public String type() { return "slow"; }
            public String execute(WorkflowDsl.NodeDef node, Map<String, Object> context) {
                long until = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(150);
                while (System.nanoTime() < until) {
                    java.util.concurrent.locks.LockSupport.parkNanos(1_000_000);
                    Thread.interrupted();
                }
                returned.countDown();
                return "迟到的结果";
            }
        };
        WorkflowEngine engine = new WorkflowEngine(List.of(new com.aihub.rag.workflow.exec.StartNodeExecutor(), slow),
                mapper, TestDatabase.records());
        engines.add(engine);
        WorkflowRun run = engine.start(new WorkflowDsl("1.0", List.of(
                new WorkflowDsl.NodeDef("start", "start", Map.of()),
                new WorkflowDsl.NodeDef("slow", "slow", Map.of(), new WorkflowDsl.RetryDef(1, 30L))),
                List.of(new WorkflowDsl.EdgeDef("start", "slow"))), Map.of());
        await(run, 5000);
        assertEquals(WorkflowRun.FAILED, run.status());
        assertTrue(returned.await(2, java.util.concurrent.TimeUnit.SECONDS));
        assertEquals(null, run.nodeRun("slow", "slow").output());
        assertTrue(!run.context().containsKey("slow"));
        assertTrue(run.error().contains("超时"));
    }

    @Test
    void completedSiblingStillFailsWhenItFinishedAfterItsOwnDeadline() throws Exception {
        NodeExecutor delay = new NodeExecutor() {
            public String type() { return "delay"; }
            public String execute(WorkflowDsl.NodeDef node, Map<String, Object> context) {
                try {
                    Thread.sleep(((Number) node.config().get("ms")).longValue());
                    return "完成";
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("被中断", e);
                }
            }
        };
        WorkflowEngine engine = new WorkflowEngine(List.of(new com.aihub.rag.workflow.exec.StartNodeExecutor(), delay),
                mapper, TestDatabase.records());
        engines.add(engine);
        WorkflowRun run = engine.start(new WorkflowDsl("1.0", List.of(
                new WorkflowDsl.NodeDef("start", "start", Map.of()),
                new WorkflowDsl.NodeDef("first", "delay", Map.of("ms", 180), new WorkflowDsl.RetryDef(1, 1000L)),
                new WorkflowDsl.NodeDef("second", "delay", Map.of("ms", 100), new WorkflowDsl.RetryDef(1, 30L))),
                List.of(new WorkflowDsl.EdgeDef("start", "first"), new WorkflowDsl.EdgeDef("start", "second"))), Map.of());
        await(run, 5000);
        assertEquals(WorkflowRun.FAILED, run.status());
        assertEquals(NodeRunStatus.SUCCEEDED, run.nodeRun("first", "delay").status());
        assertEquals(NodeRunStatus.FAILED, run.nodeRun("second", "delay").status());
        assertTrue(run.nodeRun("second", "delay").error().contains("超时"));
    }

    @Test
    void activeIncomingEdgeCanStillReachSharedBranchTarget() throws Exception {
        WorkflowDsl dsl = new WorkflowDsl("1.0", List.of(
                new WorkflowDsl.NodeDef("start", "start", Map.of()),
                new WorkflowDsl.NodeDef("cond", "condition", Map.of("left", "{{start}}", "right", "yes",
                        "trueTarget", "chosen", "falseTarget", "shared")),
                new WorkflowDsl.NodeDef("chosen", "template", Map.of("template", "选中")),
                new WorkflowDsl.NodeDef("shared", "template", Map.of("template", "仍然可达"))),
                List.of(new WorkflowDsl.EdgeDef("start", "cond"), new WorkflowDsl.EdgeDef("cond", "chosen"),
                        new WorkflowDsl.EdgeDef("cond", "shared"), new WorkflowDsl.EdgeDef("start", "shared")));
        WorkflowRun run = engine().start(dsl, Map.of("query", "yes"));
        await(run, 5000);
        assertEquals(WorkflowRun.SUCCEEDED, run.status());
        assertEquals(NodeRunStatus.SUCCEEDED, run.nodeRun("shared", "template").status());
    }

    @Test
    void parserRejectsUnreachableReferencesAndInvalidBranchTargets() throws Exception {
        String invalid = """
                {"nodes":[{"id":"start","type":"start"},
                  {"id":"a","type":"template","config":{"template":"{{unknown}}"}},
                  {"id":"cond","type":"condition","config":{"trueTarget":"a","falseTarget":"absent"}}],
                 "edges":[{"from":"start","to":"a"}]}""";
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> DslParser.parse(mapper.readTree(invalid), TYPES));
        assertTrue(error.getMessage().contains("变量引用"));
        assertTrue(error.getMessage().contains("无法从 start"));
        assertTrue(error.getMessage().contains("trueTarget"));
    }
}
