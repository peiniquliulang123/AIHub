package com.aihub.rag.workflow;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** 工作流运行聚合；持久化记录包含上下文和事件，对外快照保持原有 API。 */
public class WorkflowRun {

    public static final String RUNNING = "RUNNING";
    public static final String INTERRUPTED = "INTERRUPTED";
    public static final String SUCCEEDED = "SUCCEEDED";
    public static final String FAILED = "FAILED";

    private final String id;
    private final WorkflowDsl dsl;
    private final Map<String, Object> inputs;
    private volatile String status = RUNNING;
    private volatile String error;
    private final Map<String, NodeRun> nodeRuns = new ConcurrentHashMap<>();
    private final Map<String, Object> context = new ConcurrentHashMap<>();
    private final Instant startedAt;
    private volatile Instant finishedAt;
    private final List<Event> events = new ArrayList<>();

    public WorkflowRun(String id, WorkflowDsl dsl, Map<String, Object> inputs) {
        this(id, dsl, inputs, Instant.now());
    }

    private WorkflowRun(String id, WorkflowDsl dsl, Map<String, Object> inputs, Instant startedAt) {
        this.id = id;
        this.dsl = dsl;
        this.inputs = Collections.unmodifiableMap(new LinkedHashMap<>(inputs));
        this.startedAt = startedAt;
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

    public synchronized Snapshot snapshot() {
        // 先读取发布状态：只有先观察到终态，后续节点快照才享有终态的可见性保证。
        String snapshotStatus = status;
        Map<String, NodeRun.Snapshot> nodes = new LinkedHashMap<>();
        dsl.nodes().forEach(n -> nodes.put(n.id(), nodeRuns.get(n.id()).snapshot()));
        return new Snapshot(id, dsl, inputs, snapshotStatus, error, nodes, startedAt, finishedAt);
    }

    public record Event(long sequence, String type, String runId, String nodeId, String status,
                        int attempt, String output, String error, Instant timestamp) { }

    /** SQL checkpoint contract; unlike Snapshot this includes internal context and replay events. */
    public record Persisted(String id, WorkflowDsl dsl, Map<String, Object> inputs, String status,
                            String error, Map<String, NodeRun.Snapshot> nodeRuns,
                            Map<String, Object> context, Instant startedAt, Instant finishedAt,
                            List<Event> events) { }

    public synchronized Persisted persisted() {
        return persisted(status, error, finishedAt, null);
    }

    /** Builds a future state without publishing it before its database commit. */
    synchronized Persisted persisted(String nextStatus, String nextError, Instant nextFinishedAt,
                                      Event nextEvent) {
        Map<String, NodeRun.Snapshot> nodes = new LinkedHashMap<>();
        dsl.nodes().forEach(n -> nodes.put(n.id(), nodeRuns.get(n.id()).snapshot()));
        List<Event> recordedEvents = new ArrayList<>(events);
        if (nextEvent != null) {
            recordedEvents.add(nextEvent);
        }
        return new Persisted(id, dsl, inputs, nextStatus, nextError, nodes,
                new LinkedHashMap<>(context), startedAt, nextFinishedAt, recordedEvents);
    }

    static WorkflowRun restore(Persisted saved) {
        WorkflowRun run = new WorkflowRun(saved.id(), saved.dsl(), saved.inputs(), saved.startedAt());
        run.restoreCheckpoint(saved);
        return run;
    }

    /** Restores the observable state when a resume request cannot commit its reset. */
    synchronized void restoreCheckpoint(Persisted saved) {
        error = saved.error();
        finishedAt = saved.finishedAt();
        nodeRuns.clear();
        saved.nodeRuns().forEach((id, node) -> nodeRuns.put(id, NodeRun.restore(node)));
        context.clear();
        context.putAll(saved.context());
        events.clear();
        events.addAll(saved.events());
        status = saved.status();
    }

    synchronized Event lifecycleEvent(String type, String nextStatus, String nextError) {
        return new Event(events.size() + 1L, type, id, null, nextStatus, 0,
                null, nextError, Instant.now());
    }

    /** Called only after the corresponding SQL checkpoint has committed. */
    synchronized void publish(String nextStatus, String nextError, Instant nextFinishedAt, Event event) {
        error = nextError;
        finishedAt = nextFinishedAt;
        events.add(event);
        status = nextStatus;
    }

    public synchronized void event(String type, NodeRun node, String eventStatus) {
        events.add(new Event(events.size() + 1L, type, id, node == null ? null : node.nodeId(),
                eventStatus, node == null ? 0 : node.attempt(), node == null ? null : node.output(),
                node == null ? error : node.error(), Instant.now()));
    }

    public synchronized List<Event> eventsAfter(long sequence) {
        return events.stream().filter(e -> e.sequence() > sequence).toList();
    }
}
