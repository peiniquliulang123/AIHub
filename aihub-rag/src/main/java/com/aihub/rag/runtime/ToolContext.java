package com.aihub.rag.runtime;

/**
 * 工具执行上下文：只暴露当前运行的身份与知识库范围。
 *
 * <p>刻意不传整个 {@link AgentRun}，避免工具直接改写运行状态或消息轨迹 ——
 * 状态提交只能发生在 {@link AgentRuntime} 里。
 */
public record ToolContext(String runId, String kbId) {
}
