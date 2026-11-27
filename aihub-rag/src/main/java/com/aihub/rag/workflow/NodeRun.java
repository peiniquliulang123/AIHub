package com.aihub.rag.workflow;

/** 节点运行记录（断点恢复的依据：SUCCEEDED 节点恢复时跳过） */
public class NodeRun {

    private final String nodeId;
    private final String type;
    private NodeRunStatus status = NodeRunStatus.PENDING;
    private int attempt = 0;
    private String output;
    private String error;

    public NodeRun(String nodeId, String type) {
        this.nodeId = nodeId;
        this.type = type;
    }

    public String nodeId() {
        return nodeId;
    }

    public String type() {
        return type;
    }

    public NodeRunStatus status() {
        return status;
    }

    public void status(NodeRunStatus status) {
        this.status = status;
    }

    public int attempt() {
        return attempt;
    }

    public void incAttempt() {
        this.attempt++;
    }

    public String output() {
        return output;
    }

    public void output(String output) {
        this.output = output;
    }

    public String error() {
        return error;
    }

    public void error(String error) {
        this.error = error;
    }
}
