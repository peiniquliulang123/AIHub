package com.aihub.rag.runtime;

import com.aihub.rag.support.TestDatabase;
import com.aihub.rag.support.TestMemory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.aihub.rag.config.RagProperties;
import com.aihub.rag.runtime.tools.CalculatorTool;
import com.aihub.rag.runtime.tools.CreateTicketTool;
import com.aihub.rag.runtime.tools.SearchTicketsTool;
import com.aihub.rag.runtime.tools.TicketStore;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 运行时状态机测试：计划 → 工具 → 审批 → 预算 → 收尾。
 *
 * <p>全部使用脚本化模型，因此断言的是<b>运行时行为</b>（状态转换、消息配对、审批挂起与回填顺序），
 * 不是模型质量。
 */
class AgentRuntimeTest {

    private static final RagProperties PROPS = new RagProperties(null, null, null, null, null);

    @TempDir
    Path dir;

    private final ObjectMapper mapper = new ObjectMapper();
    private TicketStore tickets;
    private ToolRegistry registry;
    private RuntimeSettings settings;

    @BeforeEach
    void setUp() {
        tickets = new TicketStore(TestDatabase.jdbc());
        settings = RuntimeSettings.of(8, 8, 100_000, 60_000, true, "create_ticket");
        registry = new ToolRegistry(
                List.<RuntimeTool>of(new CalculatorTool(), new CreateTicketTool(tickets),
                        new SearchTicketsTool(tickets)),
                List.of(), settings);
    }

    private AgentRuntime runtime(TestModels.Scripted model, RuntimeSettings runtimeSettings,
                                 String subdir) {
        FileRunStore store = new FileRunStore(mapper, dir.resolve(subdir).toString());
        return new AgentRuntime(store, model, registry, runtimeSettings, PROPS, mapper,
                TestMemory.empty(), TestMemory.contexts(mapper));
    }

    // ---------------------------------------------------------------- 主链路

    @Test
    @DisplayName("规划 → 调用计算器 → 给出答案，全链路落盘且计划标记完成")
    void plansThenCallsToolThenAnswers() {
        TestModels.Scripted model = new TestModels.Scripted(
                TestModels.plan("计算运维窗口时长", "calculator"),
                TestModels.toolCalls("c1", "calculator", "{\"expression\":\"(12+8)*3/5\"}"),
                TestModels.text("运维窗口为 12 分钟"));
        AgentRuntime runtime = runtime(model, settings, "t1");

        AgentRun run = runtime.submit("kb-1", "算一下运维窗口", null);
        awaitTerminal(run);

        assertEquals(RunState.SUCCEEDED, run.stateEnum());
        assertEquals("运维窗口为 12 分钟", run.answer);
        assertEquals(3, run.modelCalls);
        assertEquals(1, run.toolCalls);
        assertEquals(3, model.requestCount());

        assertEquals(1, run.plan.size());
        assertEquals(PlanStep.DONE, run.plan.get(0).status());

        Map<String, Object> toolMsg = toolMessage(run, "c1");
        assertTrue(String.valueOf(toolMsg.get("content")).contains("= 12"));

        // 第二轮请求的第一条是「当前计划步骤」提示……
        List<Map<String, Object>> secondRequest = messagesOf(model.requests().get(1));
        assertEquals("system", secondRequest.get(0).get("role"));
        assertTrue(secondRequest.stream().anyMatch(m -> "system".equals(m.get("role"))
                && String.valueOf(m.get("content")).contains("当前计划步骤")));
        // ……但这条提示是临时的，不会污染持久化轨迹
        assertFalse(run.messages.stream().anyMatch(m ->
                String.valueOf(m.get("content")).contains("当前计划步骤")));
    }

    @Test
    @DisplayName("规划输出不是 JSON 时退化为单步计划，运行继续而不是失败")
    void invalidPlanFallsBackToSingleStep() {
        TestModels.Scripted model = new TestModels.Scripted(
                TestModels.text("我不太确定怎么拆"),
                TestModels.text("退化为单步后的答案"));
        AgentRuntime runtime = runtime(model, settings, "t2");

        AgentRun run = runtime.submit("kb-1", "随便问问", null);
        awaitTerminal(run);

        assertEquals(RunState.SUCCEEDED, run.stateEnum());
        assertEquals(1, run.plan.size());
        assertEquals("随便问问", run.plan.get(0).goal());
        assertEquals(PlanStep.SKIPPED, run.plan.get(0).status());
    }

    @Test
    @DisplayName("未知工具名不会被执行，而是作为失败结果回填让模型自纠错")
    void unknownToolBecomesFailureResult() {
        TestModels.Scripted model = new TestModels.Scripted(
                TestModels.plan("查一下", "kb_search"),
                TestModels.toolCalls("c1", "nope", "{}"),
                TestModels.text("我换个方式回答"));
        AgentRuntime runtime = runtime(model, settings, "t3");

        AgentRun run = runtime.submit("kb-1", "用不存在的工具", null);
        awaitTerminal(run);

        assertEquals(RunState.SUCCEEDED, run.stateEnum());
        assertTrue(String.valueOf(toolMessage(run, "c1").get("content")).contains("工具未注册"));
        // 未注册的调用仍然计入「调用尝试」：否则模型可以靠编造工具名绕过工具预算
        assertEquals(1, run.toolCalls);
    }

    // ---------------------------------------------------------------- 审批

    @Test
    @DisplayName("写工具挂起等待审批：未审批前不产生任何副作用，审批后按原序回填并继续")
    void writeToolWaitsForApprovalThenExecutes() {
        TestModels.Scripted model = new TestModels.Scripted(
                TestModels.plan("登记工单", "create_ticket"),
                TestModels.toolCalls("c1", "create_ticket",
                        "{\"title\":\"E203 告警未复位\",\"severity\":\"high\"}"),
                TestModels.text("工单已登记，编号 T-1"));
        AgentRuntime runtime = runtime(model, settings, "t4");

        AgentRun run = runtime.submit("kb-1", "给 E203 建个工单", null);
        awaitState(run, RunState.WAITING_APPROVAL);

        assertEquals(List.of("c1"), run.pendingApprovals);
        assertEquals(0, tickets.size(), "审批前不能产生副作用");
        assertTrue(toolCallIds(run).isEmpty(), "审批前不能回填 tool 消息");

        runtime.approve(run.id, "c1", true, null);
        awaitTerminal(run);

        assertEquals(RunState.SUCCEEDED, run.stateEnum());
        assertEquals(1, tickets.size());
        assertEquals(List.of("c1"), toolCallIds(run));
        assertTrue(String.valueOf(toolMessage(run, "c1").get("content")).contains("T-1"));
    }

    @Test
    @DisplayName("拒绝审批：不执行工具，把拒绝作为工具结果回填，模型改口")
    void rejectedApprovalDoesNotExecute() {
        TestModels.Scripted model = new TestModels.Scripted(
                TestModels.plan("登记工单", "create_ticket"),
                TestModels.toolCalls("c1", "create_ticket", "{\"title\":\"重启核心交换机\"}"),
                TestModels.text("好的，未创建工单，建议先人工确认"));
        AgentRuntime runtime = runtime(model, settings, "t5");

        AgentRun run = runtime.submit("kb-1", "重启交换机", null);
        awaitState(run, RunState.WAITING_APPROVAL);

        runtime.approve(run.id, "c1", false, "涉及变更，先人工确认");
        awaitTerminal(run);

        assertEquals(RunState.SUCCEEDED, run.stateEnum());
        assertEquals(0, tickets.size());
        String content = String.valueOf(toolMessage(run, "c1").get("content"));
        assertTrue(content.contains("用户拒绝"));
        assertTrue(content.contains("涉及变更"));
        assertTrue(run.events.stream().anyMatch(e -> "tool_rejected".equals(e.type())));
    }

    @Test
    @DisplayName("一批里有多个调用时整批挂起；逐个审批后仍按模型给出的调用顺序回填")
    void batchApprovalMaterializesInOriginalOrder() {
        TestModels.Scripted model = new TestModels.Scripted(
                TestModels.plan("登记并计算", "create_ticket"),
                TestModels.toolCalls(
                        "c1", "create_ticket", "{\"title\":\"磁盘告警\",\"severity\":\"medium\"}",
                        "c2", "calculator", "{\"expression\":\"7*24\"}"),
                TestModels.text("已完成两项操作"));
        AgentRuntime runtime = runtime(model, settings, "t6");

        AgentRun run = runtime.submit("kb-1", "建工单并算时长", null);
        awaitState(run, RunState.WAITING_APPROVAL);
        assertEquals(List.of("c1", "c2"), run.pendingApprovals);

        // 先批准第二个：整批未完成，不能回填任何 tool 消息（否则协议里出现半批结果）
        runtime.approve(run.id, "c2", true, null);
        assertEquals(RunState.WAITING_APPROVAL, run.stateEnum());
        assertTrue(toolCallIds(run).isEmpty());
        assertEquals(0, tickets.size());

        runtime.approve(run.id, "c1", true, null);
        awaitTerminal(run);

        assertEquals(RunState.SUCCEEDED, run.stateEnum());
        assertEquals(List.of("c1", "c2"), toolCallIds(run), "回填顺序必须与调用顺序一致");
        assertEquals(1, tickets.size());
    }

    @Test
    @DisplayName("非等待审批状态下审批被拒绝；等待审批时不能直接 resume")
    void approvalGuardsAreEnforced() {
        TestModels.Scripted model = new TestModels.Scripted(
                TestModels.plan("登记工单", "create_ticket"),
                TestModels.toolCalls("c1", "create_ticket", "{\"title\":\"x\"}"),
                TestModels.text("完成"));
        AgentRuntime runtime = runtime(model, settings, "t7");

        AgentRun run = runtime.submit("kb-1", "建工单", null);
        awaitState(run, RunState.WAITING_APPROVAL);

        assertThrows(IllegalStateException.class, () -> runtime.resume(run.id));
        assertThrows(IllegalArgumentException.class,
                () -> runtime.approve(run.id, "not-exist", true, null));

        runtime.approve(run.id, "c1", true, null);
        awaitTerminal(run);
        assertThrows(IllegalStateException.class,
                () -> runtime.approve(run.id, "c1", true, null));
    }

    // ---------------------------------------------------------------- 预算

    @Test
    @DisplayName("工具调用预算耗尽：去掉 tools 强制收尾，状态记为 EXPIRED 而不是 FAILED")
    void budgetExhaustionForcesWrapUp() {
        RuntimeSettings tight = RuntimeSettings.of(8, 1, 100_000, 60_000, true, "create_ticket");
        TestModels.Scripted model = new TestModels.Scripted(
                TestModels.plan("反复查询", "calculator"),
                TestModels.toolCalls("c1", "calculator", "{\"expression\":\"1+1\"}"),
                TestModels.text("预算耗尽，基于已有信息给出结论"));
        AgentRuntime runtime = runtime(model, tight, "t8");

        AgentRun run = runtime.submit("kb-1", "算点东西", null);
        awaitTerminal(run);

        assertEquals(RunState.EXPIRED, run.stateEnum());
        assertEquals("预算耗尽，基于已有信息给出结论", run.answer);
        assertEquals(1, run.toolCalls);
        assertTrue(run.events.stream().anyMatch(e -> "budget_exhausted".equals(e.type())));

        // 收尾请求必须不带 tools，否则模型还能继续发起调用
        assertFalse(model.lastRequest().containsKey("tools"));
    }

    @Test
    @DisplayName("模型调用预算耗尽同样走收尾，不会无限循环")
    void modelCallBudgetAlsoWrapsUp() {
        RuntimeSettings tight = RuntimeSettings.of(2, 8, 100_000, 60_000, true, "create_ticket");
        TestModels.Scripted model = new TestModels.Scripted(
                TestModels.plan("查询", "calculator"),
                TestModels.toolCalls("c1", "calculator", "{\"expression\":\"2*2\"}"),
                TestModels.text("到此为止"));
        AgentRuntime runtime = runtime(model, tight, "t9");

        AgentRun run = runtime.submit("kb-1", "算", null);
        awaitTerminal(run);

        assertEquals(RunState.EXPIRED, run.stateEnum());
        // 2 次预算内调用 + 1 次收尾调用：预算是「有界超出」，不会无限增长
        assertEquals(3, run.modelCalls);
        assertFalse(model.lastRequest().containsKey("tools"));
        assertNotNull(run.answer);
    }

    // ---------------------------------------------------------------- 并行工具

    @Test
    @DisplayName("一轮多个工具并行执行，结果仍按调用顺序回填且 id 配对")
    void parallelToolCallsKeepOrderAndPairing() {
        TestModels.Scripted model = new TestModels.Scripted(
                TestModels.plan("并行计算", "calculator"),
                TestModels.toolCalls(
                        "c1", "calculator", "{\"expression\":\"1+1\"}",
                        "c2", "calculator", "{\"expression\":\"2+2\"}"),
                TestModels.text("两个结果都拿到了"));
        AgentRuntime runtime = runtime(model, settings, "t10");

        AgentRun run = runtime.submit("kb-1", "算两个式子", null);
        awaitTerminal(run);

        assertEquals(RunState.SUCCEEDED, run.stateEnum());
        assertEquals(List.of("c1", "c2"), toolCallIds(run));
        assertTrue(String.valueOf(toolMessage(run, "c1").get("content")).contains("= 2"));
        assertTrue(String.valueOf(toolMessage(run, "c2").get("content")).contains("= 4"));
        assertEquals(2, run.toolCalls);
    }

    // ---------------------------------------------------------------- 取消与查询

    @Test
    @DisplayName("等待审批的运行可以取消，取消后审批与再次取消都是无效操作")
    void cancelFromWaitingApproval() {
        TestModels.Scripted model = new TestModels.Scripted(
                TestModels.plan("登记工单", "create_ticket"),
                TestModels.toolCalls("c1", "create_ticket", "{\"title\":\"x\"}"));
        AgentRuntime runtime = runtime(model, settings, "t11");

        AgentRun run = runtime.submit("kb-1", "建工单", null);
        awaitState(run, RunState.WAITING_APPROVAL);

        runtime.cancel(run.id);
        awaitState(run, RunState.CANCELLED);

        assertThrows(IllegalStateException.class, () -> runtime.approve(run.id, "c1", true, null));
        assertEquals(RunState.CANCELLED, runtime.cancel(run.id).stateEnum());
        assertTrue(run.events.stream().anyMatch(e -> "run_cancelled".equals(e.type())));
    }

    @Test
    @DisplayName("运行快照不暴露消息轨迹，但暴露计划、预算与耗时")
    void runViewHidesMessages() {
        TestModels.Scripted model = new TestModels.Scripted(
                TestModels.plan("计算", "calculator"),
                TestModels.toolCalls("c1", "calculator", "{\"expression\":\"1+1\"}"),
                TestModels.text("结果是 2"));
        AgentRuntime runtime = runtime(model, settings, "t12");

        AgentRun run = runtime.submit("kb-1", "算", null);
        awaitTerminal(run);

        RunView view = RunView.of(run, settings);
        assertEquals(RunState.SUCCEEDED.name(), view.state());
        assertEquals("结果是 2", view.answer());
        assertEquals(1, view.toolCalls());
        assertEquals(8, view.budget().maxModelCalls());
        assertTrue(view.messagesCount() >= 4);
        assertTrue(view.elapsedMs() >= 0);
    }

    @Test
    @DisplayName("查询不存在的运行抛出明确异常")
    void missingRunIsRejected() {
        TestModels.Scripted model = new TestModels.Scripted();
        AgentRuntime runtime = runtime(model, settings, "t13");
        assertThrows(IllegalArgumentException.class, () -> runtime.get("no-such-run"));
    }

    // ---------------------------------------------------------------- 辅助

    private static List<Map<String, Object>> messagesOf(Map<String, Object> request) {
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> messages = (List<Map<String, Object>>) request.get("messages");
        return messages;
    }

    private static Map<String, Object> toolMessage(AgentRun run, String callId) {
        for (Map<String, Object> message : run.messages) {
            if ("tool".equals(message.get("role")) && callId.equals(message.get("tool_call_id"))) {
                return message;
            }
        }
        throw new AssertionError("找不到 tool 消息: " + callId);
    }

    private static List<String> toolCallIds(AgentRun run) {
        List<String> ids = new ArrayList<>();
        for (Map<String, Object> message : run.messages) {
            if ("tool".equals(message.get("role"))) {
                ids.add(String.valueOf(message.get("tool_call_id")));
            }
        }
        return ids;
    }

    private static void awaitState(AgentRun run, RunState expected) {
        long deadline = System.currentTimeMillis() + 5_000;
        while (System.currentTimeMillis() < deadline) {
            if (run.stateEnum() == expected) {
                return;
            }
            sleep(10);
        }
        fail("等待状态 " + expected + " 超时，当前为 " + run.state);
    }

    private static void awaitTerminal(AgentRun run) {
        long deadline = System.currentTimeMillis() + 5_000;
        while (System.currentTimeMillis() < deadline) {
            if (run.stateEnum().terminal()) {
                return;
            }
            sleep(10);
        }
        fail("等待终态超时，当前为 " + run.state + "，错误: " + run.error);
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
