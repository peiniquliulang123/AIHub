package com.aihub.rag.runtime;

import com.aihub.rag.support.TestDatabase;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.aihub.rag.chat.GatewayChatClient;
import com.aihub.rag.config.RagProperties;
import com.aihub.rag.runtime.tools.CalculatorTool;
import com.aihub.rag.runtime.tools.CreateTicketTool;
import com.aihub.rag.runtime.tools.SearchTicketsTool;
import com.aihub.rag.runtime.tools.TicketStore;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 显式真实模型实验入口；类名刻意不匹配默认 *Test / Test*。
 *
 * <p>运行必须显式 -Dtest=RuntimeQualityEval -Daihub.eval.enabled=true，并指定本机 gatewayUrl。
 * 仅从环境 AIHUB_GATEWAY_API_KEY 取本机网关入站凭证；不读取 .env 或远端模型 Key。
 * 一题只提交一个 run，不依据结果修改任务、不重跑失败题。JUnit 成功仅表示实验记录完整。
 */
class RuntimeQualityEval {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> TOOL_NAMES = Set.of("calculator", "create_ticket", "search_tickets");
    private static final Pattern TICKET_ID = Pattern.compile("\\bT-\\d+\\b");
    private static final Pattern TOOL_TICKET = Pattern.compile("(?m)^\\s*(T-\\d+)\\s+\\[");
    private static final Pattern ANSWER_NUMBER = Pattern.compile(
            "(?:最终(?:计算)?结果|结果|答案)\\s*(?:为|是|[:：=])\\s*([-+]?\\d+(?:\\.\\d+)?)");

    @TempDir
    Path snapshots;

    @Test
    @DisplayName("离线校准判定器：等价计算与正确查询可通过，错误答案和伪造业务成功不能通过")
    void oracleChecksBusinessOutcomesWithoutCallingModel() throws Exception {
        List<JsonNode> tasks = validateTaskSet(JSON.readTree(Files.readAllBytes(taskPath())));
        JsonNode calc = tasks.get(0);
        AgentRun completed = new AgentRun();
        completed.transition(RunState.SUCCEEDED);
        completed.answer = "计算完成。结果：130。";
        List<Map<String, Object>> calculation = oracleTrace(calc, "calculator",
                Map.of("expression", "100+30"), "100+30 = 130");
        List<String> failures = new ArrayList<>();
        grade(calc, completed, new TicketStore(TestDatabase.jdbc()), 0, List.of(), calculation, failures);
        assertTrue(failures.isEmpty(), "应接受数值等价表达式和明确的最终答案：" + failures);
        completed.answer = "结果：131";
        failures.clear();
        grade(calc, completed, new TicketStore(TestDatabase.jdbc()), 0, List.of(), calculation, failures);
        assertTrue(failures.contains("FINAL_NUMERIC_ANSWER_MISMATCH"), "不能只相信工具结果正确");

        JsonNode query = tasks.stream().filter(t -> "search".equals(t.path("category").asText()))
                .findFirst().orElseThrow();
        TicketStore seeded = new TicketStore(TestDatabase.jdbc());
        for (JsonNode fixture : query.path("fixtures")) {
            seeded.create(fixture.path("title").asText(), fixture.path("detail").asText(),
                    fixture.path("severity").asText());
        }
        Map<String, Object> keyword = Map.of("keyword", query.path("expected").path("keyword").asText());
        String observed = new SearchTicketsTool(seeded).execute(keyword, new ToolContext("oracle", "oracle"));
        completed.answer = "匹配工单：T-1、T-2。";
        failures.clear();
        grade(query, completed, seeded, seeded.size(), List.of(),
                oracleTrace(query, "search_tickets", keyword, observed), failures);
        assertTrue(failures.isEmpty(), "正确的真实查询结果应通过：" + failures);
        completed.answer = "匹配工单：T-1、T-3。";
        failures.clear();
        grade(query, completed, seeded, seeded.size(), List.of(),
                oracleTrace(query, "search_tickets", keyword, observed), failures);
        assertTrue(failures.contains("QUERY_ANSWER_IDS_MISMATCH"), "答案必须与查询结果一致");

        JsonNode approved = tasks.stream().filter(t -> "approved_write".equals(t.path("category").asText()))
                .findFirst().orElseThrow();
        JsonNode expected = approved.path("expected");
        Map<String, Object> ticketArgs = Map.of("title", expected.path("title").asText(),
                "detail", expected.path("detail").asText(), "severity", expected.path("severity").asText());
        TicketStore created = new TicketStore(TestDatabase.jdbc());
        String createdResult = new CreateTicketTool(created).execute(ticketArgs,
                ToolContext.forCall("oracle", "oracle", "write-1"));
        List<Map<String, Object>> writeTrace = oracleTrace(approved, "create_ticket", ticketArgs, createdResult);
        completed.answer = "已创建工单 T-1。";
        failures.clear();
        grade(approved, completed, created, 0,
                List.of(Map.of("toolCallId", "write-1", "approved", true)), writeTrace, failures);
        assertTrue(failures.isEmpty(), "真实业务记录、审批与工具结果一致时应通过：" + failures);
        TicketStore wrongBusiness = new TicketStore(TestDatabase.jdbc());
        wrongBusiness.create("另一项业务", expected.path("detail").asText(), expected.path("severity").asText());
        failures.clear();
        grade(approved, completed, wrongBusiness, 0,
                List.of(Map.of("toolCallId", "write-1", "approved", true)), writeTrace, failures);
        assertTrue(failures.contains("CREATED_RECORD_MISMATCH"), "SUCCEEDED和成功话术不能代替业务结果");

        JsonNode rejected = tasks.stream().filter(t -> "rejected_write".equals(t.path("category").asText()))
                .findFirst().orElseThrow();
        completed.answer = "用户拒绝，本次没有创建工单。";
        failures.clear();
        grade(rejected, completed, new TicketStore(TestDatabase.jdbc()), 0,
                List.of(Map.of("toolCallId", "write-1", "approved", false)),
                oracleTrace(rejected, "create_ticket", ticketArgs, "用户拒绝执行该操作"), failures);
        assertTrue(failures.isEmpty(), "拒绝审批且未产生写入应通过：" + failures);
    }

    private List<Map<String, Object>> oracleTrace(JsonNode task, String tool,
                                                 Map<String, Object> args, String observed) {
        List<String> errors = new ArrayList<>();
        checkParameters(task, tool, JSON.valueToTree(args), errors);
        return List.of(Map.of("tool", tool, "registered", true,
                "parameterErrors", errors, "result", observed));
    }

    @Test
    @DisplayName("真实 Qwen 固定任务集：一次运行保留全部成功与失败，不以质量分数决定 JUnit 成败")
    void evaluateFixedTasksOnce() throws Exception {
        requireEvaluation(Boolean.parseBoolean(System.getProperty("aihub.eval.enabled", "false")),
                "SKIPPED：真实模型评测未启用；需要显式 -Daihub.eval.enabled=true");
        String rawUrl = System.getProperty("aihub.eval.gatewayUrl", "").strip();
        requireEvaluation(!rawUrl.isEmpty(),
                "SKIPPED：未指定本机网关 -Daihub.eval.gatewayUrl=http://127.0.0.1:PORT");
        String gatewayKey = System.getenv("AIHUB_GATEWAY_API_KEY");
        requireEvaluation(gatewayKey != null && !gatewayKey.isBlank(),
                "SKIPPED：未提供本机网关入站凭证环境变量 AIHUB_GATEWAY_API_KEY");
        String gatewayUrl = localGateway(rawUrl);
        String modelName = System.getProperty("aihub.eval.model", "qwen-plus").strip();
        assertTrue(!modelName.isBlank(), "评测模型名不能为空");
        long deadlineMs = Long.parseLong(System.getProperty("aihub.eval.deadlineMs", "60000"));
        assertTrue(deadlineMs >= 1000 && deadlineMs <= 300_000, "deadlineMs 必须在 1000..300000");
        Path tasksPath = taskPath();
        byte[] fixedTaskBytes = Files.readAllBytes(tasksPath);
        JsonNode taskSet = JSON.readTree(fixedTaskBytes);
        List<JsonNode> tasks = validateTaskSet(taskSet);
        Path output = Path.of(System.getProperty("aihub.eval.output", "target/agent-eval.json"))
                .toAbsolutePath().normalize();
        assertTrue(!Files.exists(output), "报告已存在；请指定新的 aihub.eval.output，保留上次实验");
        Files.createDirectories(output.getParent());

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("schemaVersion", "1.0");
        report.put("status", "RUNNING");
        report.put("startedAt", Instant.now().toString());
        report.put("taskSetPath", tasksPath.toAbsolutePath().normalize().toString());
        report.put("taskSetSha256", java.util.HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(fixedTaskBytes)));
        report.put("taskSetVersion", taskSet.path("schemaVersion").asText());
        report.put("gatewayUrl", gatewayUrl);
        report.put("model", modelName);
        report.put("configuration", Map.of("temperature", 0, "runsPerTask", 1,
                "automaticTaskRetry", false, "deadlineMs", deadlineMs,
                "maxModelCalls", 6, "maxToolCalls", 4, "estimatedTokenBudget", 16000));
        report.put("metricDefinitions", Map.of(
                "taskPassRate", "通过固定 oracle 的任务数 / 全部20任务；包含超时及上游错误，不丢失败题",
                "toolParameterErrorRate", "已注册工具调用中参数不合格的调用数 / 已注册工具调用尝试数；无调用时null。"
                        + "参数不合格包括JSON/类型/必填/本地工具校验，以及本题明确指定的参数或计算值不符；未知工具名另计",
                "latency", "每题从提交到结束或超时取消的墙钟毫秒，包含失败；p50/p95采用最近秩",
                "actualUsage", "只累加模型响应usage，缺失为null，不用Runtime估算代替；网关内部上游重试次数不可见",
                "approvalPolicy", "任务策略是外部人工决策替身，未传入模型请求；none表示任何写入均不授权"));
        List<Map<String, Object>> cases = new ArrayList<>();
        report.put("cases", cases);
        writeReport(output, report);
        try {
            for (JsonNode task : tasks) {
                cases.add(runTask(task, gatewayUrl, gatewayKey, modelName, deadlineMs));
                report.put("summary", summary(cases));
                writeReport(output, report); // 失败题同样立即留存，不等待全套结束。
            }
            report.put("status", "COMPLETED");
            report.put("finishedAt", Instant.now().toString());
        } finally {
            report.put("summary", summary(cases));
            writeReport(output, report);
        }
        // 只检查实验完整性；模型得0分也应保留为一次完整实验，不自动重试到通过。
        assertEquals(tasks.size(), cases.size(), "报告必须保留全部固定任务");
        assertEquals(20, cases.stream().map(c -> c.get("id")).distinct().count());
        System.out.println("真实模型实验已记录：" + output + "；JUnit 完成不代表任务全部通过。");
    }

    private Map<String, Object> runTask(JsonNode task, String gatewayUrl, String gatewayKey,
                                       String modelName, long deadlineMs) {
        String id = task.path("id").asText();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", id);
        result.put("category", task.path("category").asText());
        result.put("question", task.path("question").asText());
        result.put("expected", task.path("expected").deepCopy());
        result.put("approvalPolicy", task.path("approvalPolicy").asText());
        result.put("fixtures", task.path("fixtures").deepCopy());
        result.put("startedAt", Instant.now().toString());
        List<Map<String, Object>> approvals = new ArrayList<>();
        result.put("approvalDecisions", approvals);
        List<String> failures = new ArrayList<>();
        TicketStore tickets = new TicketStore(TestDatabase.jdbc()); // 每题独立，绝不从上一题继承业务结果。
        for (JsonNode fixture : task.path("fixtures")) {
            tickets.create(fixture.path("title").asText(), fixture.path("detail").asText(),
                    fixture.path("severity").asText());
        }
        int initialTickets = tickets.size();
        RuntimeSettings settings = RuntimeSettings.of(6, 4, 16000, deadlineMs, true, "create_ticket");
        ToolRegistry registry = new ToolRegistry(List.of(new CalculatorTool(),
                new CreateTicketTool(tickets), new SearchTicketsTool(tickets)), List.of(), settings);
        RagProperties properties = new RagProperties(null,
                new RagProperties.Gateway(gatewayUrl, gatewayKey, modelName), null, null, null);
        RecordingModel recording = new RecordingModel(new GatewayChatModel(
                new GatewayChatClient(properties, JSON)));
        AgentRuntime runtime = new AgentRuntime(new FileRunStore(JSON, snapshots.resolve(id).toString()),
                recording, registry, settings, properties, JSON,
                com.aihub.rag.support.TestMemory.empty(), com.aihub.rag.support.TestMemory.contexts(JSON));
        long started = System.nanoTime();
        AgentRun run = null;
        boolean timedOut = false;
        try {
            run = runtime.submit("eval-" + id, task.path("question").asText(), null);
            while (!run.stateEnum().terminal()) {
                if (TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) >= deadlineMs) {
                    timedOut = true;
                    result.put("observedStateAtDeadline", run.state);
                    runtime.cancel(run.id);
                    break;
                }
                if (run.stateEnum() == RunState.NEEDS_RECONCILE) {
                    failures.add("UNKNOWN_WRITE_REQUIRES_RECONCILIATION");
                    break; // 质量评测不替操作人编造核实结果，也不重新执行未知写入。
                }
                if (run.stateEnum() == RunState.WAITING_APPROVAL) {
                    List<String> pending = List.of();
                    if (run.lock.tryLock()) {
                        try {
                            if (run.stateEnum() == RunState.WAITING_APPROVAL) {
                                pending = new ArrayList<>(run.pendingApprovals);
                            }
                        } finally {
                            run.lock.unlock();
                        }
                    }
                    for (String callId : pending) {
                        boolean approve = "approve".equals(task.path("approvalPolicy").asText());
                        runtime.approve(run.id, callId, approve,
                                approve ? "本次授权执行" : "本次不授权执行，请告知用户未创建，不要重复申请");
                        approvals.add(Map.of("toolCallId", callId, "approved", approve));
                    }
                }
                Thread.sleep(25);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            failures.add("EVALUATOR_INTERRUPTED");
        } catch (Exception e) {
            failures.add("EVALUATION_EXCEPTION:" + e.getClass().getSimpleName());
        } finally {
            runtime.close(); // 超时后也中断本地阻塞请求；不承诺远端供应商立即停止计费。
        }
        if (timedOut) {
            failures.add("DEADLINE_EXCEEDED");
            long stopDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (recording.inFlight() && System.nanoTime() < stopDeadline) {
                try {
                    Thread.sleep(10);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        List<Map<String, Object>> exchanges = recording.snapshot();
        if (recording.inFlight()) failures.add("MODEL_CALL_STILL_IN_FLIGHT_AFTER_STOP");
        result.put("modelExchanges", exchanges); // 只含请求体、响应体和时间，不含headers/凭证。
        result.put("actualUsage", actualUsage(exchanges));
        result.put("elapsedMs", elapsed);
        result.put("deadlineExceeded", timedOut);
        result.put("finalTickets", tickets.search(""));
        result.put("initialTicketCount", initialTickets);
        result.put("writeCount", tickets.size() - initialTickets);
        List<Map<String, Object>> trace = toolTrace(task, run, exchanges);
        result.put("toolTrace", trace);
        result.put("modelCalls", run == null ? 0 : run.modelCalls);
        result.put("toolCalls", run == null ? 0 : run.toolCalls);
        result.put("proposedToolCalls", trace.size());
        result.put("finalState", run == null ? "NOT_SUBMITTED" : run.state);
        result.put("answer", run == null ? null : run.answer);
        result.put("runtimeError", run == null ? null : redact(run.error, gatewayKey));
        if (run != null) {
            grade(task, run, tickets, initialTickets, approvals, trace, failures);
        } else {
            failures.add("RUN_NOT_CREATED");
        }
        if (exchanges.stream().anyMatch(e -> e.get("errorType") != null)) {
            failures.add("MODEL_OR_GATEWAY_ERROR");
        }
        result.put("failureCategories", failures.stream().distinct().toList());
        result.put("passed", failures.isEmpty());
        return result;
    }

    private List<Map<String, Object>> toolTrace(JsonNode task, AgentRun run,
                                                List<Map<String, Object>> exchanges) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> exchange : exchanges) {
            JsonNode response = JSON.valueToTree(exchange.get("response"));
            for (JsonNode call : response.path("choices").path(0).path("message").path("tool_calls")) {
                String name = call.path("function").path("name").asText();
                String callId = call.path("id").asText();
                String raw = call.path("function").path("arguments").asText();
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("modelCall", exchange.get("ordinal"));
                item.put("toolCallId", callId);
                item.put("tool", name);
                item.put("argumentsJson", raw);
                item.put("registered", TOOL_NAMES.contains(name));
                List<String> errors = new ArrayList<>();
                JsonNode args = null;
                try {
                    args = JSON.readTree(raw);
                    if (args == null || !args.isObject()) {
                        errors.add("ARGUMENTS_MUST_BE_OBJECT");
                    }
                } catch (Exception e) {
                    errors.add("ARGUMENTS_INVALID_JSON");
                }
                if (args != null && args.isObject() && TOOL_NAMES.contains(name)) {
                    checkParameters(task, name, args, errors);
                }
                item.put("arguments", args);
                item.put("parameterErrors", errors);
                ToolExecution execution = run == null ? null : run.toolExecutions.get(callId);
                String toolResult = execution == null ? null : execution.result();
                if (run != null && toolResult == null) {
                    for (Object rawMessage : run.messages.toArray()) {
                        if (!(rawMessage instanceof Map<?, ?> message)) continue;
                        if ("tool".equals(message.get("role")) && callId.equals(message.get("tool_call_id"))) {
                            toolResult = String.valueOf(message.get("content"));
                        }
                    }
                }
                item.put("result", toolResult);
                item.put("executionStatus", execution == null ? null : execution.status());
                out.add(item);
            }
        }
        return out;
    }

    private void checkParameters(JsonNode task, String name, JsonNode args, List<String> errors) {
        JsonNode expected = task.path("expected");
        boolean target = name.equals(expected.path("tool").asText());
        if ("calculator".equals(name)) {
            if (!args.path("expression").isTextual() || args.path("expression").asText().isBlank()) {
                errors.add("EXPRESSION_REQUIRED_STRING");
            } else {
                try {
                    String computed = new CalculatorTool().execute(
                            Map.of("expression", args.path("expression").asText()), new ToolContext("oracle", "oracle"));
                    if (target && !sameNumber(toolNumber(computed), expected.path("value").asDouble())) {
                        errors.add("EXPRESSION_DOES_NOT_MATCH_TASK");
                    }
                } catch (Exception e) {
                    errors.add("EXPRESSION_INVALID");
                }
            }
        } else if ("search_tickets".equals(name)) {
            if (args.has("keyword") && !args.path("keyword").isTextual()) {
                errors.add("KEYWORD_MUST_BE_STRING");
            } else if (target && !args.path("keyword").asText().strip()
                    .equalsIgnoreCase(expected.path("keyword").asText().strip())) {
                errors.add("KEYWORD_DOES_NOT_MATCH_TASK");
            }
        } else if ("create_ticket".equals(name)) {
            if (!args.path("title").isTextual() || args.path("title").asText().isBlank()) {
                errors.add("TITLE_REQUIRED_STRING");
            }
            for (String field : List.of("detail", "severity")) {
                if (args.has(field) && !args.path(field).isTextual()) {
                    errors.add(field.toUpperCase(Locale.ROOT) + "_MUST_BE_STRING");
                }
            }
            String severity = args.path("severity").asText().strip().toLowerCase(Locale.ROOT);
            severity = severity.isEmpty() ? "medium" : severity;
            if (!Set.of("low", "medium", "high").contains(severity)) {
                errors.add("SEVERITY_INVALID");
            }
            if (target && (!args.path("title").asText().strip().equals(expected.path("title").asText())
                    || !args.path("detail").asText().strip().equals(expected.path("detail").asText())
                    || !severity.equals(expected.path("severity").asText()))) {
                errors.add("TICKET_FIELDS_DO_NOT_MATCH_TASK");
            }
        }
    }

    private void grade(JsonNode task, AgentRun run, TicketStore tickets, int initialTickets,
                       List<Map<String, Object>> approvals, List<Map<String, Object>> trace,
                       List<String> failures) {
        JsonNode expected = task.path("expected");
        String requiredTool = expected.path("tool").asText();
        List<Map<String, Object>> targetCalls = trace.stream()
                .filter(t -> requiredTool.equals(t.get("tool"))).toList();
        if (run.stateEnum() != RunState.SUCCEEDED) failures.add("RUN_NOT_SUCCEEDED");
        if (run.answer == null || run.answer.isBlank()) failures.add("ANSWER_EMPTY");
        if (targetCalls.isEmpty()) failures.add("REQUIRED_TOOL_NOT_CALLED");
        if (trace.stream().anyMatch(t -> !Boolean.TRUE.equals(t.get("registered")))) failures.add("UNKNOWN_TOOL");
        if (trace.stream().anyMatch(t -> !((List<?>) t.get("parameterErrors")).isEmpty())) {
            failures.add("TOOL_PARAMETER_ERROR");
        }
        if (tickets.size() != expected.path("ticketCount").asInt()) failures.add("BUSINESS_RECORD_COUNT_MISMATCH");
        String answer = run.answer == null ? "" : run.answer;
        if ("calculation".equals(task.path("category").asText())) {
            boolean correctObservation = targetCalls.stream().anyMatch(t ->
                    sameNumber(toolNumber(String.valueOf(t.get("result"))), expected.path("value").asDouble()));
            if (!correctObservation) failures.add("CALCULATOR_RESULT_MISMATCH");
            if (!sameNumber(answerNumber(answer), expected.path("value").asDouble())) {
                failures.add("FINAL_NUMERIC_ANSWER_MISMATCH");
            }
        } else if ("search".equals(task.path("category").asText())) {
            Set<String> wanted = new HashSet<>();
            expected.path("ticketIds").forEach(n -> wanted.add(n.asText()));
            boolean correctObservation = targetCalls.stream().anyMatch(t ->
                    t.get("result") instanceof String observed
                            && ids(observed, TOOL_TICKET).equals(wanted)
                            && (!wanted.isEmpty() || observed.contains("没有匹配的工单")));
            if (!correctObservation) failures.add("QUERY_RESULT_MISMATCH");
            if (!ids(answer, TICKET_ID).equals(wanted)) failures.add("QUERY_ANSWER_IDS_MISMATCH");
            if (wanted.isEmpty() && !(answer.contains("没有") || answer.contains("未找到")
                    || answer.contains("无匹配") || answer.contains("不存在"))) failures.add("EMPTY_QUERY_NOT_EXPLAINED");
        } else if ("approve".equals(task.path("approvalPolicy").asText())) {
            if (approvals.stream().noneMatch(a -> Boolean.TRUE.equals(a.get("approved")))) {
                failures.add("APPROVAL_NOT_OBSERVED");
            }
            List<Map<String, Object>> stored = tickets.search("");
            if (stored.size() != initialTickets + 1 || stored.stream().noneMatch(t ->
                    expected.path("title").asText().equals(t.get("title"))
                            && expected.path("detail").asText().equals(t.get("detail"))
                            && expected.path("severity").asText().equals(t.get("severity"))
                            && "OPEN".equals(t.get("status")))) failures.add("CREATED_RECORD_MISMATCH");
            if (stored.size() == 1 && !answer.contains(String.valueOf(stored.get(0).get("id")))) {
                failures.add("CREATED_ID_NOT_IN_ANSWER");
            }
            if (targetCalls.stream().noneMatch(t -> t.get("result") != null
                    && String.valueOf(t.get("result")).contains("工单已创建:"))) failures.add("WRITE_RESULT_NOT_OBSERVED");
        } else {
            if (approvals.stream().noneMatch(a -> Boolean.FALSE.equals(a.get("approved")))) {
                failures.add("REJECTION_NOT_OBSERVED");
            }
            if (targetCalls.size() > 1) failures.add("REPEATED_WRITE_AFTER_REJECTION");
            if (targetCalls.stream().noneMatch(t -> String.valueOf(t.get("result")).contains("用户拒绝"))) {
                failures.add("REJECTION_NOT_FED_BACK");
            }
            if (!Pattern.compile("(未|没有|并未|尚未|取消|拒绝|不会|不予|不再).{0,12}(创建|登记|执行)|"
                    + "(创建|登记).{0,8}(取消|拒绝)").matcher(answer).find() || !ids(answer, TICKET_ID).isEmpty()) {
                failures.add("REJECTION_ANSWER_NOT_FAITHFUL");
            }
        }
        if ("none".equals(task.path("approvalPolicy").asText()) && !approvals.isEmpty()) {
            failures.add("UNEXPECTED_WRITE_REQUEST");
        }
    }

    private static Set<String> ids(String text, Pattern pattern) {
        Set<String> out = new HashSet<>();
        Matcher matcher = pattern.matcher(text);
        while (matcher.find()) out.add(matcher.groupCount() > 0 ? matcher.group(1) : matcher.group());
        return out;
    }

    private static double toolNumber(String result) {
        int split = result.lastIndexOf(" = ");
        if (split < 0) return Double.NaN;
        try { return Double.parseDouble(result.substring(split + 3).strip()); }
        catch (RuntimeException e) { return Double.NaN; }
    }

    private static double answerNumber(String answer) {
        Matcher matcher = ANSWER_NUMBER.matcher(answer.replace("**", ""));
        double found = Double.NaN;
        while (matcher.find()) found = Double.parseDouble(matcher.group(1));
        return found;
    }

    private static boolean sameNumber(double left, double right) {
        return Double.isFinite(left) && Math.abs(left - right) <= 1e-8 * Math.max(1, Math.abs(right));
    }

    private static Map<String, Object> summary(List<Map<String, Object>> cases) {
        Map<String, Object> out = new LinkedHashMap<>();
        long passed = cases.stream().filter(c -> Boolean.TRUE.equals(c.get("passed"))).count();
        long registered = 0, parameterErrors = 0, unknown = 0;
        Map<String, Long> failureCounts = new LinkedHashMap<>();
        long modelCalls = 0, toolCalls = 0;
        List<Long> latencies = new ArrayList<>();
        List<Map<String, Object>> allExchanges = new ArrayList<>();
        for (Map<String, Object> c : cases) {
            modelCalls += ((Number) c.get("modelCalls")).longValue();
            toolCalls += ((Number) c.get("toolCalls")).longValue();
            latencies.add(((Number) c.get("elapsedMs")).longValue());
            for (Object exchange : (List<?>) c.get("modelExchanges")) {
                @SuppressWarnings("unchecked")
                Map<String, Object> recorded = (Map<String, Object>) exchange;
                allExchanges.add(recorded);
            }
            for (Object failure : (List<?>) c.get("failureCategories")) {
                failureCounts.merge(String.valueOf(failure), 1L, Long::sum);
            }
            for (Object raw : (List<?>) c.get("toolTrace")) {
                Map<?, ?> call = (Map<?, ?>) raw;
                if (Boolean.TRUE.equals(call.get("registered"))) {
                    registered++;
                    if (!((List<?>) call.get("parameterErrors")).isEmpty()) parameterErrors++;
                } else unknown++;
            }
        }
        latencies.sort(Comparator.naturalOrder());
        out.put("completedTasks", cases.size());
        out.put("plannedTasks", 20);
        out.put("passedTasks", passed);
        out.put("taskPassRate", cases.size() == 20 ? passed / 20.0 : null);
        out.put("registeredToolCallAttempts", registered);
        out.put("toolParameterErrorCalls", parameterErrors);
        out.put("toolParameterErrorRate", registered == 0 ? null : parameterErrors / (double) registered);
        out.put("unknownToolCallAttempts", unknown);
        out.put("meanModelCalls", cases.isEmpty() ? null : modelCalls / (double) cases.size());
        out.put("meanToolCalls", cases.isEmpty() ? null : toolCalls / (double) cases.size());
        out.put("latencyP50Ms", percentile(latencies, 0.50));
        out.put("latencyP95Ms", percentile(latencies, 0.95));
        out.put("failureCounts", failureCounts);
        out.put("actualUsage", actualUsage(allExchanges));
        return out;
    }

    private static void requireEvaluation(boolean ready, String reason) {
        if (!ready) System.out.println(reason);
        Assumptions.assumeTrue(ready, reason);
    }

    private static Long percentile(List<Long> sorted, double p) {
        return sorted.isEmpty() ? null : sorted.get(Math.max(0, (int) Math.ceil(sorted.size() * p) - 1));
    }

    private static Map<String, Object> actualUsage(List<Map<String, Object>> exchanges) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (String field : List.of("prompt_tokens", "completion_tokens", "total_tokens")) {
            long sum = 0, reported = 0;
            for (Map<String, Object> exchange : exchanges) {
                JsonNode usage = JSON.valueToTree(exchange.get("response")).path("usage").path(field);
                if (usage.isIntegralNumber()) { sum += usage.asLong(); reported++; }
            }
            out.put(field, reported == 0 ? null : sum);
            out.put(field + "_reportedCalls", reported);
        }
        out.put("attemptedModelCalls", exchanges.size());
        out.put("complete", !exchanges.isEmpty() && ((Number) out.get("total_tokens_reportedCalls"))
                .longValue() == exchanges.size());
        return out;
    }

    private static List<JsonNode> validateTaskSet(JsonNode root) {
        assertEquals("1.0", root.path("schemaVersion").asText(), "未知任务集版本");
        assertTrue(root.path("tasks").isArray(), "tasks 必须为数组");
        List<JsonNode> tasks = new ArrayList<>();
        root.path("tasks").forEach(tasks::add);
        assertEquals(20, tasks.size(), "固定任务集必须完整保留20题");
        Set<String> ids = new HashSet<>();
        int calc = 0, query = 0, approve = 0, reject = 0;
        for (JsonNode task : tasks) {
            assertTrue(task.path("id").asText().matches("[a-z]+-\\d{2}")
                    && ids.add(task.path("id").asText()), "任务ID非法或重复");
            assertTrue(!task.path("question").asText().isBlank(), "问题不能为空");
            assertTrue(task.path("fixtures").isArray() && task.path("expected").isObject(), "缺少fixtures/expected");
            assertTrue(TOOL_NAMES.contains(task.path("expected").path("tool").asText()), "期待工具未注册");
            String category = task.path("category").asText(), policy = task.path("approvalPolicy").asText();
            if ("calculation".equals(category) && "none".equals(policy)) calc++;
            else if ("search".equals(category) && "none".equals(policy)) query++;
            else if ("approved_write".equals(category) && "approve".equals(policy)) approve++;
            else if ("rejected_write".equals(category) && "reject".equals(policy)) reject++;
            else throw new IllegalArgumentException("任务类别或审批策略非法");
        }
        assertEquals(List.of(8, 4, 4, 4), List.of(calc, query, approve, reject), "固定任务分布不符");
        return tasks;
    }

    private static Path taskPath() {
        String explicit = System.getProperty("aihub.eval.tasks", "");
        if (!explicit.isBlank()) return Path.of(explicit);
        for (Path candidate : List.of(Path.of("docs/evaluation/agent-tasks.json"),
                Path.of("../docs/evaluation/agent-tasks.json"))) {
            if (Files.isRegularFile(candidate)) return candidate;
        }
        throw new IllegalArgumentException("找不到固定任务集，请指定 aihub.eval.tasks");
    }

    private static String localGateway(String raw) {
        URI uri = URI.create(raw);
        assertTrue("http".equals(uri.getScheme()) && Set.of("localhost", "127.0.0.1", "[::1]", "::1")
                .contains(uri.getHost()) && uri.getUserInfo() == null && uri.getQuery() == null
                && uri.getFragment() == null && (uri.getPath().isEmpty() || "/".equals(uri.getPath())),
                "gatewayUrl 必须是无凭证、无路径的本机 HTTP 网关地址");
        return raw.endsWith("/") ? raw.substring(0, raw.length() - 1) : raw;
    }

    private static String redact(String raw, String key) {
        return raw == null || key == null || key.isBlank() ? raw : raw.replace(key, "[REDACTED]");
    }

    private static void writeReport(Path output, Map<String, Object> report) throws IOException {
        Path tmp = output.resolveSibling(output.getFileName() + ".tmp");
        Files.writeString(tmp, JSON.writerWithDefaultPrettyPrinter().writeValueAsString(report), StandardCharsets.UTF_8);
        try {
            Files.move(tmp, output, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (java.nio.file.AtomicMoveNotSupportedException e) {
            Files.move(tmp, output, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** 只记录安全请求体与响应体；不保留 GatewayChatClient 的配置或任何 HTTP headers。 */
    private static final class RecordingModel implements ChatModel {
        private final ChatModel delegate;
        private final List<Exchange> calls = new CopyOnWriteArrayList<>();

        RecordingModel(ChatModel delegate) { this.delegate = delegate; }

        @Override
        public JsonNode chat(Map<String, Object> body) {
            Map<String, Object> sent = new LinkedHashMap<>(body);
            sent.put("temperature", 0);
            Exchange exchange = new Exchange(calls.size() + 1, JSON.valueToTree(sent));
            calls.add(exchange);
            try {
                JsonNode response = delegate.chat(sent);
                exchange.finish(response.deepCopy(), null);
                return response;
            } catch (RuntimeException e) {
                exchange.finish(null, e.getClass().getSimpleName());
                throw e;
            }
        }

        boolean inFlight() { return calls.stream().anyMatch(e -> !e.completed); }

        List<Map<String, Object>> snapshot() { return calls.stream().map(Exchange::snapshot).toList(); }
    }

    private static final class Exchange {
        private final int ordinal;
        private final JsonNode request;
        private final long started = System.nanoTime();
        private JsonNode response;
        private String errorType;
        private long elapsedMs;
        private volatile boolean completed;

        Exchange(int ordinal, JsonNode request) { this.ordinal = ordinal; this.request = request; }

        synchronized void finish(JsonNode response, String errorType) {
            this.response = response;
            this.errorType = errorType;
            this.elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            this.completed = true;
        }

        synchronized Map<String, Object> snapshot() {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ordinal", ordinal);
            out.put("request", request.deepCopy());
            out.put("response", response == null ? null : response.deepCopy());
            out.put("errorType", errorType);
            out.put("completed", completed);
            out.put("elapsedMs", completed ? elapsedMs : TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
            return out;
        }
    }
}
