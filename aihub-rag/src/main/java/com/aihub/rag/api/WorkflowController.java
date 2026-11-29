package com.aihub.rag.api;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import com.aihub.rag.workflow.DslParser;
import com.aihub.rag.workflow.NodeExecutor;
import com.aihub.rag.workflow.WorkflowDsl;
import com.aihub.rag.workflow.WorkflowEngine;
import com.aihub.rag.workflow.WorkflowRun;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.http.ResponseEntity;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import jakarta.annotation.PreDestroy;

/**
 * 工作流 API：
 * <pre>
 *   POST /v1/workflow/validate        DSL 静态校验（返回错误列表）
 *   POST /v1/workflow/run             提交运行 {dsl, inputs}（异步），返回 runId
 *   GET  /v1/workflow/runs/{runId}    运行状态与节点明细
 *   POST /v1/workflow/runs/{runId}/resume  断点恢复（保留 SUCCEEDED，重跑其余）
 * </pre>
 */
@RestController
@RequestMapping("/v1/workflow")
public class WorkflowController {

    private final WorkflowEngine engine;
    private final Set<String> allowedTypes;
    private final ObjectMapper objectMapper;
    private final java.util.concurrent.ExecutorService eventStreams = java.util.concurrent.Executors.newFixedThreadPool(4, r -> {
        Thread thread = new Thread(r, "workflow-events");
        thread.setDaemon(true);
        return thread;
    });

    public WorkflowController(WorkflowEngine engine, List<NodeExecutor> executors,
                              ObjectMapper objectMapper) {
        this.engine = engine;
        this.objectMapper = objectMapper;
        this.allowedTypes = executors.stream().map(NodeExecutor::type)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        this.allowedTypes.add("condition"); // 引擎特殊处理，无执行器
    }

    public record RunReq(WorkflowDsl dsl, Map<String, Object> inputs) {
    }

    @PostMapping("/validate")
    public ResponseEntity<Object> validate(@RequestBody JsonNode body) {
        try {
            WorkflowDsl dsl = DslParser.parse(body.path("dsl"), allowedTypes);
            List<String> errors = DslParser.validate(dsl, allowedTypes);
            return ResponseEntity.ok(errors.isEmpty()
                    ? Map.of("valid", true) : Map.of("valid", false, "errors", errors));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.ok(Map.of("valid", false, "errors", List.of(e.getMessage())));
        }
    }

    @PostMapping("/run")
    public ResponseEntity<Object> run(@RequestBody RunReq req) {
        if (req.dsl() == null) {
            throw new IllegalArgumentException("dsl 不能为空");
        }
        // 先静态校验再入库
        WorkflowDsl dsl = DslParser.parse(objectMapper.valueToTree(req.dsl()), allowedTypes);
        WorkflowRun run = engine.start(dsl,
                req.inputs() == null ? Map.of() : req.inputs());
        return ResponseEntity.accepted().body(Map.of("runId", run.id(), "status", run.status()));
    }

    @GetMapping("/runs/{runId}")
    public WorkflowRun.Snapshot get(@PathVariable String runId) {
        return engine.get(runId).snapshot();
    }

    @PostMapping("/runs/{runId}/resume")
    public WorkflowRun.Snapshot resume(@PathVariable String runId) {
        return engine.resume(runId).snapshot();
    }

    /** 从持久化运行事件重放，允许重启或流程完成后订阅；Last-Event-ID 支持断线续读。 */
    @GetMapping(value = "/runs/{runId}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter events(@PathVariable String runId,
                             @RequestParam(defaultValue = "0") long after,
                             @RequestHeader(value = "Last-Event-ID", required = false) Long lastEventId) {
        WorkflowRun run = engine.get(runId);
        long cursor = lastEventId == null ? after : Math.max(after, lastEventId);
        if (cursor < 0) {
            throw new IllegalArgumentException("事件游标不能小于 0");
        }
        SseEmitter emitter = new SseEmitter(300_000L);
        java.util.concurrent.atomic.AtomicBoolean open = new java.util.concurrent.atomic.AtomicBoolean(true);
        emitter.onCompletion(() -> open.set(false));
        emitter.onTimeout(() -> { open.set(false); emitter.complete(); });
        emitter.onError(t -> open.set(false));
        eventStreams.execute(() -> {
            long sequence = cursor;
            try {
                while (open.get()) {
                    List<WorkflowRun.Event> events = run.eventsAfter(sequence);
                    for (WorkflowRun.Event event : events) {
                        emitter.send(SseEmitter.event().id(Long.toString(event.sequence()))
                                .name(event.type()).data(event));
                        sequence = event.sequence();
                    }
                    if (!WorkflowRun.RUNNING.equals(run.status()) && run.eventsAfter(sequence).isEmpty()) {
                        emitter.send(SseEmitter.event().data("[DONE]"));
                        emitter.complete();
                        return;
                    }
                    Thread.sleep(50);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                emitter.completeWithError(e);
            } catch (Exception e) {
                emitter.completeWithError(e);
            }
        });
        return emitter;
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Object> invalid(IllegalArgumentException error) {
        return ResponseEntity.badRequest().body(Map.of("error", error.getMessage()));
    }

    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<Object> conflict(IllegalStateException error) {
        return ResponseEntity.status(409).body(Map.of("error", error.getMessage()));
    }

    @PreDestroy
    public void close() {
        eventStreams.shutdownNow();
    }
}
