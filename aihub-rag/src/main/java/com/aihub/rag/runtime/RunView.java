package com.aihub.rag.runtime;

import java.util.ArrayList;
import java.util.List;

/**
 * 运行快照（API 边界）。
 *
 * <p>刻意不直接返回 {@link AgentRun}：消息轨迹可能包含大量工具输出与 system 提示，
 * 既无必要也容易泄露内部提示词。对外暴露状态、计划、预算及人工核实必需的调用参数。
 */
public record RunView(
        String id,
        String kbId,
        String conversationId,
        String question,
        String state,
        List<PlanStep> plan,
        String currentStep,
        List<String> pendingApprovals,
        List<ToolExecution> uncertainCalls,
        String answer,
        String error,
        int modelCalls,
        int toolCalls,
        long tokensEstimated,
        long elapsedMs,
        int messagesCount,
        long startedAtMs,
        long finishedAtMs,
        BudgetView budget) {

    /** 预算上限，方便前端直接画进度条。 */
    public record BudgetView(int maxModelCalls, int maxToolCalls, long maxTokens, long deadlineMs) {
    }

    public static RunView of(AgentRun run, RuntimeSettings settings) {
        // Terminal transitions hold this monitor through their SQL commit, not through model calls.
        synchronized (run) {
            PlanStep current = run.currentStep();
            return new RunView(
                    run.id,
                    run.kbId,
                    run.conversationId,
                    run.question,
                    run.state,
                    run.plan == null ? List.of() : new ArrayList<>(run.plan),
                    current == null ? null : current.id() + " " + current.goal(),
                    new ArrayList<>(run.pendingApprovals),
                    run.toolExecutions.values().stream()
                            .filter(e -> e.sideEffect() && !e.completed()).toList(),
                    run.answer,
                    run.error,
                    run.modelCalls,
                    run.toolCalls,
                    run.tokensEstimated,
                    run.elapsedMs(),
                    run.messages.size(),
                    run.startedAtMs,
                    run.finishedAtMs,
                    new BudgetView(settings.maxModelCalls(), settings.maxToolCalls(),
                            settings.maxTokens(), settings.deadlineMs()));
        }
    }
}
