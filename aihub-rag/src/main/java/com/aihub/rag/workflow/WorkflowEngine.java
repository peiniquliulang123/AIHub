package com.aihub.rag.workflow;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Collectors;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.stereotype.Component;

/**
 * 工作流引擎：动态前沿（frontier）调度。
 *
 * <pre>
 *   ready(n) = n 未执行 && 其全部入边来源 ∈ {SUCCEEDED, SKIPPED} && 至少一个来源 SUCCEEDED（无入边的 start 除外）
 *   每轮把前沿节点并行执行；condition 节点按配置选择目标分支，未选中分支标记 SKIPPED 并传播；
 *   全部节点 ∈ {SUCCEEDED, SKIPPED} -> run SUCCEEDED；任一节点 FAILED -> run FAILED（保留现场）
 * </pre>
 *
 * <p><b>断点恢复</b>：run/node 状态全量保留（这正是 nodeRuns 表存在的原因）；
 * resume 时仅保留 SUCCEEDED 的输出，其余重置 PENDING 重新调度——副作用节点（HTTP 工具）
 * 需业务侧幂等键，本版本节点类型均为只读/纯计算，重跑安全。
 */
@Component
public class WorkflowEngine {

    private static final Logger log = LoggerFactory.getLogger(WorkflowEngine.class);

    private final ExecutorService executor = Executors.newFixedThreadPool(4, r -> {
        Thread t = new Thread(r, "workflow-worker");
        t.setDaemon(true);
        return t;
    });

    private final Map<String, NodeExecutor> executorsByType = new ConcurrentHashMap<>();
    private final Map<String, WorkflowRun> runs = new ConcurrentHashMap<>();
    private final ObjectMapper objectMapper;

    public WorkflowEngine(List<NodeExecutor> executors, ObjectMapper objectMapper) {
        executors.forEach(e -> executorsByType.put(e.type(), e));
        this.objectMapper = objectMapper;
    }

    // ---------------------------------------------------------------- 对外接口

    public WorkflowRun start(WorkflowDsl dsl, Map<String, Object> inputs) {
        String runId = UUID.randomUUID().toString();
        WorkflowRun run = new WorkflowRun(runId, dsl, inputs);
        runs.put(runId, run);
        // start 节点输出约定：inputs.query 优先，否则完整入参 JSON
        Object query = inputs.get("query");
        run.context().put("__input_query", query == null ? "" : query.toString());
        try {
            run.context().put("__inputs_json", objectMapper.writeValueAsString(inputs));
        } catch (Exception ignore) {
            run.context().put("__inputs_json", "{}");
        }
        executor.submit(() -> execute(run));
        return run;
    }

    /** 断点恢复：保留 SUCCEEDED 输出，其余重置 PENDING 重新调度 */
    public WorkflowRun resume(String runId) {
        WorkflowRun run = runs.get(runId);
        if (run == null) {
            throw new IllegalArgumentException("运行不存在: " + runId);
        }
        if (WorkflowRun.RUNNING.equals(run.status())) {
            throw new IllegalStateException("运行仍在进行中");
        }
        run.nodeRuns().values().forEach(nr -> {
            if (!NodeRunStatus.SUCCEEDED.equals(nr.status())) {
                nr.status(NodeRunStatus.PENDING);
                nr.error(null);
            }
        });
        run.status(WorkflowRun.RUNNING);
        run.error(null);
        run.finishedAt(null);
        executor.submit(() -> execute(run));
        return run;
    }

    public WorkflowRun get(String runId) {
        WorkflowRun run = runs.get(runId);
        if (run == null) {
            throw new IllegalArgumentException("运行不存在: " + runId);
        }
        return run;
    }

    // ---------------------------------------------------------------- 调度核心

    private void execute(WorkflowRun run) {
        try {
            WorkflowDsl dsl = run.dsl();
            Map<String, WorkflowDsl.NodeDef> byId = dsl.nodes().stream()
                    .collect(Collectors.toMap(WorkflowDsl.NodeDef::id, n -> n));
            Map<String, List<String>> incoming = new ConcurrentHashMap<>();
            Map<String, List<String>> outgoing = new ConcurrentHashMap<>();
            for (WorkflowDsl.EdgeDef e : dsl.edges()) {
                incoming.computeIfAbsent(e.to(), k -> new ArrayList<>()).add(e.from());
                outgoing.computeIfAbsent(e.from(), k -> new ArrayList<>()).add(e.to());
            }

            while (true) {
                propagateSkips(run, incoming, outgoing);

                // 计算就绪前沿
                List<WorkflowDsl.NodeDef> frontier = new ArrayList<>();
                for (WorkflowDsl.NodeDef node : dsl.nodes()) {
                    NodeRun nr = run.nodeRun(node.id(), node.type());
                    if (!NodeRunStatus.PENDING.equals(nr.status())) {
                        continue;
                    }
                    List<String> sources = incoming.getOrDefault(node.id(), List.of());
                    if (sources.isEmpty()) {
                        frontier.add(node); // start
                        continue;
                    }
                    boolean allResolved = sources.stream().allMatch(s -> {
                        NodeRunStatus st = run.nodeRuns().get(s) == null
                                ? NodeRunStatus.PENDING : run.nodeRuns().get(s).status();
                        return st == NodeRunStatus.SUCCEEDED || st == NodeRunStatus.SKIPPED;
                    });
                    boolean anySucceeded = sources.stream().anyMatch(s ->
                            run.nodeRuns().get(s) != null
                                    && NodeRunStatus.SUCCEEDED.equals(run.nodeRuns().get(s).status()));
                    if (allResolved && anySucceeded) {
                        frontier.add(node);
                    }
                }

                if (frontier.isEmpty()) {
                    break;
                }

                // 并行执行前沿
                List<Callable<Void>> tasks = frontier.stream()
                        .<Callable<Void>>map(node -> () -> {
                            runNode(run, node);
                            return null;
                        }).toList();
                try {
                    executor.invokeAll(tasks);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("引擎被中断", e);
                }

                if (run.nodeRuns().values().stream().anyMatch(nr -> NodeRunStatus.FAILED.equals(nr.status()))) {
                    NodeRun failed = run.nodeRuns().values().stream()
                            .filter(nr -> NodeRunStatus.FAILED.equals(nr.status())).findFirst().orElseThrow();
                    run.status(WorkflowRun.FAILED);
                    run.error("节点 " + failed.nodeId() + " 失败（第 " + failed.attempt() + " 次执行）: "
                            + failed.error());
                    run.finishedAt(Instant.now());
                    log.warn("[workflow] 运行失败: runId={} node={}", run.id(), failed.nodeId());
                    return;
                }
            }

            boolean allDone = run.dsl().nodes().stream().allMatch(n -> {
                NodeRunStatus st = run.nodeRun(n.id(), n.type()).status();
                return st == NodeRunStatus.SUCCEEDED || st == NodeRunStatus.SKIPPED;
            });
            if (allDone) {
                run.status(WorkflowRun.SUCCEEDED);
            } else {
                run.status(WorkflowRun.FAILED);
                run.error("存在无法推进的节点（检查分支目标的可达性）");
            }
            run.finishedAt(Instant.now());
            log.info("[workflow] 运行结束: runId={} status={}", run.id(), run.status());
        } catch (Exception e) {
            log.error("[workflow] 引擎异常: runId={}", run.id(), e);
            run.status(WorkflowRun.FAILED);
            run.error("引擎异常: " + e.getMessage());
            run.finishedAt(Instant.now());
        }
    }

    private void runNode(WorkflowRun run, WorkflowDsl.NodeDef node) {
        NodeRun nr = run.nodeRun(node.id(), node.type());
        nr.incAttempt();
        nr.status(NodeRunStatus.RUNNING);
        try {
            if ("condition".equals(node.type())) {
                // condition 节点：不在执行器注册表里，由引擎特殊处理（选择分支 + 跳过其余）
                String chosen = evalCondition(node, run.context());
                nr.output(chosen);
                nr.status(NodeRunStatus.SUCCEEDED);
                run.context().put(node.id(), chosen);
                // 未选中的分支目标标记 SKIPPED（传播由主循环完成）
                for (String target : branchTargets(node)) {
                    if (!target.equals(chosen)) {
                        markSkipped(run, target);
                    }
                }
                return;
            }
            NodeExecutor executor = executorsByType.get(node.type());
            if (executor == null) {
                throw new IllegalStateException("节点类型未注册执行器: " + node.type());
            }
            String output = executor.execute(node, run.context());
            nr.output(output);
            nr.status(NodeRunStatus.SUCCEEDED);
            run.context().put(node.id(), output);
        } catch (Exception e) {
            nr.error(e.getMessage());
            nr.status(NodeRunStatus.FAILED);
        }
    }

    /** 条件判断：left 解析变量后按 op 与 right 比较 */
    private String evalCondition(WorkflowDsl.NodeDef node, Map<String, Object> context) {
        String left = VariableResolver.resolve(String.valueOf(node.config().getOrDefault("left", "")), context);
        String op = String.valueOf(node.config().getOrDefault("op", "contains"));
        String right = VariableResolver.resolve(String.valueOf(node.config().getOrDefault("right", "")), context);
        boolean matched = switch (op) {
            case "contains" -> left.contains(right);
            case "equals" -> left.strip().equals(right.strip());
            case "not_contains" -> !left.contains(right);
            default -> throw new IllegalArgumentException("不支持的条件运算符: " + op);
        };
        String target = matched
                ? String.valueOf(node.config().getOrDefault("trueTarget", ""))
                : String.valueOf(node.config().getOrDefault("falseTarget", ""));
        if (target.isBlank() || "null".equals(target)) {
            throw new IllegalArgumentException("condition 节点缺少分支目标（op=" + op + " matched=" + matched + "）");
        }
        return target;
    }

    private List<String> branchTargets(WorkflowDsl.NodeDef node) {
        List<String> targets = new ArrayList<>();
        for (String key : List.of("trueTarget", "falseTarget")) {
            String t = String.valueOf(node.config().getOrDefault(key, ""));
            if (!t.isBlank() && !"null".equals(t)) {
                targets.add(t);
            }
        }
        return targets;
    }

    /** 跳过标记传播：所有入边来源均为 SKIPPED 的节点 -> SKIPPED（迭代至稳定） */
    private void propagateSkips(WorkflowRun run,
                                Map<String, List<String>> incoming,
                                Map<String, List<String>> outgoing) {
        boolean changed = true;
        while (changed) {
            changed = false;
            for (WorkflowDsl.NodeDef node : run.dsl().nodes()) {
                NodeRun nr = run.nodeRun(node.id(), node.type());
                if (!NodeRunStatus.PENDING.equals(nr.status())) {
                    continue;
                }
                List<String> sources = incoming.getOrDefault(node.id(), List.of());
                if (sources.isEmpty()) {
                    continue;
                }
                boolean allSkipped = sources.stream().allMatch(s ->
                        run.nodeRuns().get(s) != null
                                && NodeRunStatus.SKIPPED.equals(run.nodeRuns().get(s).status()));
                if (allSkipped) {
                    nr.status(NodeRunStatus.SKIPPED);
                    changed = true;
                }
            }
        }
    }

    private void markSkipped(WorkflowRun run, String nodeId) {
        NodeRun nr = run.nodeRun(nodeId, nodeTypeOf(run, nodeId));
        if (NodeRunStatus.PENDING.equals(nr.status())) {
            nr.status(NodeRunStatus.SKIPPED);
        }
    }

    private String nodeTypeOf(WorkflowRun run, String nodeId) {
        return run.dsl().nodes().stream()
                .filter(n -> n.id().equals(nodeId)).findFirst()
                .map(WorkflowDsl.NodeDef::type).orElse("unknown");
    }
}
