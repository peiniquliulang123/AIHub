package com.aihub.rag.runtime;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import com.aihub.rag.store.InMemoryRagStore;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * Agent Runtime HTTP API。
 *
 * <pre>
 *   GET  /v1/runtime/tools                 当前可用工具与审批要求
 *   POST /v1/runtime/runs                  提交任务 -> 202 + 运行快照
 *   GET  /v1/runtime/runs                  运行列表（倒序）
 *   GET  /v1/runtime/runs/{id}             运行快照
 *   GET  /v1/runtime/runs/{id}/events      SSE 事件重放（after / Last-Event-ID）
 *   POST /v1/runtime/runs/{id}/approve     审批待执行的工具调用
 *   POST /v1/runtime/runs/{id}/cancel      取消
 *   POST /v1/runtime/runs/{id}/resume      从检查点恢复
 *   POST /v1/runtime/runs/{id}/reconcile   记录人工核实结果，随后显式 resume
 * </pre>
 *
 * <p>与同步的 {@code /v1/agent/chat} 的区别：这里提交即返回，执行过程通过状态与事件观察，
 * 因此可以审批、可以取消、可以在进程重启后恢复。
 */
@RestController
@RequestMapping("/v1/runtime")
public class RuntimeController {

    private static final Logger log = LoggerFactory.getLogger(RuntimeController.class);
    private static final long SSE_TIMEOUT_MS = 300_000L;
    private static final long POLL_MS = 50L;

    private final AgentRuntime runtime;
    private final RuntimeSettings settings;
    private final ToolRegistry registry;
    private final InMemoryRagStore store;

    private final ExecutorService sse = Executors.newFixedThreadPool(4, r -> {
        Thread t = new Thread(r, "runtime-sse");
        t.setDaemon(true);
        return t;
    });

    public RuntimeController(AgentRuntime runtime, RuntimeSettings settings,
                             ToolRegistry registry, InMemoryRagStore store) {
        this.runtime = runtime;
        this.settings = settings;
        this.registry = registry;
        this.store = store;
    }

    public record SubmitReq(String kbId, String question, String conversationId) {
    }

    public record ApproveReq(String toolCallId, Boolean approved, String note) {
    }

    public record ReconcileReq(String toolCallId, String result) {
    }

    // ---------------------------------------------------------------- 提交与查询

    @PostMapping("/runs")
    public ResponseEntity<RunView> submit(@RequestBody SubmitReq req) {
        if (req.kbId() == null || req.kbId().isBlank()) {
            throw new IllegalArgumentException("kbId 不能为空");
        }
        if (req.question() == null || req.question().isBlank()) {
            throw new IllegalArgumentException("question 不能为空");
        }
        store.kb(req.kbId()).orElseThrow(() -> new IllegalArgumentException("知识库不存在: " + req.kbId()));
        AgentRun run = runtime.submit(req.kbId(), req.question(), req.conversationId());
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(RunView.of(run, settings));
    }

    @GetMapping("/runs")
    public List<RunView> list() {
        return runtime.list().stream().map(r -> RunView.of(r, settings)).toList();
    }

    @GetMapping("/runs/{id}")
    public RunView get(@PathVariable String id) {
        return RunView.of(runtime.get(id), settings);
    }

    @GetMapping("/tools")
    public List<Map<String, Object>> tools() {
        List<Map<String, Object>> out = new ArrayList<>();
        registry.resolve().forEach((name, tool) -> {
            ToolSpec spec = tool.spec();
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", name);
            item.put("description", spec.description());
            item.put("sideEffect", spec.sideEffect());
            item.put("approvalRequired", registry.needsApproval(spec));
            item.put("parameters", spec.parameters());
            out.add(item);
        });
        return out;
    }

    // ---------------------------------------------------------------- 审批 / 取消 / 恢复

    @PostMapping("/runs/{id}/approve")
    public RunView approve(@PathVariable String id, @RequestBody ApproveReq req) {
        if (req.toolCallId() == null || req.toolCallId().isBlank()) {
            throw new IllegalArgumentException("toolCallId 不能为空");
        }
        if (req.approved() == null) {
            throw new IllegalArgumentException("approved 不能为空");
        }
        return RunView.of(runtime.approve(id, req.toolCallId(), req.approved(), req.note()), settings);
    }

    @PostMapping("/runs/{id}/cancel")
    public RunView cancel(@PathVariable String id) {
        return RunView.of(runtime.cancel(id), settings);
    }

    @PostMapping("/runs/{id}/resume")
    public RunView resume(@PathVariable String id) {
        return RunView.of(runtime.resume(id), settings);
    }

    /** 人工提交已核查的业务结果；记录后仍需显式 resume，不自动触发任何写操作。 */
    @PostMapping("/runs/{id}/reconcile")
    public RunView reconcile(@PathVariable String id, @RequestBody ReconcileReq req) {
        return RunView.of(runtime.reconcile(id, req.toolCallId(), req.result()), settings);
    }

    // ---------------------------------------------------------------- 事件流

    @GetMapping(value = "/runs/{id}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter events(@PathVariable String id,
                             @RequestParam(defaultValue = "0") long after,
                             @RequestHeader(value = "Last-Event-ID", required = false) String lastEventId) {
        AgentRun run = runtime.get(id);
        long from = Math.max(after, parseLong(lastEventId));
        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);
        emitter.onTimeout(emitter::complete);
        emitter.onError(t -> log.debug("runtime sse closed: {}", t.getMessage()));
        sse.execute(() -> pump(run, from, emitter));
        return emitter;
    }

    private void pump(AgentRun run, long from, SseEmitter emitter) {
        long cursor = from;
        try {
            while (true) {
                List<RunEvent> batch = run.eventsAfter(cursor);
                for (RunEvent event : batch) {
                    emitter.send(SseEmitter.event()
                            .id(String.valueOf(event.seq()))
                            .name(event.type())
                            .data(event));
                    cursor = event.seq();
                }
                if (run.stateEnum().terminal() && batch.isEmpty()) {
                    break;
                }
                Thread.sleep(POLL_MS);
            }
            emitter.send(SseEmitter.event().data("[DONE]"));
            emitter.complete();
        } catch (Exception e) {
            // 客户端断开是常态，不作为服务端错误日志
            emitter.completeWithError(e);
        }
    }

    private static long parseLong(String raw) {
        if (raw == null || raw.isBlank()) {
            return 0L;
        }
        try {
            return Long.parseLong(raw.strip());
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    // ---------------------------------------------------------------- 错误映射

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, Object>> badRequest(IllegalArgumentException e) {
        return ResponseEntity.badRequest().body(Map.of("error", String.valueOf(e.getMessage())));
    }

    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<Map<String, Object>> conflict(IllegalStateException e) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(Map.of("error", String.valueOf(e.getMessage())));
    }

    @PreDestroy
    public void close() {
        sse.shutdownNow();
    }
}
