package com.aihub.rag.workflow;

/** 节点运行记录（断点恢复的依据：SUCCEEDED 节点恢复时跳过） */
public class NodeRun {

    private final String nodeId;
    private final String type;
    private volatile NodeRunStatus status = NodeRunStatus.PENDING;
    private volatile int attempt = 0;
    private volatile String output;
    private volatile String error;

    public NodeRun(String nodeId, String type) {
        this.nodeId = nodeId;
        this.type = type;
    }

    public record Snapshot(String nodeId, String type, NodeRunStatus status, int attempt,
                           String output, String error) { }

    public Snapshot snapshot() {
        return new Snapshot(nodeId, type, status, attempt, output, error);
    }

    static NodeRun restore(Snapshot snapshot) {
        NodeRun node = new NodeRun(snapshot.nodeId(), snapshot.type());
        node.status = snapshot.status();
        node.attempt = snapshot.attempt();
        node.output = snapshot.output();
        node.error = snapshot.error();
        return node;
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
