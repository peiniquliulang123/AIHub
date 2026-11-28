package com.aihub.rag.runtime;

import java.util.LinkedHashSet;
import java.util.Set;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 运行时预算与策略配置。
 *
 * <p>四个维度分别拦住四类失控：
 * <ul>
 *   <li>{@code maxModelCalls}：模型来回次数，防「反复思考」</li>
 *   <li>{@code maxToolCalls}：工具执行总数，防「反复调工具」（一轮多个调用会一次吃掉多个额度）</li>
 *   <li>{@code maxTokens}：粗估上下文消耗，防「工具结果越来越大」</li>
 *   <li>{@code deadlineMs}：墙钟总时长，防「单步很慢但步数不多」</li>
 * </ul>
 *
 * <p>预算耗尽不是异常，而是受控结束：去掉 tools 再问一次，保存一个「预算耗尽」的答案，
 * 状态记为 EXPIRED —— 与 FAILED 区分开，因为任务并非出错，只是被预算截断。
 *
 * <p><b>有界超出</b>：预算在每轮开始前检查，因此实际消耗可能略超上限 ——
 * 收尾调用会额外消耗 1 次模型调用，一批并行工具可能一次性超出批次大小。
 * 这是刻意的取舍：宁可多花一次调用拿到收尾答案，也不要让运行停在没有答案的中间态。
 */
@Component
public class RuntimeSettings {

    private final int maxModelCalls;
    private final int maxToolCalls;
    private final long maxTokens;
    private final long deadlineMs;
    private final boolean parallelTools;
    private final Set<String> approvalTools;

    public RuntimeSettings(
            @Value("${aihub.runtime.max-model-calls:8}") int maxModelCalls,
            @Value("${aihub.runtime.max-tool-calls:8}") int maxToolCalls,
            @Value("${aihub.runtime.max-tokens:16000}") long maxTokens,
            @Value("${aihub.runtime.deadline-ms:120000}") long deadlineMs,
            @Value("${aihub.runtime.parallel-tools:true}") boolean parallelTools,
            @Value("${aihub.runtime.approval-tools:create_ticket}") String approvalTools) {
        this.maxModelCalls = maxModelCalls;
        this.maxToolCalls = maxToolCalls;
        this.maxTokens = maxTokens;
        this.deadlineMs = deadlineMs;
        this.parallelTools = parallelTools;
        this.approvalTools = new LinkedHashSet<>(parseNames(approvalTools));
    }

    private static Set<String> parseNames(String raw) {
        Set<String> out = new LinkedHashSet<>();
        if (raw == null) {
            return out;
        }
        for (String part : raw.split(",")) {
            String name = part.strip();
            if (!name.isEmpty()) {
                out.add(name);
            }
        }
        return out;
    }

    /** 测试与本地演示用的显式构造。 */
    public static RuntimeSettings of(int maxModelCalls, int maxToolCalls, long maxTokens,
                                     long deadlineMs, boolean parallelTools, String approvalTools) {
        return new RuntimeSettings(maxModelCalls, maxToolCalls, maxTokens, deadlineMs,
                parallelTools, approvalTools);
    }

    public int maxModelCalls() {
        return maxModelCalls;
    }

    public int maxToolCalls() {
        return maxToolCalls;
    }

    public long maxTokens() {
        return maxTokens;
    }

    public long deadlineMs() {
        return deadlineMs;
    }

    public boolean parallelTools() {
        return parallelTools;
    }

    public Set<String> approvalTools() {
        return approvalTools;
    }
}
