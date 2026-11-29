package com.aihub.rag.workflow;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import com.aihub.rag.workflow.exec.StartNodeExecutor;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;

/**
 * 可选的调度实验；名称故意不匹配 Surefire 默认的 *Test，不进入普通回归基线。
 *
 * <p>运行：mvn -B -ntp -pl aihub-rag -Dtest=WorkflowBenchmark test
 * -Daihub.benchmark.output=target/benchmarks/workflow.json
 *
 * <p>两组使用同一个真实引擎实现、四个相同的独立延迟任务和相同汇聚结果，只有依赖图不同。
 * 这不是历史版本对照，也没有真实模型、网络或数据库；不可解释为线程池修复收益或 LLM 吞吐。
 */
class WorkflowBenchmark {

    private static final int DELAY_MS = 25;
    private static final int MEASURED_RUNS = 48;
    private static final int WARMUP_RUNS = 12;
    private static final int ROUNDS = 3;
    private static final List<Integer> CONCURRENCIES = List.of(1, 4, 12);
    private static final long RUN_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(5);
    private static final String JOIN_ID = "join";
    private static final ObjectMapper JSON = new ObjectMapper();

    private enum Shape { SERIAL_CHAIN, PARALLEL_FANOUT_JOIN }

    private record Pending(int index, String marker, long submittedAt, WorkflowRun run) { }

    private record Sample(int index, String runId, String marker, double elapsedMs,
                          String observedState, String outcome, String error,
                          String expectedJoin, String actualJoin, List<String> branchOutputs) {
        boolean correct() { return "OK".equals(outcome); }
    }

    private record Phase(int plannedRuns, List<Sample> samples, double wallMs, boolean timedOut) { }

    private record Cell(int round, int orderInPair, int concurrency, Shape shape,
                        int threadsBeforeWarmup, int threadsAfterWarmup, int threadsAfterMeasurement,
                        Phase warmup, Phase measurement) { }

    @Test
    @Timeout(value = 120, unit = TimeUnit.SECONDS)
    void compareEquivalentWorkAcrossTwoDependencyGraphs() throws Exception {
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("schemaVersion", 1);
        report.put("startedAtUtc", Instant.now().toString());
        report.put("sourceRevision", System.getProperty("aihub.benchmark.revision", "not supplied"));
        report.put("environment", environment());
        report.put("method", method());
        List<Cell> cells = new ArrayList<>();
        boolean complete = false;
        Exception experimentFailure = null;
        Logger engineLogger = (Logger) LoggerFactory.getLogger(WorkflowEngine.class);
        Level previousLevel = engineLogger.getLevel();
        try {
            // 两组均关闭每 run INFO 完成日志，避免终端 I/O 主导计时；实验结束恢复原级别。
            engineLogger.setLevel(Level.WARN);
            for (int round = 0; round < ROUNDS; round++) {
                for (int c = 0; c < CONCURRENCIES.size(); c++) {
                    int concurrency = CONCURRENCIES.get(c);
                    List<Shape> order = (round + c) % 2 == 0
                            ? List.of(Shape.SERIAL_CHAIN, Shape.PARALLEL_FANOUT_JOIN)
                            : List.of(Shape.PARALLEL_FANOUT_JOIN, Shape.SERIAL_CHAIN);
                    for (int i = 0; i < order.size(); i++) {
                        Cell cell = measureCell(round + 1, i + 1, concurrency, order.get(i));
                        cells.add(cell);
                        if (cell.warmup().timedOut() || cell.measurement().timedOut()) {
                            throw new IllegalStateException("run 观察超时，停止实验，保留已尝试样本");
                        }
                    }
                }
            }
            complete = true;
        } catch (Exception e) {
            experimentFailure = e;
        } finally {
            engineLogger.setLevel(previousLevel);
            report.put("finishedAtUtc", Instant.now().toString());
            report.put("complete", complete);
            report.put("validForPerformanceClaims", complete && experimentFailure == null
                    && cells.stream().allMatch(c -> allCorrect(c.warmup()) && allCorrect(c.measurement())));
            report.put("error", experimentFailure == null ? null : experimentFailure.toString());
            report.put("cells", cellReports(cells));
            report.put("aggregates", aggregates(cells));
            Path output = Path.of(System.getProperty("aihub.benchmark.output",
                    "target/benchmarks/workflow.json")).toAbsolutePath().normalize();
            Files.createDirectories(output.getParent());
            JSON.writerWithDefaultPrettyPrinter().writeValue(output.toFile(), report);
            System.out.println("Workflow benchmark JSON: " + output);
        }
        if (experimentFailure != null) {
            throw experimentFailure;
        }
        assertTrue(complete && cells.size() == ROUNDS * CONCURRENCIES.size() * 2,
                "实验配置未完整执行，查看 JSON");
        assertTrue(cells.stream().allMatch(c -> allCorrect(c.warmup()) && allCorrect(c.measurement())),
                "失败或结果错误的样本已进入统计分母，禁止解释为成功性能，查看 JSON");
    }

    private Cell measureCell(int round, int order, int concurrency, Shape shape) throws InterruptedException {
        ThreadMXBean threads = ManagementFactory.getThreadMXBean();
        WorkflowEngine engine = new WorkflowEngine(List.of(new StartNodeExecutor(),
                new DelayedIndependentTask(), new JoinTask()), JSON,
                com.aihub.rag.support.TestDatabase.records());
        try {
            WorkflowDsl graph = graph(shape);
            int before = threads.getThreadCount();
            Phase warmup = runPhase(engine, graph, round, concurrency, shape, "warmup", WARMUP_RUNS);
            int warmed = threads.getThreadCount();
            Phase measured = warmup.timedOut() ? new Phase(MEASURED_RUNS, List.of(), 0, true)
                    : runPhase(engine, graph, round, concurrency, shape, "measurement", MEASURED_RUNS);
            return new Cell(round, order, concurrency, shape, before, warmed, threads.getThreadCount(),
                    warmup, measured);
        } finally {
            engine.close();
        }
    }

    /** 固定上限的闭环窗口：终态释放一个槽位后才补下一次提交，不是无限开环压测。 */
    private Phase runPhase(WorkflowEngine engine, WorkflowDsl graph, int round, int concurrency,
                           Shape shape, String phase, int count) throws InterruptedException {
        List<Sample> samples = new ArrayList<>();
        List<Pending> pending = new ArrayList<>();
        int submitted = 0;
        boolean timedOut = false;
        long phaseStart = System.nanoTime();
        while (submitted < count || !pending.isEmpty()) {
            while (submitted < count && pending.size() < concurrency) {
                int index = submitted++;
                String marker = "r" + round + "-c" + concurrency + "-" + shape + "-" + phase + "-" + index;
                long beforeStart = System.nanoTime();
                try {
                    WorkflowRun run = engine.start(graph, Map.of("query", marker));
                    pending.add(new Pending(index, marker, beforeStart, run));
                } catch (RuntimeException e) {
                    samples.add(new Sample(index, null, marker, ms(System.nanoTime() - beforeStart),
                            "NOT_SUBMITTED", "SUBMISSION_ERROR", e.toString(), expected(marker), null, List.of()));
                }
            }
            boolean observedCompletion = false;
            for (Iterator<Pending> it = pending.iterator(); it.hasNext();) {
                Pending attempt = it.next();
                String state = attempt.run().status();
                if (!WorkflowRun.RUNNING.equals(state)) {
                    samples.add(sample(attempt, state, null));
                    it.remove();
                    observedCompletion = true;
                } else if (System.nanoTime() - attempt.submittedAt() >= RUN_TIMEOUT_NANOS) {
                    samples.add(sample(attempt, state, "TIMEOUT"));
                    it.remove();
                    timedOut = true;
                    break;
                }
            }
            if (timedOut) {
                // 不继续补新任务，防止故障实例的后台工作污染后续配置；关闭引擎由调用方 finally 负责。
                for (Pending remaining : pending) {
                    samples.add(sample(remaining, remaining.run().status(), "ABORTED_AFTER_TIMEOUT"));
                }
                break;
            }
            if (!observedCompletion && !pending.isEmpty()) {
                Thread.sleep(1);
            }
        }
        samples.sort(Comparator.comparingInt(Sample::index));
        return new Phase(count, List.copyOf(samples), ms(System.nanoTime() - phaseStart), timedOut);
    }

    private Sample sample(Pending attempt, String observedState, String forcedOutcome) {
        WorkflowRun run = attempt.run();
        List<String> outputs = new ArrayList<>();
        boolean correct = WorkflowRun.SUCCEEDED.equals(observedState);
        for (int i = 1; i <= 4; i++) {
            String id = "d" + i;
            NodeRun node = run.nodeRun(id, "controlled_delay");
            outputs.add(node.output());
            correct &= node.status() == NodeRunStatus.SUCCEEDED && node.attempt() == 1
                    && (attempt.marker() + "/" + id).equals(node.output());
        }
        NodeRun join = run.nodeRun(JOIN_ID, "benchmark_join");
        correct &= join.status() == NodeRunStatus.SUCCEEDED && join.attempt() == 1
                && expected(attempt.marker()).equals(join.output());
        String outcome = forcedOutcome != null ? forcedOutcome
                : correct ? "OK" : WorkflowRun.SUCCEEDED.equals(observedState) ? "INCORRECT_OUTPUT" : "FAILED";
        return new Sample(attempt.index(), run.id(), attempt.marker(),
                ms(System.nanoTime() - attempt.submittedAt()), observedState, outcome, run.error(),
                expected(attempt.marker()), join.output(), outputs);
    }

    /** 相同节点计算互不依赖；SERIAL_CHAIN 仅人为增加顺序边作为图形对照。 */
    private WorkflowDsl graph(Shape shape) {
        WorkflowDsl.RetryDef policy = new WorkflowDsl.RetryDef(1, 5000L);
        List<WorkflowDsl.NodeDef> nodes = new ArrayList<>();
        nodes.add(new WorkflowDsl.NodeDef("start", "start", Map.of(), policy));
        for (int i = 1; i <= 4; i++) {
            nodes.add(new WorkflowDsl.NodeDef("d" + i, "controlled_delay", Map.of(), policy));
        }
        nodes.add(new WorkflowDsl.NodeDef(JOIN_ID, "benchmark_join", Map.of(), policy));
        List<WorkflowDsl.EdgeDef> edges = new ArrayList<>();
        for (int i = 1; i <= 4; i++) {
            edges.add(new WorkflowDsl.EdgeDef(shape == Shape.SERIAL_CHAIN && i > 1 ? "d" + (i - 1) : "start", "d" + i));
            edges.add(new WorkflowDsl.EdgeDef("d" + i, JOIN_ID));
        }
        return new WorkflowDsl("1.0", nodes, edges);
    }

    private static final class DelayedIndependentTask implements NodeExecutor {
        public String type() { return "controlled_delay"; }
        public String execute(WorkflowDsl.NodeDef node, Map<String, Object> context) {
            try {
                Thread.sleep(DELAY_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("controlled delay interrupted", e);
            }
            return context.get("start") + "/" + node.id();
        }
    }

    private static final class JoinTask implements NodeExecutor {
        public String type() { return "benchmark_join"; }
        public String execute(WorkflowDsl.NodeDef node, Map<String, Object> context) {
            return context.get("d1") + "|" + context.get("d2") + "|" + context.get("d3") + "|" + context.get("d4");
        }
    }

    private static String expected(String marker) {
        return marker + "/d1|" + marker + "/d2|" + marker + "/d3|" + marker + "/d4";
    }

    private static boolean allCorrect(Phase phase) {
        return phase.samples().size() == phase.plannedRuns() && phase.samples().stream().allMatch(Sample::correct);
    }

    private static List<Map<String, Object>> cellReports(List<Cell> cells) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Cell cell : cells) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("round", cell.round());
            row.put("orderInPair", cell.orderInPair());
            row.put("concurrency", cell.concurrency());
            row.put("shape", cell.shape().name());
            row.put("threadsBeforeWarmup", cell.threadsBeforeWarmup());
            row.put("threadsAfterWarmup", cell.threadsAfterWarmup());
            row.put("threadsAfterMeasurement", cell.threadsAfterMeasurement());
            row.put("warmup", phaseReport(cell.warmup()));
            row.put("measurement", phaseReport(cell.measurement()));
            out.add(row);
        }
        return out;
    }

    private static Map<String, Object> phaseReport(Phase phase) {
        Map<String, Object> row = stats(phase.samples(), phase.wallMs());
        row.put("plannedRuns", phase.plannedRuns());
        row.put("notSubmittedRuns", phase.plannedRuns() - phase.samples().size());
        row.put("timedOut", phase.timedOut());
        row.put("rawSamples", phase.samples());
        return row;
    }

    private static List<Map<String, Object>> aggregates(List<Cell> cells) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (int concurrency : CONCURRENCIES) {
            for (Shape shape : Shape.values()) {
                List<Cell> selected = cells.stream().filter(c -> c.concurrency() == concurrency && c.shape() == shape).toList();
                List<Sample> samples = selected.stream().flatMap(c -> c.measurement().samples().stream()).toList();
                Map<String, Object> row = stats(samples, selected.stream().mapToDouble(c -> c.measurement().wallMs()).sum());
                row.put("concurrency", concurrency);
                row.put("shape", shape.name());
                row.put("roundsRecorded", selected.size());
                out.add(row);
            }
        }
        return out;
    }

    /** 失败和错误输出也在 latency 分布及尝试分母中；成功吞吐单独报告。 */
    private static Map<String, Object> stats(List<Sample> samples, double wallMs) {
        List<Double> sorted = samples.stream().map(Sample::elapsedMs).sorted().toList();
        long correct = samples.stream().filter(Sample::correct).count();
        long terminal = samples.stream().filter(s -> WorkflowRun.SUCCEEDED.equals(s.observedState())
                || WorkflowRun.FAILED.equals(s.observedState())).count();
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("attemptedRuns", samples.size());
        row.put("terminalRuns", terminal);
        row.put("correctRuns", correct);
        row.put("failedOrIncorrectRuns", samples.size() - correct);
        row.put("successRate", samples.isEmpty() ? null : correct / (double) samples.size());
        row.put("wallMs", wallMs);
        row.put("attemptsPerSecond", wallMs <= 0 ? null : samples.size() * 1000.0 / wallMs);
        row.put("terminalThroughputPerSecond", wallMs <= 0 ? null : terminal * 1000.0 / wallMs);
        row.put("correctThroughputPerSecond", wallMs <= 0 ? null : correct * 1000.0 / wallMs);
        row.put("meanMs", sorted.isEmpty() ? null : sorted.stream().mapToDouble(Double::doubleValue).average().orElseThrow());
        row.put("p50Ms", percentile(sorted, 0.50));
        row.put("p95Ms", percentile(sorted, 0.95));
        row.put("minMs", sorted.isEmpty() ? null : sorted.get(0));
        row.put("maxMs", sorted.isEmpty() ? null : sorted.get(sorted.size() - 1));
        return row;
    }

    private static Double percentile(List<Double> sorted, double quantile) {
        return sorted.isEmpty() ? null : sorted.get(Math.max(0, (int) Math.ceil(sorted.size() * quantile) - 1));
    }

    private static Map<String, Object> method() {
        Map<String, Object> method = new LinkedHashMap<>();
        method.put("engine", "unmodified WorkflowEngine, 4 coordinator + 4 worker platform threads in this source revision");
        method.put("graphs", Map.of("SERIAL_CHAIN", "start -> d1 -> d2 -> d3 -> d4; all four -> join",
                "PARALLEL_FANOUT_JOIN", "start -> four independent branches -> join"));
        method.put("controlledDelayMsPerNode", DELAY_MS);
        method.put("controlledDelayNodesPerRun", 4);
        method.put("measuredRunsPerCell", MEASURED_RUNS);
        method.put("warmupRunsPerCell", WARMUP_RUNS);
        method.put("rounds", ROUNDS);
        method.put("concurrencies", CONCURRENCIES);
        method.put("order", "alternates by (zero-based round + concurrency index) parity; fresh engine and warmup for every cell");
        method.put("load", "closed loop; at most concurrency submitted workflows in flight, refill when terminal is observed");
        method.put("latency", "System.nanoTime before engine.start to observed terminal and output validation; includes DSL validation, coordinator/worker queues and observation overhead; polling requests 1ms sleeps, not a scheduling-delay bound");
        method.put("percentile", "nearest rank, pooled across all attempted samples including failures; warmups excluded from aggregates");
        method.put("timeout", "5s per submitted run; abort experiment on observer timeout, retain attempted failures in denominators");
        method.put("logging", "WorkflowEngine WARN during both groups, previous log level restored afterward");
        method.put("claimBoundary", "two graph shapes on controlled sleep tasks; not historical optimization, real LLM performance, steady-state production capacity, or a CPU speedup benchmark");
        return method;
    }

    private static Map<String, Object> environment() {
        Map<String, Object> env = new LinkedHashMap<>();
        for (String key : List.of("java.version", "java.vendor", "java.vm.name", "java.vm.version",
                "os.name", "os.version", "os.arch")) {
            env.put(key, System.getProperty(key));
        }
        env.put("availableProcessors", Runtime.getRuntime().availableProcessors());
        env.put("cpuModel", cpuModel());
        env.put("maxHeapBytes", Runtime.getRuntime().maxMemory());
        env.put("jvmResourceArguments", ManagementFactory.getRuntimeMXBean().getInputArguments().stream()
                .filter(a -> a.startsWith("-Xmx") || a.startsWith("-Xms") || a.startsWith("-XX:ActiveProcessorCount=")
                        || a.startsWith("-XX:+Use") || a.startsWith("-XX:-Use")).toList());
        env.put("initialJvmThreadCount", ManagementFactory.getThreadMXBean().getThreadCount());
        return env;
    }

    private static String cpuModel() {
        String windows = System.getenv("PROCESSOR_IDENTIFIER");
        if (windows != null && !windows.isBlank()) return windows;
        try {
            Path cpuInfo = Path.of("/proc/cpuinfo");
            if (Files.isReadable(cpuInfo)) {
                try (var lines = Files.lines(cpuInfo)) {
                    return lines.filter(s -> s.startsWith("model name") || s.startsWith("Hardware"))
                            .map(s -> s.substring(s.indexOf(':') + 1).strip()).findFirst().orElse("not available");
                }
            }
            if (System.getProperty("os.name", "").toLowerCase().contains("mac")) {
                Process process = new ProcessBuilder("/usr/sbin/sysctl", "-n", "machdep.cpu.brand_string")
                        .redirectErrorStream(true).start();
                try {
                    if (process.waitFor(2, TimeUnit.SECONDS) && process.exitValue() == 0) {
                        return new String(process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).strip();
                    }
                } finally {
                    process.destroyForcibly();
                }
            }
        } catch (Exception ignored) {
            // 元数据读取失败不改变实验路线，仍保留 JDK/OS/架构/可见 CPU 数。
        }
        return "not available";
    }

    private static double ms(long nanos) { return nanos / 1_000_000.0; }
}
