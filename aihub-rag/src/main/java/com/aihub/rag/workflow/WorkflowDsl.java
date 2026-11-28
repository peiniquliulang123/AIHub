package com.aihub.rag.workflow;

import java.util.List;
import java.util.Map;
import com.fasterxml.jackson.annotation.JsonProperty;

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

    public record NodeDef(String id, String type, Map<String, Object> config, RetryDef retry) {
        public NodeDef {
            config = config == null ? Map.of() : java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(config));
        }

        public NodeDef(String id, String type, Map<String, Object> config) {
            this(id, type, config, null);
        }

        public int maxAttempts() {
            return retry == null || retry.maxAttempts() == null ? 1 : retry.maxAttempts();
        }

        public long timeoutMs() {
            return retry == null || retry.timeoutMs() == null ? 120_000 : retry.timeoutMs();
        }
    }

    /** 超时包含节点队列等待；仅当前只读/幂等节点支持重试，不承诺外部副作用恰好一次。 */
    public record RetryDef(@JsonProperty("max_attempts") Integer maxAttempts,
                           @JsonProperty("timeout_ms") Long timeoutMs) { }

    public record EdgeDef(String from, String to) {
    }
}
