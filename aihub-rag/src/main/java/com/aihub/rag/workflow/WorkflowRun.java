package com.aihub.rag.workflow;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 工作流运行实例（可变，引擎单线程驱动；断点恢复 = 保留 SUCCEEDED 输出重算其余）。
 */
public class WorkflowRun {

    public static final String RUNNING = "RUNNING";
    public static final String SUCCEEDED = "SUCCEEDED";
    public static final String FAILED = "FAILED";

    private final String id;
    private final WorkflowDsl dsl;
    private final Map<String, Object> inputs;
    private String status = WorkflowRun.RUNNING;
    private String error;
    private final Map<String, NodeRun> nodeRuns = new LinkedHashMap<>();
    private final Map<String, Object> context = new LinkedHashMap<>();
    private final Instant startedAt = Instant.now();
    private Instant finishedAt;

    public WorkflowRun(String id, WorkflowDsl dsl, Map<String, Object> inputs) {
        this.id = id;
        this.dsl = dsl;
        this.inputs = inputs;
    }

    public String id() {
        return id;
    }

    public WorkflowDsl dsl() {
        return dsl;
    }

    public Map<String, Object> inputs() {
        return inputs;
    }

    public String status() {
        return status;
    }

    public void status(String status) {
        this.status = status;
    }

    public String error() {
        return error;
    }

    public void error(String error) {
        this.error = error;
    }

    public Map<String, NodeRun> nodeRuns() {
        return nodeRuns;
    }

    public NodeRun nodeRun(String nodeId, String type) {
        return nodeRuns.computeIfAbsent(nodeId, k -> new NodeRun(nodeId, type));
    }

    public Map<String, Object> context() {
        return context;
    }

    public Instant startedAt() {
        return startedAt;
    }

    public Instant finishedAt() {
        return finishedAt;
    }

    public void finishedAt(Instant finishedAt) {
        this.finishedAt = finishedAt;
    }
}
