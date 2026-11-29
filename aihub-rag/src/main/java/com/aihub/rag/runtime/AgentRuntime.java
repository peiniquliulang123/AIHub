package com.aihub.rag.runtime;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import com.aihub.rag.config.RagProperties;
import com.aihub.rag.memory.ContextAssembler;
import com.aihub.rag.memory.ConversationMemory;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.stereotype.Component;

/**
 * Agent 运行时：把「一次任务」变成可持久化、可中断、可恢复、可审批的状态机。
 *
 * <p>与 {@link com.aihub.rag.agent.AgentService} 的区别：
 * <ul>
 *   <li>AgentService 是方法内的同步循环：调用返回即结束，崩了就没了，没有预算概念</li>
 *   <li>本类是「运行」驱动：每推进一步就落盘检查点，崩溃后 {@code resume} 从断点继续</li>
 * </ul>
 *
 * <p>一轮执行的顺序：
 * <pre>
 *   预算检查 → 解析工具表 → 请求模型 → 有 tool_calls？
 *        ├─ 需要审批 → 整批挂起（WAITING_APPROVAL）→ 人工审批 → 按原序回填 → 继续
 *        ├─ 不需要   → 并行执行（可配置）→ 按调用序回填 tool 消息 → 继续
 *        └─ 无       → 保存答案 → SUCCEEDED
 *   预算耗尽 → 去掉 tools 再问一次 → 保存答案 → EXPIRED
 * </pre>
 *
 * <p><b>并发边界（诚实声明）</b>：
 * <ul>
 *   <li>同一 run 用 {@link AgentRun#lock} 串行驱动；模型调用期间持锁，因此同一 run 的
 *       审批/恢复请求会等待，取消通过 {@link AgentRun#cancelRequested} 在步骤边界生效（不保证立即停止远端生成）。</li>
 *   <li>并行执行只并行「工具调用」，消息回填严格按模型给出的调用顺序，保证 tool_call_id 配对。</li>
 *   <li>预算按批次检查，一批多个工具调用可能让 toolCalls 略超上限一个批次。</li>
 * </ul>
 */
@Component
public class AgentRuntime {

    private static final Logger log = LoggerFactory.getLogger(AgentRuntime.class);

    /** 规划提示：只要求结构化输出，解析失败会退化成单步计划而不是让整个运行失败。 */
    private static final String PLANNER_PROMPT = """
            你是任务规划器。把用户请求拆成 1 到 5 个可执行步骤。
            每一步给出 goal（要达成的结果）和 tool（需要调用的工具名，可为 null）。
            只输出 JSON，不要任何解释：
            {"steps":[{"goal":"检索告警处理流程","tool":"kb_search"}]}
            """;

    private static final String BASE_SYSTEM = """
            你是企业运维智能助手，运行在一个带预算与审批的执行运行时里。
            规则：
            1. 先规划再执行，需要事实时调用工具，不要编造工具未返回的信息。
            2. 工具失败会以错误文本返回，你可以调整参数重试或换一种方式。
            3. 写操作（创建工单等）需要人工审批，被拒绝时不要重复尝试，改为向用户说明。
            4. 回答简明、可执行；引用资料时注明来源小节。
            """;

    private final RunStore store;
    private final ChatModel model;
    private final ToolRegistry tools;
    private final RuntimeSettings settings;
    private final RagProperties properties;
    private final ObjectMapper mapper;
    private final ConversationMemory memory;
    private final ContextAssembler contexts;

    private final ExecutorService drivers = Executors.newFixedThreadPool(4, r -> {
        Thread t = new Thread(r, "runtime-driver");
        t.setDaemon(true);
        return t;
    });

    private final ExecutorService workers = Executors.newFixedThreadPool(4, r -> {
        Thread t = new Thread(r, "runtime-tool");
        t.setDaemon(true);
        return t;
    });

    public AgentRuntime(RunStore store, ChatModel model, ToolRegistry tools,
                        RuntimeSettings settings, RagProperties properties, ObjectMapper mapper,
                        ConversationMemory memory, ContextAssembler contexts) {
        this.store = store;
        this.model = model;
        this.tools = tools;
        this.settings = settings;
        this.properties = properties;
        this.mapper = mapper;
        this.memory = memory;
        this.contexts = contexts;
    }

    // ---------------------------------------------------------------- 生命周期

    /**
     * 启动核查所有非终态，包括部分审批。未确认写入进入 NEEDS_RECONCILE，
     * 未授权批次继续等待审批，其他运行进入 INTERRUPTED；启动本身不执行工具。
     */
    @PostConstruct
    public void recoverOnBoot() {
        recover();
        // 终态检查点是发布凭证。崩溃可能发生在它提交之后、会话归档之前；按 runId 幂等补齐。
        // 这里只做本地 SQL 操作，启动不会自动调用模型或重放工具。
        for (AgentRun run : store.list()) {
            if (run.conversationId == null || run.conversationId.isBlank()) {
                run.conversationId = run.id;
                checkpoint(run);
            }
            if (hasCompletedAnswer(run)) {
                memory.archive(run.kbId, run.conversationId, run.id, run.messages);
            }
        }
    }

    void recover() {
        for (AgentRun run : store.findUnfinished()) {
            if (!run.lock.tryLock()) {
                continue;
            }
            try {
                if (run.stateEnum().terminal()) {
                    continue;
                }
                String previous = run.state;
                if (hasUncertainWrites(run)) {
                    run.toolExecutions.replaceAll((id, execution) ->
                            execution.sideEffect() && !execution.completed() ? execution.unknown() : execution);
                    run.transition(RunState.NEEDS_RECONCILE);
                    run.event("reconcile_required", "存在意图但结果未确认；禁止重放写入");
                } else if (run.stateEnum() == RunState.WAITING_APPROVAL && !run.pendingApprovals.isEmpty()) {
                    continue; // 未批准的调用不能被启动恢复提升为已授权。
                } else {
                    run.transition(RunState.INTERRUPTED);
                    run.event("run_interrupted", "进程重启：从 " + previous + " 中断，等待 resume 继续");
                }
                checkpoint(run);
                log.warn("[runtime] 运行 {} 恢复为 {}（原状态 {}）", run.id, run.state, previous);
            } finally {
                run.lock.unlock();
            }
        }
    }

    @PreDestroy
    public void close() {
        drivers.shutdownNow();
        workers.shutdownNow();
    }

    // ---------------------------------------------------------------- 对外操作

    /** 提交一次任务：立即返回运行记录（QUEUED），执行在驱动线程里异步推进。 */
    public AgentRun submit(String kbId, String question, String conversationId) {
        String resolvedConversation = conversationId == null || conversationId.isBlank()
                ? UUID.randomUUID().toString() : conversationId;
        ConversationMemory.Context history = memory.context(kbId, resolvedConversation, question);
        AgentRun run = store.create(kbId, question, resolvedConversation);
        run.memoryContext = history;
        run.messages.add(Map.of("role", "system", "content", BASE_SYSTEM + "\n当前知识库 ID：" + kbId));
        run.messages.add(Map.of("role", "user", "content", question));
        run.event("run_created", "kbId=" + kbId);
        checkpoint(run);
        submitDrive(run);
        return run;
    }

    public AgentRun get(String runId) {
        return store.get(runId);
    }

    public List<AgentRun> list() {
        return store.list();
    }

    /**
     * 审批一个待执行的工具调用。
     *
     * @param toolCallId 必须属于当前待审批批次
     * @param approved   false 表示拒绝，会把「用户拒绝」作为工具结果回填，让模型改路
     */
    public AgentRun approve(String runId, String toolCallId, boolean approved, String note) {
        AgentRun run = store.get(runId);
        if (!run.lock.tryLock()) {
            throw new IllegalStateException("运行正在执行中，请稍后重试");
        }
        try {
            if (run.stateEnum() != RunState.WAITING_APPROVAL) {
                throw new IllegalStateException("运行不在等待审批状态: " + run.state);
            }
            if (!run.pendingApprovals.contains(toolCallId)) {
                throw new IllegalArgumentException("该调用不在待审批列表: " + toolCallId);
            }
            Map<String, Object> call = requireCall(run, toolCallId);
            String name = callName(call);
            String result;
            if (!approved) {
                result = "用户拒绝执行该操作"
                        + (note == null || note.isBlank() ? "" : "：" + note);
                run.event("tool_rejected", name + " (" + toolCallId + ")");
            } else {
                // 授权决定必须和意图一起先落盘，结果未知时不能靠再次审批重放。
                run.pendingApprovals.remove(toolCallId);
                Map<String, RuntimeTool> available = tools.resolve();
                prepareIntent(run, call, available);
                ToolOutcome outcome = invoke(run, call, available);
                acceptOutcome(run, call, outcome);
                if (outcome.unknown()) {
                    return run;
                }
                result = outcome.result();
                run.event("tool_approved", name + " (" + toolCallId + ")");
            }
            run.pendingResults.put(toolCallId, result);
            run.pendingApprovals.remove(toolCallId);
            if (run.pendingApprovals.isEmpty()) {
                materializeBatch(run);
                run.transition(RunState.ACTING);
                run.event("approval_completed", "批次已全部处理，继续执行");
                checkpoint(run);
                submitDrive(run);
            } else {
                checkpoint(run);
            }
            return run;
        } finally {
            run.lock.unlock();
        }
    }

    /** 取消：设置标记并在能拿到锁时立即转终态，拿不到则由驱动线程在步骤边界收尾。 */
    public AgentRun cancel(String runId) {
        AgentRun run = store.get(runId);
        run.cancelRequested = true;
        boolean locked = false;
        try {
            locked = run.lock.tryLock(300, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (!locked) {
            return run; // 驱动线程会在下一个边界看到标记并收尾
        }
        try {
            if (!run.stateEnum().terminal()) {
                checkpointTransition(run, RunState.CANCELLED, "run_cancelled", "用户取消");
            }
            return run;
        } finally {
            run.lock.unlock();
        }
    }

    /** 从检查点恢复：仅接受非终态且非等待审批的运行。 */
    public AgentRun resume(String runId) {
        AgentRun run = store.get(runId);
        if (!run.lock.tryLock()) {
            throw new IllegalStateException("运行正在执行中，无法恢复");
        }
        try {
            if (run.stateEnum().terminal()) {
                return run;
            }
            if (run.stateEnum() == RunState.WAITING_APPROVAL) {
                throw new IllegalStateException("等待审批的运行请调用审批接口");
            }
            run.cancelRequested = false;
            run.transition(RunState.ACTING);
            run.event("run_resumed", "从检查点恢复，保留 " + run.messages.size() + " 条消息");
            checkpoint(run);
        } finally {
            run.lock.unlock();
        }
        submitDrive(run);
        return run;
    }

    /** 人工只提交已核查结果；同结果重试幂等，不允许覆盖已经确认的事实。 */
    public AgentRun reconcile(String runId, String toolCallId, String result) {
        if (toolCallId == null || toolCallId.isBlank() || result == null || result.isBlank()) {
            throw new IllegalArgumentException("toolCallId 和已核查 result 不能为空");
        }
        AgentRun run = store.get(runId);
        if (!run.lock.tryLock()) {
            throw new IllegalStateException("运行正在执行中，请稍后核实");
        }
        try {
            ToolExecution execution = run.toolExecutions.get(toolCallId);
            if (execution == null) {
                throw new IllegalArgumentException("找不到执行意图: " + toolCallId);
            }
            if (execution.completed()) {
                if (!result.equals(execution.result())) {
                    throw new IllegalStateException("已确认结果不可覆盖");
                }
                return run;
            }
            boolean cancelled = run.stateEnum() == RunState.CANCELLED;
            if ((run.stateEnum() != RunState.NEEDS_RECONCILE && !cancelled) || !execution.sideEffect()) {
                throw new IllegalStateException("运行不在待核实状态");
            }
            requireCall(run, toolCallId);
            try {
                acceptOutcome(run, requireCall(run, toolCallId), new ToolOutcome(result, false));
                run.pendingApprovals.remove(toolCallId);
                run.event("tool_reconciled", execution.toolName() + " (" + toolCallId + ")");
                if (!cancelled) {
                    run.transition(hasUncertainWrites(run) ? RunState.NEEDS_RECONCILE : RunState.INTERRUPTED);
                }
                checkpoint(run);
            } catch (CheckpointFailure e) {
                // Restore an already committed cancellation; this does not announce a new terminal result.
                if (cancelled) run.transition(RunState.CANCELLED);
                throw e;
            }
            return run;
        } finally {
            run.lock.unlock();
        }
    }

    // ---------------------------------------------------------------- 驱动

    private void submitDrive(AgentRun run) {
        drivers.submit(() -> drive(run));
    }

    private void drive(AgentRun run) {
        if (!run.lock.tryLock()) {
            return; // 已有驱动线程在推进
        }
        try {
            // 工具表按「一次驱动」解析一次：避免每轮都做 MCP 握手，也保证一次运行内工具集合稳定。
            Map<String, RuntimeTool> available = tools.resolve();
            while (true) {
                if (run.cancelRequested && !run.stateEnum().terminal()) {
                    checkpointTransition(run, RunState.CANCELLED, "run_cancelled", "用户取消");
                    return;
                }
                if (!step(run, available)) {
                    return;
                }
            }
        } catch (CheckpointFailure e) {
            // 保存失败可能发生在原子替换前或之后，不能再写 FAILED 覆盖磁盘上的最后凭证。
            log.error("[runtime] 检查点失败，停止驱动 runId={}", run.id, e);
        } catch (Exception e) {
            log.error("[runtime] 运行异常 runId={}", run.id, e);
            try {
                run.error = rootMessage(e);
                boolean uncertain = hasUncertainWrites(run);
                checkpointTransition(run, uncertain ? RunState.NEEDS_RECONCILE : RunState.FAILED,
                        uncertain ? "reconcile_required" : "run_failed", run.error);
            } catch (Exception saveError) {
                log.error("[runtime] 失败状态落盘也失败 runId={}", run.id, saveError);
            }
        } finally {
            run.lock.unlock();
            if (hasCompletedAnswer(run)) {
                // 不占用 run 的锁进行网络维护；答案与完整轨迹已经持久化。
                try {
                    memory.archive(run.kbId, run.conversationId, run.id, run.messages);
                    memory.maintain(run.kbId, run.conversationId);
                } catch (Exception e) {
                    log.warn("[runtime] 会话维护待重试 runId={}: {}", run.id, e.getMessage());
                }
            }
        }
    }

    /** 推进一步；返回 true 表示还可以继续。 */
    private boolean step(AgentRun run, Map<String, RuntimeTool> available) {
        RunState state = run.stateEnum();
        if (state.terminal() || state == RunState.WAITING_APPROVAL || state == RunState.INTERRUPTED
                || state == RunState.NEEDS_RECONCILE) {
            return false;
        }
        // 恢复必须先补齐旧批次；预算收尾和下一轮模型都不能跨过未配对调用。
        if (!unresolvedCalls(run).isEmpty()) {
            return restoreBatch(run, available);
        }
        if (run.plan == null) {
            return planning(run);
        }
        return acting(run, available);
    }

    // ---------------------------------------------------------------- 规划

    private boolean planning(AgentRun run) {
        run.transition(RunState.PLANNING);
        run.event("planning_started", null);
        Map<String, Object> body = baseBody();
        body.put("messages", contexts.assemble(List.of(
                Map.of("role", "system", "content", PLANNER_PROMPT),
                Map.of("role", "user", "content", run.question)),
                run.memoryContext, List.of(), List.of()).messages());
        run.modelCalls++;
        JsonNode resp = model.chat(body);
        run.tokensEstimated += estimate(body) + estimate(resp);
        String content = content(resp);
        List<PlanStep> steps = parsePlan(content, run.question);
        run.plan = new ArrayList<>(steps);
        StringBuilder goals = new StringBuilder();
        for (PlanStep s : steps) {
            goals.append(goals.length() == 0 ? "" : " | ").append(s.goal());
        }
        run.event("plan_created", steps.size() + " 步: " + goals);
        run.transition(RunState.ACTING);
        checkpoint(run);
        return true;
    }

    private List<PlanStep> parsePlan(String content, String fallbackGoal) {
        if (content != null && !content.isBlank()) {
            int brace = content.indexOf('{');
            if (brace >= 0) {
                try {
                    JsonNode root = mapper.readTree(content.substring(brace));
                    JsonNode steps = root.path("steps");
                    List<PlanStep> out = new ArrayList<>();
                    for (JsonNode step : steps) {
                        if (out.size() >= 5) {
                            break;
                        }
                        JsonNode toolNode = step.path("tool");
                        String tool = toolNode.isMissingNode() || toolNode.isNull()
                                ? null : toolNode.asText();
                        out.add(PlanStep.of(out.size(), step.path("goal").asText(""), tool));
                    }
                    if (!out.isEmpty()) {
                        return out;
                    }
                } catch (Exception e) {
                    log.warn("[runtime] 计划解析失败，退化为单步: {}", e.getMessage());
                }
            }
        }
        return List.of(PlanStep.of(0, fallbackGoal, null));
    }

    // ---------------------------------------------------------------- 执行

    private boolean acting(AgentRun run, Map<String, RuntimeTool> available) {
        String exhaustedReason = exhausted(run);
        if (exhaustedReason != null) {
            wrapUp(run, exhaustedReason);
            return false;
        }

        List<ToolSpec> specs = tools.specs(available);
        List<Map<String, Object>> definitions = toolDefs(specs);
        Map<String, Object> body = baseBody();
        body.put("messages", messagesForModel(run, definitions, List.of()));
        body.put("tools", definitions);
        body.put("tool_choice", "auto");

        run.modelCalls++;
        JsonNode resp = model.chat(body);
        run.tokensEstimated += estimate(body) + estimate(resp);
        Map<String, Object> message = messageOf(resp);
        List<Map<String, Object>> calls = toolCallsOf(message);

        if (calls.isEmpty()) {
            String answer = text(message.get("content"));
            run.answer = answer;
            run.messages.add(Map.of("role", "assistant", "content", answer));
            run.skipRemainingSteps();
            checkpointTransition(run, RunState.SUCCEEDED, "run_succeeded", preview(answer));
            return false;
        }

        validateCallIds(run, calls);
        // 原样保存 assistant(tool_calls)：这是后续 tool 消息能匹配的前提。
        run.messages.add(message);
        StringBuilder names = new StringBuilder();
        for (Map<String, Object> call : calls) {
            names.append(names.length() == 0 ? "" : ", ").append(callName(call));
        }
        run.event("tool_calls_requested", calls.size() + " 个: " + names);

        // 任何一个调用需要审批 → 整批挂起，避免「批里一半已经产生副作用」。
        boolean needsApproval = false;
        for (Map<String, Object> call : calls) {
            RuntimeTool tool = available.get(callName(call));
            if (tool != null && tools.needsApproval(tool.spec())) {
                needsApproval = true;
                break;
            }
        }
        if (needsApproval) {
            run.pendingApprovals = new ArrayList<>();
            for (Map<String, Object> call : calls) {
                run.pendingApprovals.add(callId(call));
            }
            run.transition(RunState.WAITING_APPROVAL);
            run.event("approval_required", "等待审批: " + run.pendingApprovals);
            checkpoint(run);
            return false;
        }

        executeBatch(run, calls, available);
        checkpoint(run);
        return true;
    }

    private record ToolOutcome(String result, boolean unknown) { }

    private void executeBatch(AgentRun run, List<Map<String, Object>> calls,
                              Map<String, RuntimeTool> available) {
        // 驱动线程先保存全部意图，worker 不修改运行对象，也不吞掉持久化异常。
        for (Map<String, Object> call : calls) {
            prepareIntent(run, call, available);
        }
        List<Future<ToolOutcome>> futures = new ArrayList<>();
        if (settings.parallelTools() && calls.size() > 1) {
            for (Map<String, Object> call : calls) {
                futures.add(workers.submit(() -> invoke(run, call, available)));
            }
            for (int i = 0; i < calls.size(); i++) {
                Map<String, Object> call = calls.get(i);
                acceptOutcome(run, call, await(futures.get(i), run.toolExecutions.get(callId(call))));
            }
        } else {
            for (Map<String, Object> call : calls) {
                acceptOutcome(run, call, invoke(run, call, available));
                if (hasUncertainWrites(run)) {
                    return; // 串行批次尚未执行的写意图也按未知处理，绝不擅自继续。
                }
            }
        }
        if (!hasUncertainWrites(run)) {
            materializeBatch(run);
        }
    }

    private ToolOutcome await(Future<ToolOutcome> future, ToolExecution execution) {
        try {
            return future.get();
        } catch (ExecutionException e) {
            return new ToolOutcome("工具执行失败: " + rootMessage(e.getCause()), execution.sideEffect());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new ToolOutcome("工具执行被中断", execution.sideEffect());
        }
    }

    /** 意图写入成功是调用工具的前置条件；模型不能传入或覆盖上下文里的幂等键。 */
    private void prepareIntent(AgentRun run, Map<String, Object> call,
                               Map<String, RuntimeTool> available) {
        String id = callId(call);
        ToolExecution existing = run.toolExecutions.get(id);
        if (existing != null && existing.completed()) {
            run.pendingResults.put(id, existing.result());
            return;
        }
        RuntimeTool tool = available.get(callName(call));
        boolean sideEffect = tool != null && tools.needsApproval(tool.spec());
        Map<String, Object> args;
        String validationFailure = null;
        try {
            args = callArgs(call);
        } catch (IllegalArgumentException e) {
            args = Map.of();
            validationFailure = "工具执行失败: " + e.getMessage();
        }
        ToolContext context = ToolContext.forCall(run.id, run.kbId, id);
        ToolExecution intent = new ToolExecution(id, callName(call), args,
                context.idempotencyKey(), sideEffect, ToolExecution.INTENT, null);
        if (validationFailure != null) {
            intent = intent.confirmed(validationFailure); // JSON 解析失败，工具尚未被调用。
            run.pendingResults.put(id, validationFailure);
        }
        run.toolExecutions.put(id, intent);
        run.toolCalls++;
        run.event("tool_intent", intent.toolName() + " (" + id + "), key=" + intent.idempotencyKey());
        checkpoint(run);
    }

    /** worker 只进行工具调用；写工具异常可能已产生效果，不能作为确定失败交给模型重试。 */
    private ToolOutcome invoke(AgentRun run, Map<String, Object> call,
                               Map<String, RuntimeTool> available) {
        ToolExecution execution = run.toolExecutions.get(callId(call));
        if (execution.completed()) {
            return new ToolOutcome(execution.result(), false);
        }
        RuntimeTool tool = available.get(execution.toolName());
        if (tool == null) {
            return new ToolOutcome("工具执行失败: 工具未注册: " + execution.toolName(), false);
        }
        try {
            String out = tool.execute(callArgs(call), new ToolContext(run.id, run.kbId, execution.idempotencyKey()));
            return new ToolOutcome(out == null ? "" : out, false);
        } catch (Exception e) {
            log.warn("[runtime] 工具 {} 执行异常: {}", execution.toolName(), e.getMessage());
            return new ToolOutcome("工具执行失败: " + rootMessage(e), execution.sideEffect());
        }
    }

    private void acceptOutcome(AgentRun run, Map<String, Object> call, ToolOutcome outcome) {
        String id = callId(call);
        ToolExecution previous = run.toolExecutions.get(id);
        String oldResult = run.pendingResults.get(id);
        run.toolExecutions.put(id, outcome.unknown() ? previous.unknown() : previous.confirmed(outcome.result()));
        if (outcome.unknown()) {
            run.pendingResults.remove(id);
            run.transition(RunState.NEEDS_RECONCILE);
            run.event("reconcile_required", previous.toolName() + " (" + id + "): " + outcome.result());
        } else {
            run.pendingResults.put(id, outcome.result());
            run.event("tool_result_recorded", previous.toolName() + " (" + id + ")");
        }
        try {
            checkpoint(run);
        } catch (CheckpointFailure e) {
            // 磁盘可能仍只有 INTENT；本进程也不能把未确认落盘的结果当成恢复凭证。
            run.toolExecutions.put(id, previous);
            if (oldResult == null) {
                run.pendingResults.remove(id);
            } else {
                run.pendingResults.put(id, oldResult);
            }
            run.transition(previous.sideEffect() ? RunState.NEEDS_RECONCILE : RunState.INTERRUPTED);
            throw e;
        }
    }

    /** 先核实旧批次，补齐协议后才能进入下一次模型请求；只读工具可重放，写工具只查询。 */
    private boolean restoreBatch(AgentRun run, Map<String, RuntimeTool> available) {
        List<Map<String, Object>> calls = unresolvedCalls(run);
        for (Map<String, Object> call : calls) {
            String id = callId(call);
            ToolExecution execution = run.toolExecutions.get(id);
            if (execution != null && execution.completed()) {
                run.pendingResults.put(id, execution.result());
                run.pendingApprovals.remove(id);
                continue;
            }
            if (run.pendingResults.containsKey(id) || run.pendingApprovals.contains(id)) {
                continue; // 已拒绝结果或尚未批准的调用不能被恢复覆盖。
            }
            RuntimeTool tool = available.get(callName(call));
            if (execution != null && !execution.sideEffect()
                    && tool != null && tools.needsApproval(tool.spec())) {
                // 恢复不继承旧的宽松策略：工具来源或审批配置升级后必须重新授权。
                run.pendingApprovals.add(id);
                run.event("approval_required", execution.toolName() + " (" + id + "): 当前策略要求审批");
                continue;
            }
            boolean write = execution != null ? execution.sideEffect()
                    : tool == null || tools.needsApproval(tool.spec());
            if (write) {
                if (execution == null) {
                    // 兼容旧快照：缺少意图不代表旧进程没有写入，按未知处理。
                    ToolContext ctx = ToolContext.forCall(run.id, run.kbId, id);
                    execution = new ToolExecution(id, callName(call), callArgs(call),
                            ctx.idempotencyKey(), true, ToolExecution.UNKNOWN, null);
                    run.toolExecutions.put(id, execution);
                }
                Optional<String> recovered = Optional.empty();
                if (tool != null) {
                    try {
                        recovered = tool.recoverResult(execution.arguments(),
                                new ToolContext(run.id, run.kbId, execution.idempotencyKey()));
                    } catch (Exception e) {
                        run.event("reconcile_lookup_failed", execution.toolName() + ": " + rootMessage(e));
                    }
                }
                if (recovered.isPresent()) {
                    acceptOutcome(run, call, new ToolOutcome(recovered.get(), false));
                    run.event("tool_result_recovered", execution.toolName() + " (" + id + ")");
                } else {
                    run.toolExecutions.put(id, execution.unknown());
                }
            } else {
                prepareIntent(run, call, available);
                acceptOutcome(run, call, invoke(run, call, available));
            }
        }
        if (hasUncertainWrites(run)) {
            run.transition(RunState.NEEDS_RECONCILE);
            run.event("reconcile_required", "无法确认写调用结果，等待人工核实");
            checkpoint(run);
            return false;
        }
        if (!run.pendingApprovals.isEmpty()) {
            run.transition(RunState.WAITING_APPROVAL);
            checkpoint(run);
            return false;
        }
        materializeBatch(run);
        checkpoint(run);
        return true;
    }

    private static boolean hasUncertainWrites(AgentRun run) {
        return run.toolExecutions.values().stream().anyMatch(e -> e.sideEffect() && !e.completed());
    }

    private void validateCallIds(AgentRun run, List<Map<String, Object>> calls) {
        Set<String> previousIds = new HashSet<>(run.toolExecutions.keySet());
        for (Map<String, Object> message : run.messages) {
            for (Map<String, Object> previous : toolCallsOf(message)) {
                previousIds.add(callId(previous));
            }
        }
        Set<String> ids = new HashSet<>();
        for (Map<String, Object> call : calls) {
            String id = callId(call);
            if (id.isBlank() || !ids.add(id) || previousIds.contains(id)) {
                throw new IllegalArgumentException("工具调用 ID 为空或在运行中重复: " + id);
            }
        }
    }

    /**
     * Query snapshots and SSE cannot observe a terminal transition before its checkpoint commits.
     * Model and tool calls take place outside this monitor so progress queries remain available.
     */
    private void checkpointTransition(AgentRun run, RunState next, String eventType, String detail) {
        synchronized (run) {
            int previousEvents = run.events.size();
            long previousFinishedAt = run.finishedAtMs;
            run.transition(next);
            run.event(eventType, detail);
            try {
                checkpoint(run);
            } catch (CheckpointFailure e) {
                // checkpoint has already changed the state to INTERRUPTED / NEEDS_RECONCILE.
                // A failed acknowledgement is uncertain: do not publish its completion event locally.
                run.events.subList(previousEvents, run.events.size()).clear();
                run.finishedAtMs = previousFinishedAt;
                throw e;
            }
            if (hasCompletedAnswer(run)) {
                try {
                    memory.archive(run.kbId, run.conversationId, run.id, run.messages);
                } catch (RuntimeException e) {
                    // 终态检查点已提交，不能把成功任务改成失败或重放其写工具。
                    // 完整轨迹仍在检查点，下一次启动按 runId 幂等补齐会话归档。
                    log.error("[runtime] 终态会话归档待恢复 runId={}", run.id, e);
                }
            }
        }
    }

    /** 不再用 FAILED 覆盖可能已提交的意图/结果；调用方必须停止驱动并显式核查。 */
    private void checkpoint(AgentRun run) {
        try {
            store.save(run);
        } catch (RuntimeException e) {
            run.error = "检查点保存失败: " + rootMessage(e);
            run.transition(hasUncertainWrites(run) ? RunState.NEEDS_RECONCILE : RunState.INTERRUPTED);
            throw new CheckpointFailure(e);
        }
    }

    private static final class CheckpointFailure extends IllegalStateException {
        CheckpointFailure(Throwable cause) {
            super("检查点保存失败，运行已暂停", cause);
        }
    }

    // ---------------------------------------------------------------- 收尾

    private void wrapUp(AgentRun run, String reason) {
        run.event("budget_exhausted", reason);
        Map<String, Object> body = baseBody();
        try {
            body.put("messages", messagesForModel(run, List.of(), List.of(Map.of(
                    "role", "system", "content", "预算即将耗尽（" + reason
                            + "）。请基于已获得的信息直接给出最终回答，不要再调用工具。"))));
            run.modelCalls++;
            JsonNode resp = model.chat(body);
            run.tokensEstimated += estimate(body) + estimate(resp);
            String answer = content(resp);
            run.answer = answer;
            run.messages.add(Map.of("role", "assistant", "content", answer));
        } catch (Exception e) {
            // 收尾调用也失败：仍然结束为 EXPIRED，但要保留失败原因，不能假装成功。
            run.error = "预算耗尽后的收尾调用失败: " + rootMessage(e);
            log.warn("[runtime] runId={} {}", run.id, run.error);
        }
        run.skipRemainingSteps();
        checkpointTransition(run, RunState.EXPIRED, "run_expired", reason);
    }

    private String exhausted(AgentRun run) {
        if (run.modelCalls >= settings.maxModelCalls()) {
            return "模型调用达上限 " + settings.maxModelCalls();
        }
        if (run.toolCalls >= settings.maxToolCalls()) {
            return "工具调用达上限 " + settings.maxToolCalls();
        }
        if (run.tokensEstimated >= settings.maxTokens()) {
            return "token 估算达上限 " + settings.maxTokens();
        }
        if (run.elapsedMs() >= settings.deadlineMs()) {
            return "总时长超过 " + settings.deadlineMs() + "ms";
        }
        return null;
    }

    // ---------------------------------------------------------------- 消息与协议

    /** 原文与模型投影分离；计划、工具定义、召回记忆都计入单次输入预算。 */
    private List<Map<String, Object>> messagesForModel(AgentRun run,
            List<Map<String, Object>> definitions, List<Map<String, Object>> extraHints) {
        List<Map<String, Object>> hints = new ArrayList<>(extraHints);
        PlanStep step = run.currentStep();
        if (step != null) {
            String hint = "当前计划步骤 " + step.id() + "：" + step.goal()
                    + (step.tool() == null ? "" : "（建议工具: " + step.tool() + "）");
            hints.add(Map.of("role", "system", "content", hint));
        }
        ContextAssembler.Projection projection = contexts.assemble(
                run.messages, run.memoryContext, definitions, hints);
        run.event("context_prepared", "inputEstimate=" + projection.estimatedTokens()
                + ", droppedHistoryTurns=" + projection.droppedHistoryTurns()
                + ", compactedToolBatches=" + projection.compactedToolBatches());
        return projection.messages();
    }

    private static boolean hasCompletedAnswer(AgentRun run) {
        RunState state = run.stateEnum();
        return (state == RunState.SUCCEEDED || state == RunState.EXPIRED) && run.answer != null;
    }

    private List<Map<String, Object>> toolDefs(List<ToolSpec> specs) {
        List<Map<String, Object>> defs = new ArrayList<>();
        for (ToolSpec spec : specs) {
            Map<String, Object> function = new LinkedHashMap<>();
            function.put("name", spec.name());
            function.put("description", spec.description());
            function.put("parameters", spec.parameters());
            Map<String, Object> def = new LinkedHashMap<>();
            def.put("type", "function");
            def.put("function", function);
            defs.add(def);
        }
        return defs;
    }

    private Map<String, Object> baseBody() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", properties.effectiveGateway().model());
        body.put("stream", false);
        body.put("max_tokens", contexts.outputReserveTokens());
        return body;
    }

    private Map<String, Object> toolMessage(Map<String, Object> call, String result) {
        Map<String, Object> msg = new LinkedHashMap<>();
        msg.put("role", "tool");
        msg.put("tool_call_id", callId(call));
        msg.put("content", result == null ? "" : result);
        return msg;
    }

    /** 审批全部完成后，按原调用顺序把整批 tool 消息一次性回填。 */
    private void materializeBatch(AgentRun run) {
        List<Map<String, Object>> calls = unresolvedCalls(run);
        if (calls.stream().anyMatch(call -> !run.pendingResults.containsKey(callId(call)))) {
            throw new IllegalStateException("工具批次结果尚未完整，禁止回填半批消息");
        }
        for (Map<String, Object> call : calls) {
            String result = run.pendingResults.get(callId(call));
            run.messages.add(toolMessage(call, result));
            run.markStepDone(callName(call));
            run.event("tool_result", callName(call) + " -> " + preview(result));
        }
        run.pendingResults.clear();
    }

    /** 最后一条 assistant(tool_calls) 中尚未拿到结果的调用。 */
    private List<Map<String, Object>> unresolvedCalls(AgentRun run) {
        int idx = -1;
        for (int i = run.messages.size() - 1; i >= 0; i--) {
            Map<String, Object> m = run.messages.get(i);
            if ("assistant".equals(m.get("role")) && m.get("tool_calls") != null) {
                idx = i;
                break;
            }
        }
        if (idx < 0) {
            return List.of();
        }
        Set<String> resolved = new HashSet<>();
        for (int i = idx + 1; i < run.messages.size(); i++) {
            Map<String, Object> m = run.messages.get(i);
            if ("tool".equals(m.get("role"))) {
                resolved.add(text(m.get("tool_call_id")));
            }
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> call : toolCallsOf(run.messages.get(idx))) {
            if (!resolved.contains(callId(call))) {
                out.add(call);
            }
        }
        return out;
    }

    private Map<String, Object> requireCall(AgentRun run, String toolCallId) {
        for (Map<String, Object> call : unresolvedCalls(run)) {
            if (callId(call).equals(toolCallId)) {
                return call;
            }
        }
        throw new IllegalArgumentException("找不到待审批的调用: " + toolCallId);
    }

    private Map<String, Object> messageOf(JsonNode resp) {
        JsonNode message = resp.path("choices").path(0).path("message");
        if (message.isMissingNode() || message.isNull() || message.isEmpty()) {
            throw new IllegalStateException("模型响应缺少 choices[0].message");
        }
        return mapper.convertValue(message, new TypeReference<Map<String, Object>>() {
        });
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> toolCallsOf(Map<String, Object> message) {
        Object raw = message.get("tool_calls");
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object item : list) {
            if (item instanceof Map<?, ?> map) {
                out.add((Map<String, Object>) map);
            }
        }
        return out;
    }

    private static String callId(Map<String, Object> call) {
        return text(call.get("id"));
    }

    private static String callName(Map<String, Object> call) {
        Object fn = call.get("function");
        if (fn instanceof Map<?, ?> map) {
            return text(map.get("name"));
        }
        return "";
    }

    private Map<String, Object> callArgs(Map<String, Object> call) {
        Object fn = call.get("function");
        if (fn instanceof Map<?, ?> map) {
            Object raw = map.get("arguments");
            String json = raw == null ? "" : raw.toString().strip();
            if (!json.isEmpty()) {
                try {
                    return mapper.readValue(json, new TypeReference<Map<String, Object>>() {
                    });
                } catch (Exception e) {
                    throw new IllegalArgumentException("工具参数不是合法 JSON: " + e.getMessage());
                }
            }
        }
        return Map.of();
    }

    private String content(JsonNode resp) {
        return resp.path("choices").path(0).path("message").path("content").asText("");
    }

    private long estimate(Object payload) {
        try {
            return Math.max(1, mapper.writeValueAsString(payload).length() / 4L);
        } catch (Exception e) {
            return 1;
        }
    }

    private static String text(Object raw) {
        return raw == null ? "" : raw.toString();
    }

    private static String preview(String value) {
        String t = value == null ? "" : value.strip().replaceAll("\\s+", " ");
        return t.length() <= 100 ? t : t.substring(0, 100) + "…";
    }

    private static String rootMessage(Throwable e) {
        Throwable cur = e;
        while (cur.getCause() != null && cur.getCause() != cur) {
            cur = cur.getCause();
        }
        return cur.getMessage() == null ? cur.getClass().getSimpleName() : cur.getMessage();
    }
}
