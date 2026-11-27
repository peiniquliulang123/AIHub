package com.aihub.rag.workflow;

import java.util.Map;

/**
 * 节点执行器 SPI：每种节点类型一个实现，Spring 注入后由引擎按 type 分派。
 * 约定：实现必须幂等（断点恢复会重新执行未完成节点）。
 */
public interface NodeExecutor {

    String type();

    /** 执行节点，返回输出字符串（写入上下文 {{nodeId}}） */
    String execute(WorkflowDsl.NodeDef node, Map<String, Object> context);
}
