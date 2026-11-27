package com.aihub.rag.workflow;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.Set;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;

/**
 * 引擎调度语义验证（不依赖外部 LLM）：并行分支聚合、条件分支跳过传播、判环、断点恢复。
 */
class WorkflowEngineTest {

    private final ObjectMapper mapper = new ObjectMapper();

    private WorkflowEngine engine() {
        return new WorkflowEngine(
                List.of(new com.aihub.rag.workflow.exec.StartNodeExecutor(),
                        new com.aihub.rag.workflow.exec.TemplateNodeExecutor(),
                        new com.aihub.rag.workflow.exec.FailNodeExecutor()),
                mapper);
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
}
