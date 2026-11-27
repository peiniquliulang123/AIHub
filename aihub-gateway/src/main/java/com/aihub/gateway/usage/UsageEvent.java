package com.aihub.gateway.usage;

import java.time.Instant;

/**
 * 一次模型调用的用量事件。
 *
 * @param model        模型名
 * @param provider     实际服务的供应商 id（降级后可能与主路由不同）
 * @param status       上游 HTTP 状态码
 * @param firstTokenMs 首个 SSE 事件延迟（流式）；非流式为 null
 * @param totalMs      端到端总耗时
 * @param inputTokens  输入 token（上游未返回时为 null）
 * @param outputTokens 输出 token（上游未返回时为 null）
 */
public record UsageEvent(
        Instant ts,
        String model,
        String provider,
        int status,
        Long firstTokenMs,
        Long totalMs,
        Integer inputTokens,
        Integer outputTokens) {
}
