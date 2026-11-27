package com.aihub.rag.workflow.exec;

import java.util.Map;

import com.aihub.rag.chat.RagChatService;
import com.aihub.rag.workflow.NodeExecutor;
import com.aihub.rag.workflow.VariableResolver;
import com.aihub.rag.workflow.WorkflowDsl;

import org.springframework.stereotype.Component;

/**
 * knowledge_retrieval 节点：调用 RAG 检索（完整链路：双路召回+RRF+精排），输出带编号的资料文本。
 * config: { kb_id, query 或 query_ref（{{nodeId}} 引用）, top_n }
 */
@Component
public class RetrievalNodeExecutor implements NodeExecutor {

    private final RagChatService ragChatService;

    public RetrievalNodeExecutor(RagChatService ragChatService) {
        this.ragChatService = ragChatService;
    }

    @Override
    public String type() {
        return "knowledge_retrieval";
    }

    @Override
    public String execute(WorkflowDsl.NodeDef node, Map<String, Object> context) {
        String kbId = String.valueOf(node.config().getOrDefault("kb_id", ""));
        String query = String.valueOf(node.config().getOrDefault("query", ""));
        Object queryRef = node.config().get("query_ref");
        if (query.isBlank() && queryRef != null) {
            String ref = String.valueOf(queryRef);
            String nodeId = VariableResolver.singleRef(ref);
            Object value = nodeId != null ? context.get(nodeId) : null;
            query = value == null ? VariableResolver.resolve(ref, context) : value.toString();
        } else if (!query.isBlank()) {
            query = VariableResolver.resolve(query, context); // 支持 query 内嵌变量
        }
        int topN = node.config().get("top_n") instanceof Number num ? num.intValue() : 3;
        if (kbId.isBlank() || query.isBlank()) {
            throw new IllegalArgumentException("knowledge_retrieval 节点缺少 kb_id 或 query");
        }
        return ragChatService.searchSnippets(kbId, query, topN);
    }
}
