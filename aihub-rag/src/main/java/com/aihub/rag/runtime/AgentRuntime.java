package com.aihub.rag.runtime;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import com.aihub.rag.config.RagProperties;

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
                        RuntimeSettings settings, RagProperties properties, ObjectMapper mapper) {
        this.store = store;
        this.model = model;
        this.tools = tools;
        this.settings = settings;
        this.properties = properties;
        this.mapper = mapper;
    }

    // ---------------------------------------------------------------- 生命周期

    /**
     * 启动恢复：上一次进程死在半路的运行（QUEUED/PLANNING/ACTING）不会被静默重跑，
     * 而是标记为 INTERRUPTED 并留事件，由调用方决定是否 {@code resume}。
     * 不自动续跑的理由：节点可能有副作用，重启即重放会重复产生业务效果。
     */
    @PostConstruct
    public void recoverOnBoot() {
        recover();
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
                run.transition(RunState.INTERRUPTED);
                run.event("run_interrupted",
                        "进程重启：从 " + previous + " 中断，等待 resume 继续");
                store.save(run);
                log.warn("[runtime] 运行 {} 被标记为 INTERRUPTED（原状态 {}）", run.id, previous);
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
        AgentRun run = store.create(kbId, question, conversationId);
        run.messages.add(Map.of("role", "system", "content", BASE_SYSTEM + "\n当前知识库 ID：" + kbId));
        run.messages.add(Map.of("role", "user", "content", question));
        run.event("run_created", "kbId=" + kbId);
        store.save(run);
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
                try {
                    result = invoke(run, call, tools.resolve());
                } catch (Exception e) {
                    result = "工具执行失败: " + rootMessage(e);
                }
                run.toolCalls++;
                run.event("tool_approved", name + " (" + toolCallId + ")");
            }
            run.pendingResults.put(toolCallId, result);
            run.pendingApprovals.remove(toolCallId);
            if (run.pendingApprovals.isEmpty()) {
                materializeBatch(run);
                run.transition(RunState.ACTING);
                run.event("approval_completed", "批次已全部处理，继续执行");
                store.save(run);
                submitDrive(run);
            } else {
                store.save(run);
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
                run.transition(RunState.CANCELLED);
                run.event("run_cancelled", "用户取消");
                store.save(run);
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
            store.save(run);
        } finally {
            run.lock.unlock();
        }
        submitDrive(run);
        return run;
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
                    run.transition(RunState.CANCELLED);
                    run.event("run_cancelled", "用户取消");
                    store.save(run);
                    return;
                }
                if (!step(run, available)) {
                    return;
                }
            }
        } catch (Exception e) {
            log.error("[runtime] 运行异常 runId={}", run.id, e);
            try {
                run.error = rootMessage(e);
                run.transition(RunState.FAILED);
                run.event("run_failed", run.error);
                store.save(run);
            } catch (Exception saveError) {
                log.error("[runtime] 失败状态落盘也失败 runId={}", run.id, saveError);
            }
        } finally {
            run.lock.unlock();
        }
    }

    /** 推进一步；返回 true 表示还可以继续。 */
    private boolean step(AgentRun run, Map<String, RuntimeTool> available) {
        RunState state = run.stateEnum();
        if (state.terminal() || state == RunState.WAITING_APPROVAL || state == RunState.INTERRUPTED) {
            return false;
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
        body.put("messages", List.of(
                Map.of("role", "system", "content", PLANNER_PROMPT),
                Map.of("role", "user", "content", run.question)));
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
        store.save(run);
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
        Map<String, Object> body = baseBody();
        body.put("messages", messagesForModel(run));
        body.put("tools", toolDefs(specs));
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
            run.transition(RunState.SUCCEEDED);
            run.event("run_succeeded", preview(answer));
            store.save(run);
            return false;
        }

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
            store.save(run);
            return false;
        }

        executeBatch(run, calls, available);
        store.save(run);
        return true;
    }

    private void executeBatch(AgentRun run, List<Map<String, Object>> calls,
                              Map<String, RuntimeTool> available) {
        int n = calls.size();
        String[] results = new String[n];
        if (settings.parallelTools() && n > 1) {
            List<Future<String>> futures = new ArrayList<>(n);
            for (Map<String, Object> call : calls) {
                futures.add(workers.submit(() -> invoke(run, call, available)));
            }
            for (int i = 0; i < n; i++) {
                results[i] = await(futures.get(i));
            }
        } else {
            for (int i = 0; i < n; i++) {
                results[i] = invoke(run, calls.get(i), available);
            }
        }
        // 严格按模型给出的调用顺序回填，保证协议配对与可重放
        for (int i = 0; i < n; i++) {
            run.messages.add(toolMessage(calls.get(i), results[i]));
            run.markStepDone(callName(calls.get(i)));
            run.event("tool_result", callName(calls.get(i)) + " -> " + preview(results[i]));
        }
        run.toolCalls += n;
    }

    private String await(Future<String> future) {
        try {
            return future.get();
        } catch (ExecutionException e) {
            return "工具执行失败: " + rootMessage(e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "工具执行被中断";
        }
    }

    /** 执行单个调用；失败转成文本结果，交给模型自纠错，而不是让整次运行失败。 */
    private String invoke(AgentRun run, Map<String, Object> call,
                          Map<String, RuntimeTool> available) {
        String name = callName(call);
        RuntimeTool tool = available.get(name);
        if (tool == null) {
            return "工具执行失败: 工具未注册: " + name;
        }
        try {
            Map<String, Object> args = callArgs(call);
            String out = tool.execute(args, new ToolContext(run.id, run.kbId));
            return out == null ? "" : out;
        } catch (Exception e) {
            log.warn("[runtime] 工具 {} 执行失败: {}", name, e.getMessage());
            return "工具执行失败: " + rootMessage(e);
        }
    }

    // ---------------------------------------------------------------- 收尾

    private void wrapUp(AgentRun run, String reason) {
        run.event("budget_exhausted", reason);
        List<Map<String, Object>> messages = new ArrayList<>(messagesForModel(run));
        messages.add(Map.of("role", "system", "content",
                "预算即将耗尽（" + reason + "）。请基于已获得的信息直接给出最终回答，不要再调用工具。"));
        Map<String, Object> body = baseBody();
        body.put("messages", messages);
        try {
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
        run.transition(RunState.EXPIRED);
        run.event("run_expired", reason);
        store.save(run);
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

    /** 请求用消息：会话首条 system 之后，临时插入「当前步骤」提示；该提示不落库。 */
    private List<Map<String, Object>> messagesForModel(AgentRun run) {
        List<Map<String, Object>> out = new ArrayList<>(run.messages);
        PlanStep step = run.currentStep();
        if (step != null) {
            String hint = "当前计划步骤 " + step.id() + "：" + step.goal()
                    + (step.tool() == null ? "" : "（建议工具: " + step.tool() + "）");
            out.add(0, Map.of("role", "system", "content", hint));
        }
        return out;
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
        for (Map<String, Object> call : unresolvedCalls(run)) {
            String result = run.pendingResults.get(callId(call));
            if (result == null) {
                continue;
            }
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
