package com.aihub.rag.runtime;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 随运行快照持久化的调用意图与核实结果。INTENT 先于副作用提交，RESULT 才允许进入模型上下文。
 * 该记录沿用文件快照的进程崩溃边界，不提供独立 WAL、断电持久性或外部 exactly-once。
 */
public record ToolExecution(String toolCallId, String toolName, Map<String, Object> arguments,
                            String idempotencyKey, boolean sideEffect, String status, String result) {

    public static final String INTENT = "INTENT";
    public static final String UNKNOWN = "UNKNOWN";
    public static final String RESULT = "RESULT";

    public ToolExecution {
        arguments = arguments == null ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(arguments));
    }

    public boolean completed() {
        return RESULT.equals(status);
    }

    public ToolExecution confirmed(String value) {
        return new ToolExecution(toolCallId, toolName, arguments, idempotencyKey,
                sideEffect, RESULT, value == null ? "" : value);
    }

    public ToolExecution unknown() {
        return new ToolExecution(toolCallId, toolName, arguments, idempotencyKey,
                sideEffect, UNKNOWN, null);
    }
}
