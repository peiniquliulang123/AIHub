package com.aihub.rag.workflow;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** 进程内运行记录；输出快照是 API 边界，执行上下文与内部标记不对外暴露。 */
public class WorkflowRun {

    public static final String RUNNING = "RUNNING";
    public static final String SUCCEEDED = "SUCCEEDED";
    public static final String FAILED = "FAILED";

    private final String id;
    private final WorkflowDsl dsl;
    private final Map<String, Object> inputs;
    private volatile String status = RUNNING;
    private volatile String error;
    private final Map<String, NodeRun> nodeRuns = new ConcurrentHashMap<>();
    private final Map<String, Object> context = new ConcurrentHashMap<>();
    private final Instant startedAt = Instant.now();
    private volatile Instant finishedAt;
    private final List<Event> events = new ArrayList<>();

    public WorkflowRun(String id, WorkflowDsl dsl, Map<String, Object> inputs) {
        this.id = id;
        this.dsl = dsl;
        this.inputs = Collections.unmodifiableMap(new LinkedHashMap<>(inputs));
        dsl.nodes().forEach(n -> nodeRuns.put(n.id(), new NodeRun(n.id(), n.type())));
    }

    public String id() { return id; }
    public WorkflowDsl dsl() { return dsl; }
    public Map<String, Object> inputs() { return inputs; }
    public String status() { return status; }
    public void status(String status) { this.status = status; }
    public String error() { return error; }
    public void error(String error) { this.error = error; }
    public Map<String, NodeRun> nodeRuns() { return nodeRuns; }
    public NodeRun nodeRun(String nodeId, String type) {
        return nodeRuns.computeIfAbsent(nodeId, k -> new NodeRun(nodeId, type));
    }
    public Map<String, Object> context() { return context; }
    public Instant startedAt() { return startedAt; }
    public Instant finishedAt() { return finishedAt; }
    public void finishedAt(Instant finishedAt) { this.finishedAt = finishedAt; }

    public record Snapshot(String id, WorkflowDsl dsl, Map<String, Object> inputs, String status,
                           String error, Map<String, NodeRun.Snapshot> nodeRuns,
                           Instant startedAt, Instant finishedAt) { }

    public Snapshot snapshot() {
        // 先读取发布状态：只有先观察到终态，后续节点快照才享有终态的可见性保证。
        String snapshotStatus = status;
        Map<String, NodeRun.Snapshot> nodes = new LinkedHashMap<>();
        dsl.nodes().forEach(n -> nodes.put(n.id(), nodeRuns.get(n.id()).snapshot()));
        return new Snapshot(id, dsl, inputs, snapshotStatus, error, nodes, startedAt, finishedAt);
    }

    public record Event(long sequence, String type, String runId, String nodeId, String status,
                        int attempt, String output, String error, Instant timestamp) { }

    public synchronized void event(String type, NodeRun node, String eventStatus) {
        events.add(new Event(events.size() + 1L, type, id, node == null ? null : node.nodeId(),
                eventStatus, node == null ? 0 : node.attempt(), node == null ? null : node.output(),
                node == null ? error : node.error(), Instant.now()));
    }

    public synchronized List<Event> eventsAfter(long sequence) {
        return events.stream().filter(e -> e.sequence() > sequence).toList();
    }
}
