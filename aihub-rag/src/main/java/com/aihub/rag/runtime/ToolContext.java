package com.aihub.rag.runtime;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * 工具执行上下文：只暴露当前运行的身份与知识库范围。
 *
 * <p>刻意不传整个 {@link AgentRun}，避免工具直接改写运行状态或消息轨迹 ——
 * 状态提交只能发生在 {@link AgentRuntime} 里。
 */
public record ToolContext(String runId, String kbId, String idempotencyKey) {

    /** 兼容只读工具的直接调用；正式运行的键只能由执行器生成，不能采用模型参数。 */
    public ToolContext(String runId, String kbId) {
        this(runId, kbId, null);
    }

    public static ToolContext forCall(String runId, String kbId, String toolCallId) {
        if (runId == null || runId.isBlank() || toolCallId == null || toolCallId.isBlank()) {
            throw new IllegalArgumentException("生成幂等键需要 runId 和 toolCallId");
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest((runId + "\0" + toolCallId).getBytes(StandardCharsets.UTF_8));
            return new ToolContext(runId, kbId, HexFormat.of().formatHex(digest));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JDK 不支持 SHA-256", e);
        }
    }
}
