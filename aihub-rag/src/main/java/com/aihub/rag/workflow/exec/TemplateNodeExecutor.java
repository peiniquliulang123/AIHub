package com.aihub.rag.workflow.exec;

import java.util.Map;

import com.aihub.rag.workflow.NodeExecutor;
import com.aihub.rag.workflow.VariableResolver;
import com.aihub.rag.workflow.WorkflowDsl;

import org.springframework.stereotype.Component;

/**
 * template 节点：把 {{nodeId}} / {{nodeId.output}} 引用替换为上下文值后原样输出（纯字符串变换，测试友好）。
 */
@Component
public class TemplateNodeExecutor implements NodeExecutor {

    @Override
    public String type() {
        return "template";
    }

    @Override
    public String execute(WorkflowDsl.NodeDef node, Map<String, Object> context) {
        String template = String.valueOf(node.config().getOrDefault("template", ""));
        return VariableResolver.resolve(template, context);
    }
}
