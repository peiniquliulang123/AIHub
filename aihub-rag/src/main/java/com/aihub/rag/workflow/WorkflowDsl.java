package com.aihub.rag.workflow;

import java.util.List;
import java.util.Map;

/**
 * 工作流 DSL 模型（对应 docs/design/总体设计.md 第 5 节）。
 *
 * <pre>
 * { "version": "1.0",
 *   "nodes": [ {"id":"start","type":"start"},
 *              {"id":"retrieve","type":"knowledge_retrieval","config":{"kb_id":"...","query":"{{start.output}}","top_n":3}},
 *              {"id":"llm","type":"llm","config":{"prompt_template":"基于 {{retrieve.output}} 回答"}},
 *              {"id":"cond","type":"condition","config":{"left":"{{llm.output}}","op":"contains","right":"告警","trueTarget":"t","falseTarget":"f"}} ],
 *   "edges": [ {"from":"start","to":"retrieve"}, {"from":"retrieve","to":"llm"}, {"from":"llm","to":"cond"} ] }
 * </pre>
 *
 * <p>节点类型：start / template / llm / knowledge_retrieval / condition / fail（测试用：恒失败，验证断点恢复）。
 * 变量引用语法 {{nodeId}}，值为该节点输出字符串。
 */
public record WorkflowDsl(String version, List<NodeDef> nodes, List<EdgeDef> edges) {

    public record NodeDef(String id, String type, Map<String, Object> config) {
    }

    public record EdgeDef(String from, String to) {
    }
}
