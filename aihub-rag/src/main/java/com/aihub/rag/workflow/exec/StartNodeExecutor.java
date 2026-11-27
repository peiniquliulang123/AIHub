package com.aihub.rag.workflow.exec;

import java.util.Map;

import com.aihub.rag.workflow.NodeExecutor;
import com.aihub.rag.workflow.WorkflowDsl;

import org.springframework.stereotype.Component;

/**
 * start 节点：输出入参。约定 inputs 含 query 时直接输出 query（供下游 {{start.output}} 引用），
 * 否则输出完整入参 JSON。
 */
@Component
public class StartNodeExecutor implements NodeExecutor {

    @Override
    public String type() {
        return "start";
    }

    @Override
    public String execute(WorkflowDsl.NodeDef node, Map<String, Object> context) {
        Object query = context.get("__input_query");
        return query != null ? query.toString() : String.valueOf(context.getOrDefault("__inputs_json", "{}"));
    }
}
