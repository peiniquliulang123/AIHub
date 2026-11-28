package com.aihub.rag.runtime;

/**
 * 计划中的一步。
 *
 * <p>status: {@code PENDING} / {@code DONE} / {@code SKIPPED}。
 *
 * <p>计划不是强制执行的图 —— 工具仍由模型逐轮选择。计划的作用有三个：
 * 让用户看到任务结构、给模型每轮注入「当前步骤」提示、以及在执行中标记进度。
 * 把计划当成 DAG 去调度是另一种设计（见 workflow 包），两者不要混为一谈。
 */
public record PlanStep(String id, String goal, String tool, String status) {

    public static final String PENDING = "PENDING";
    public static final String DONE = "DONE";
    public static final String SKIPPED = "SKIPPED";

    public static PlanStep of(int index, String goal, String tool) {
        String cleanGoal = goal == null || goal.isBlank() ? "完成用户请求" : goal.strip();
        String cleanTool = tool == null || tool.isBlank() ? null : tool.strip();
        return new PlanStep("s" + (index + 1), cleanGoal, cleanTool, PENDING);
    }

    public PlanStep done() {
        return new PlanStep(id, goal, tool, DONE);
    }

    public PlanStep skipped() {
        return new PlanStep(id, goal, tool, SKIPPED);
    }

    public boolean pending() {
        return PENDING.equals(status);
    }
}
