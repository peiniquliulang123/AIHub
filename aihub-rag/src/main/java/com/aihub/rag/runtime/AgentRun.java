package com.aihub.rag.runtime;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.ConcurrentHashMap;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.aihub.rag.memory.ConversationMemory;

/**
 * 一次 Agent 运行的完整状态（检查点的载体）。
 *
 * <p>设计要点：
 * <ul>
 *   <li><b>可序列化</b>：字段只用基本类型、字符串、集合、记录，时间统一用 epoch 毫秒，
 *       避免持久化层依赖 ObjectMapper 的 JavaTime 模块配置。</li>
 *   <li><b>字段公开</b>：这是随快照落盘的聚合根，刻意不做 getter/setter 样板；
 *       业务约束（状态转换、预算、审批）由 {@link AgentRuntime} 集中校验，不散落在 setter 里。</li>
 *   <li><b>协议完整</b>：向模型提交前必须有完整调用/结果配对；
 *       待审批和待核实时可保留未完成批次，但不回填半批 tool 消息。</li>
 * </ul>
 */
public class AgentRun {

    public String id;
    public String kbId;
    public String question;
    public String conversationId;

    /** 提交任务时固定的会话投影；恢复不会把后来完成的其他任务重复塞入本轮。 */
    public ConversationMemory.Context memoryContext = ConversationMemory.Context.empty();

    /** {@link RunState} 名称；查询通过 stateEnum / RunView 在检查点提交边界后观察终态。 */
    public volatile String state = RunState.QUEUED.name();

    /** 本任务的完整原始轨迹；实际请求由 ContextAssembler 创建有预算的副本。 */
    public List<Map<String, Object>> messages = new ArrayList<>();

    /** 规划结果；null 表示尚未规划。 */
    public List<PlanStep> plan;

    /** 等待人工审批的 tool_call id（同一批一起挂起，避免半批副作用）。 */
    public List<String> pendingApprovals = new ArrayList<>();

    /** 已批准并执行、但尚未按原序回填的批内结果：toolCallId -> 结果文本。 */
    public Map<String, String> pendingResults = new LinkedHashMap<>();

    /** 按调用 ID 保留执行意图与已确认结果；不能用模型最终答案代替外部写入凭证。 */
    public Map<String, ToolExecution> toolExecutions = new ConcurrentHashMap<>();

    public int modelCalls;
    public int toolCalls;

    /** 粗估 token 消耗（按字符数 / 4 估算，仅用于预算拦截，不是账单口径）。 */
    public long tokensEstimated;

    public volatile String answer;
    public volatile String error;

    public long startedAtMs;
    public long updatedAtMs;
    public long finishedAtMs;

    public List<RunEvent> events = new ArrayList<>();

    /** 驱动互斥锁：同一 run 同时只允许一个线程推进状态。不落盘（反序列化时由字段初始化重建）。 */
    @JsonIgnore
    public transient ReentrantLock lock = new ReentrantLock();

    /** 取消请求标记：驱动线程在步骤边界检查，避免长时间持锁无法响应取消。不落盘。 */
    @JsonIgnore
    public transient volatile boolean cancelRequested;

    public AgentRun() {
    }

    public synchronized RunState stateEnum() {
        return RunState.parse(state);
    }

    public synchronized void transition(RunState next) {
        this.state = next.name();
        this.updatedAtMs = System.currentTimeMillis();
        if (next.terminal()) {
            this.finishedAtMs = this.updatedAtMs;
        }
    }

    public synchronized void event(String type, String detail) {
        long now = System.currentTimeMillis();
        events.add(new RunEvent(events.size() + 1L, now, type, detail));
        updatedAtMs = now;
    }

    /** 事件重放：只返回序号大于游标的事件，供 SSE 断线续读。 */
    public synchronized List<RunEvent> eventsAfter(long seq) {
        List<RunEvent> out = new ArrayList<>();
        for (RunEvent event : events) {
            if (event.seq() > seq) {
                out.add(event);
            }
        }
        return out;
    }

    /** 当前待执行步骤下标；全部完成返回 -1。 */
    public int currentStepIndex() {
        if (plan == null) {
            return -1;
        }
        for (int i = 0; i < plan.size(); i++) {
            if (plan.get(i).pending()) {
                return i;
            }
        }
        return -1;
    }

    public PlanStep currentStep() {
        int idx = currentStepIndex();
        return idx < 0 ? null : plan.get(idx);
    }

    /** 标记某步骤完成（按工具名匹配最近的待执行步骤）。 */
    public void markStepDone(String toolName) {
        if (plan == null) {
            return;
        }
        for (int i = 0; i < plan.size(); i++) {
            PlanStep step = plan.get(i);
            if (step.pending() && (step.tool() == null || step.tool().equals(toolName))) {
                plan.set(i, step.done());
                return;
            }
        }
    }

    /** 剩余未执行步骤全部标为跳过（模型提前给出答案时）。 */
    public void skipRemainingSteps() {
        if (plan == null) {
            return;
        }
        for (int i = 0; i < plan.size(); i++) {
            if (plan.get(i).pending()) {
                plan.set(i, plan.get(i).skipped());
            }
        }
    }

    public long elapsedMs() {
        long end = finishedAtMs > 0 ? finishedAtMs : System.currentTimeMillis();
        return Math.max(0, end - startedAtMs);
    }
}
