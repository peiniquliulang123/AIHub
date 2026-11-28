package com.aihub.rag.runtime.tools;

import java.util.Map;

import com.aihub.rag.chat.RagChatService;
import com.aihub.rag.runtime.RuntimeTool;
import com.aihub.rag.runtime.ToolContext;
import com.aihub.rag.runtime.ToolSpec;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.springframework.stereotype.Component;

/**
 * 知识库检索工具（只读）。
 *
 * <p>运行时的内置兜底实现：外部 MCP Server 也提供同名 {@code kb_search} 时，
 * {@code ToolRegistry} 会优先采用 MCP 版本，本类不生效 —— 这样「工具来自协议」这条线
 * 在生产配置下是真实的，而单测/离线环境仍能跑通。
 *
 * <p>安全边界：只允许检索当前运行绑定的知识库，模型传入其他 kbId 会被直接拒绝。
 */
@Component
public class KbSearchTool implements RuntimeTool {

    private final RagChatService ragChatService;

    public KbSearchTool(RagChatService ragChatService) {
        this.ragChatService = ragChatService;
    }

    @Override
    public ToolSpec spec() {
        ObjectNode params = JsonNodeFactory.instance.objectNode();
        params.put("type", "object");
        ObjectNode props = params.putObject("properties");
        props.putObject("query").put("type", "string").put("description", "检索问题或关键词");
        props.putObject("topN").put("type", "integer").put("description", "返回片段数，默认 3");
        params.putArray("required").add("query");
        return new ToolSpec("kb_search", "在企业知识库中检索最相关的资料片段（含小节路径与编号）",
                params, false);
    }

    @Override
    public String execute(Map<String, Object> args, ToolContext ctx) {
        Object query = args.get("query");
        if (query == null || query.toString().isBlank()) {
            throw new IllegalArgumentException("query 不能为空");
        }
        Object requestedKb = args.get("kbId");
        if (requestedKb != null && !requestedKb.toString().isBlank()
                && !requestedKb.toString().equals(ctx.kbId())) {
            throw new IllegalArgumentException("工具只能访问当前运行的知识库");
        }
        int topN = 3;
        Object rawTopN = args.get("topN");
        if (rawTopN instanceof Number n) {
            topN = Math.max(1, Math.min(20, n.intValue()));
        }
        return ragChatService.searchSnippets(ctx.kbId(), query.toString(), topN);
    }
}
