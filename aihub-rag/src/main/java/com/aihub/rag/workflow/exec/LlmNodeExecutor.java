package com.aihub.rag.workflow.exec;

import java.util.List;
import java.util.Map;

import com.aihub.rag.chat.GatewayChatClient;
import com.aihub.rag.workflow.NodeExecutor;
import com.aihub.rag.workflow.VariableResolver;
import com.aihub.rag.workflow.WorkflowDsl;

import org.springframework.stereotype.Component;

/**
 * llm 节点：prompt_template 变量解析后经网关调用大模型（阻塞），输出回答文本。
 * 节点级超时/重试依赖网关的熔断与退避——编排层不重复造轮子。
 */
@Component
public class LlmNodeExecutor implements NodeExecutor {

    private final GatewayChatClient gatewayChatClient;

    public LlmNodeExecutor(GatewayChatClient gatewayChatClient) {
        this.gatewayChatClient = gatewayChatClient;
    }

    @Override
    public String type() {
        return "llm";
    }

    @Override
    public String execute(WorkflowDsl.NodeDef node, Map<String, Object> context) {
        String template = String.valueOf(node.config().getOrDefault("prompt_template", ""));
        String prompt = VariableResolver.resolve(template, context);
        Map<String, Object> message = Map.of("role", "user", "content", prompt);
        Map<String, Object> body = Map.of(
                "model", String.valueOf(node.config().getOrDefault("model", "qwen-plus")),
                "stream", false,
                "messages", List.of(message));
        return gatewayChatClient.blocking(body)
                .path("choices").path(0).path("message").path("content").asText("");
    }
}
