package com.aihub.rag.workflow;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import com.aihub.rag.store.JdbcRecordStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 前沿调度的唯一控制入口：节点工作线程只计算输出，由协调线程提交输出、状态和事件。
 * 协调与执行分池，避免多个 run 同时占满线程后等待同池任务的饥饿死锁。
 * 运行检查点和事件写入 PostgreSQL，重启后显式恢复；节点仍必须只读或业务幂等。
 */
@Component
public class WorkflowEngine {

    private static final Logger log = LoggerFactory.getLogger(WorkflowEngine.class);
    private static final String RECORD_TYPE = "workflow_run";
    private final ExecutorService coordinators = Executors.newFixedThreadPool(4, r -> {
        Thread t = new Thread(r, "workflow-coordinator");
        t.setDaemon(true);
        return t;
    });
    private final ExecutorService workers = Executors.newFixedThreadPool(4, r -> {
        Thread t = new Thread(r, "workflow-node");
        t.setDaemon(true);
        return t;
    });
    private final Map<String, NodeExecutor> executorsByType = new ConcurrentHashMap<>();
    private final Map<String, WorkflowRun> runs = new ConcurrentHashMap<>();
    private final ObjectMapper objectMapper;
    private final JdbcRecordStore records;

    public WorkflowEngine(List<NodeExecutor> executors, ObjectMapper objectMapper, JdbcRecordStore records) {
        executors.forEach(e -> executorsByType.put(e.type(), e));
        this.objectMapper = objectMapper;
        this.records = records;
        for (WorkflowRun.Persisted saved : records.list(RECORD_TYPE, WorkflowRun.Persisted.class)) {
            WorkflowRun run = WorkflowRun.restore(saved);
            if (WorkflowRun.RUNNING.equals(run.status())) {
                publish(run, WorkflowRun.INTERRUPTED, "进程重启：等待显式 resume", null, "run_interrupted");
            }
            runs.put(run.id(), run);
        }
    }

    public WorkflowRun start(WorkflowDsl requested, Map<String, Object> inputs) {
        Set<String> types = new java.util.HashSet<>(executorsByType.keySet());
        types.add("condition");
        WorkflowDsl dsl = DslParser.parse(objectMapper.valueToTree(requested), types);
        WorkflowRun run = new WorkflowRun(UUID.randomUUID().toString(), dsl, inputs);
        Object query = inputs.get("query");
        if (query != null) {
            run.context().put("__input_query", query.toString());
        }
        try {
            run.context().put("__inputs_json", objectMapper.writeValueAsString(inputs));
        } catch (Exception e) {
            throw new IllegalArgumentException("inputs 无法编码为 JSON", e);
        }
        run.event("run_started", null, WorkflowRun.RUNNING);
        checkpoint(run);
        runs.put(run.id(), run);
        coordinators.submit(() -> execute(run));
        return run;
    }

    /** 恢复保留成功输出；分支按已成功条件节点的输出重新计算，不会误跑未选分支。 */
    public WorkflowRun resume(String runId) {
        WorkflowRun run = get(runId);
        synchronized (run) {
            if (WorkflowRun.RUNNING.equals(run.status())) {
                throw new IllegalStateException("运行仍在进行中");
            }
            // A failed SQL call may still have committed. Resume from its durable truth,
            // not from an older in-process view that could overwrite that checkpoint.
            WorkflowRun.Persisted committed = records.find(RECORD_TYPE, runId, WorkflowRun.Persisted.class)
                    .orElseThrow(() -> new IllegalStateException("工作流检查点不存在: " + runId));
            run.restoreCheckpoint(committed);
            if (WorkflowRun.SUCCEEDED.equals(run.status())) {
                return run;
            }
            WorkflowRun.Persisted previous = run.persisted();
            run.nodeRuns().values().forEach(nr -> {
                if (nr.status() != NodeRunStatus.SUCCEEDED) {
                    nr.status(NodeRunStatus.PENDING);
                    nr.output(null);
                    nr.error(null);
                    run.context().remove(nr.nodeId());
                }
            });
            run.error(null);
            run.finishedAt(null);
            run.event("run_resumed", null, WorkflowRun.RUNNING);
            try {
                checkpoint(run, run.persisted(WorkflowRun.RUNNING, null, null, null));
            } catch (CheckpointFailure e) {
                run.restoreCheckpoint(previous);
                throw e;
            }
            run.status(WorkflowRun.RUNNING);
            coordinators.submit(() -> execute(run));
        }
        return run;
    }

    public WorkflowRun get(String runId) {
        WorkflowRun run = runs.get(runId);
        if (run == null) {
            throw new IllegalArgumentException("运行不存在: " + runId);
        }
        return run;
    }

    private void execute(WorkflowRun run) {
        try {
            Map<String, List<String>> incoming = new HashMap<>();
            Map<String, WorkflowDsl.NodeDef> byId = new HashMap<>();
            run.dsl().nodes().forEach(n -> byId.put(n.id(), n));
            for (WorkflowDsl.EdgeDef edge : run.dsl().edges()) {
                incoming.computeIfAbsent(edge.to(), k -> new ArrayList<>()).add(edge.from());
            }
            while (true) {
                propagateSkips(run, incoming, byId);
                List<WorkflowDsl.NodeDef> frontier = new ArrayList<>();
                for (WorkflowDsl.NodeDef node : run.dsl().nodes()) {
                    if (run.nodeRun(node.id(), node.type()).status() != NodeRunStatus.PENDING) {
                        continue;
                    }
                    List<String> sources = incoming.getOrDefault(node.id(), List.of());
                    boolean resolved = sources.stream().allMatch(s -> {
                        NodeRunStatus status = edgeStatus(run, byId.get(s), node.id());
                        return status == NodeRunStatus.SUCCEEDED || status == NodeRunStatus.SKIPPED;
                    });
                    boolean active = sources.isEmpty() || sources.stream().anyMatch(s ->
                            edgeStatus(run, byId.get(s), node.id()) == NodeRunStatus.SUCCEEDED);
                    if (resolved && active) {
                        frontier.add(node);
                    }
                }
                if (frontier.isEmpty()) {
                    break;
                }
                List<Attempt> attempts = frontier.stream().map(node -> submit(run, node)).toList();
                for (Attempt attempt : attempts) {
                    complete(run, attempt);
                }
                NodeRun failed = run.nodeRuns().values().stream()
                        .filter(n -> n.status() == NodeRunStatus.FAILED).findFirst().orElse(null);
                if (failed != null) {
                    finish(run, WorkflowRun.FAILED, "节点 " + failed.nodeId() + " 失败（第 "
                            + failed.attempt() + " 次执行）: " + failed.error());
                    return;
                }
            }
            boolean allDone = run.nodeRuns().values().stream().allMatch(n ->
                    n.status() == NodeRunStatus.SUCCEEDED || n.status() == NodeRunStatus.SKIPPED);
            finish(run, allDone ? WorkflowRun.SUCCEEDED : WorkflowRun.FAILED,
                    allDone ? null : "存在无法推进的节点");
        } catch (CheckpointFailure e) {
            checkpointFailed(run, e);
        } catch (Exception e) {
            log.error("[workflow] 引擎异常: runId={}", run.id(), e);
            try {
                finish(run, WorkflowRun.FAILED, "引擎异常: " + e.getMessage());
            } catch (CheckpointFailure saveError) {
                checkpointFailed(run, saveError);
            }
        }
    }

    private record Computation(String output, long completedAt) { }

    private record Attempt(WorkflowDsl.NodeDef node, Future<Computation> future, long deadline) {
    }

    private Attempt submit(WorkflowRun run, WorkflowDsl.NodeDef node) {
        NodeRun nr = run.nodeRun(node.id(), node.type());
        nr.incAttempt();
        nr.error(null);
        nr.status(NodeRunStatus.RUNNING);
        run.event("node_started", nr, nr.status().name());
        checkpoint(run);
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(node.timeoutMs());
        Future<Computation> future = workers.submit(() -> {
            String output = "condition".equals(node.type()) ? evalCondition(node, run.context())
                    : executorsByType.get(node.type()).execute(node, run.context());
            return new Computation(output, System.nanoTime());
        });
        return new Attempt(node, future, deadline);
    }

    private void complete(WorkflowRun run, Attempt first) throws InterruptedException {
        Attempt attempt = first;
        NodeRun nr = run.nodeRun(first.node().id(), first.node().type());
        for (int current = 1; current <= first.node().maxAttempts(); current++) {
            try {
                Computation result = attempt.future().get(Math.max(1, attempt.deadline() - System.nanoTime()), TimeUnit.NANOSECONDS);
                // 其他前沿节点可能先被等待；已完成不等于在自身截止时间内完成。
                if (result.completedAt() > attempt.deadline()) {
                    throw new TimeoutException();
                }
                String output = result.output() == null ? "" : result.output();
                nr.output(output);
                run.context().put(nr.nodeId(), output);
                nr.status(NodeRunStatus.SUCCEEDED);
                run.event("node_finished", nr, nr.status().name());
                checkpoint(run);
                return;
            } catch (TimeoutException e) {
                attempt.future().cancel(true);
                nr.error("节点超时（含执行队列等待）: " + first.node().timeoutMs() + "ms");
            } catch (ExecutionException e) {
                nr.error(e.getCause() == null ? e.getMessage() : e.getCause().getMessage());
            } catch (InterruptedException e) {
                attempt.future().cancel(true);
                Thread.currentThread().interrupt();
                throw e;
            }
            nr.status(NodeRunStatus.FAILED);
            run.event("node_finished", nr, nr.status().name());
            checkpoint(run);
            if (current < first.node().maxAttempts()) {
                attempt = submit(run, first.node());
            }
        }
    }

    /** 条件选择约束在边上，而不是强行跳过目标节点，因此汇聚节点仍可由另一条活跃入边触发。 */
    private NodeRunStatus edgeStatus(WorkflowRun run, WorkflowDsl.NodeDef source, String target) {
        NodeRun nr = run.nodeRun(source.id(), source.type());
        if ("condition".equals(source.type()) && nr.status() == NodeRunStatus.SUCCEEDED
                && !target.equals(nr.output())) {
            return NodeRunStatus.SKIPPED;
        }
        return nr.status();
    }

    private void propagateSkips(WorkflowRun run, Map<String, List<String>> incoming,
                                Map<String, WorkflowDsl.NodeDef> byId) {
        boolean changed;
        do {
            changed = false;
            for (WorkflowDsl.NodeDef node : run.dsl().nodes()) {
                NodeRun nr = run.nodeRun(node.id(), node.type());
                List<String> sources = incoming.getOrDefault(node.id(), List.of());
                if (nr.status() == NodeRunStatus.PENDING && !sources.isEmpty()
                        && sources.stream().allMatch(s -> edgeStatus(run, byId.get(s), node.id()) == NodeRunStatus.SKIPPED)) {
                    nr.status(NodeRunStatus.SKIPPED);
                    run.event("node_finished", nr, nr.status().name());
                    changed = true;
                }
            }
            if (changed) {
                checkpoint(run);
            }
        } while (changed);
    }

    private String evalCondition(WorkflowDsl.NodeDef node, Map<String, Object> context) {
        String left = VariableResolver.resolve(String.valueOf(node.config().getOrDefault("left", "")), context);
        String right = VariableResolver.resolve(String.valueOf(node.config().getOrDefault("right", "")), context);
        String op = String.valueOf(node.config().getOrDefault("op", "contains"));
        boolean matched = switch (op) {
            case "contains" -> left.contains(right);
            case "equals" -> left.strip().equals(right.strip());
            case "not_contains" -> !left.contains(right);
            default -> throw new IllegalArgumentException("不支持的条件运算符: " + op);
        };
        return String.valueOf(node.config().get(matched ? "trueTarget" : "falseTarget"));
    }

    private void finish(WorkflowRun run, String status, String error) {
        publish(run, status, error, Instant.now(), "run_finished");
        log.info("[workflow] 运行结束: runId={} status={}", run.id(), status);
    }

    private void publish(WorkflowRun run, String status, String error, Instant finishedAt, String eventType) {
        synchronized (run) {
            WorkflowRun.Event event = run.lifecycleEvent(eventType, status, error);
            checkpoint(run, run.persisted(status, error, finishedAt, event));
            run.publish(status, error, finishedAt, event);
        }
    }

    private void checkpoint(WorkflowRun run) {
        checkpoint(run, run.persisted());
    }

    private void checkpoint(WorkflowRun run, WorkflowRun.Persisted saved) {
        try {
            records.put(RECORD_TYPE, run.id(), saved);
        } catch (RuntimeException e) {
            throw new CheckpointFailure(e);
        }
    }

    private void checkpointFailed(WorkflowRun run, CheckpointFailure error) {
        // Do not overwrite an uncertain commit with a new terminal record.
        run.error("工作流检查点保存失败，等待恢复: " + error.getCause().getMessage());
        run.status(WorkflowRun.INTERRUPTED);
        log.error("[workflow] 检查点失败，停止推进 runId={}", run.id(), error);
    }

    private static final class CheckpointFailure extends IllegalStateException {
        CheckpointFailure(Throwable cause) {
            super("工作流检查点保存失败", cause);
        }
    }

    @PreDestroy
    public void close() {
        coordinators.shutdownNow();
        workers.shutdownNow();
    }
}
