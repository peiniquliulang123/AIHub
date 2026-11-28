package com.aihub.rag.workflow.exec;

import java.util.Map;

import com.aihub.rag.workflow.NodeExecutor;
import com.aihub.rag.workflow.WorkflowDsl;

import org.springframework.stereotype.Component;
import org.springframework.context.annotation.Profile;

/**
 * fail 节点：恒抛异常（fail_once=true 时仅首次失败、恢复重跑放行——用于断点恢复测试）。
 */
@Component
@Profile("test")
public class FailNodeExecutor implements NodeExecutor {

    @Override
    public String type() {
        return "fail";
    }

    @Override
    public String execute(WorkflowDsl.NodeDef node, Map<String, Object> context) {
        Object failOnce = node.config().get("fail_once");
        boolean once = Boolean.TRUE.equals(failOnce) || "true".equals(String.valueOf(failOnce));
        String marker = "__failed_once_" + node.id();
        if (once && "1".equals(context.get(marker))) {
            return "fail 节点恢复重跑放行（模拟瞬时故障恢复）";
        }
        if (once) {
            context.put(marker, "1");
        }
        throw new IllegalStateException("fail 节点按配置抛出异常（模拟瞬时故障）");
    }
}
