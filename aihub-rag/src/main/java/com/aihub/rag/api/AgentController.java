package com.aihub.rag.api;

import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import com.aihub.rag.agent.AgentService;
import com.aihub.rag.store.InMemoryRagStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.http.ResponseEntity;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * Agent API：POST /v1/agent/chat
 *
 * <ul>
 *   <li>stream=false（默认）：JSON 返回 {conversationId, answer, trace}——trace 含每轮工具调用明细</li>
 *   <li>stream=true：SSE——event:tool_call / event:tool_result 逐轮推送，最后 event:answer + data:[DONE]</li>
 * </ul>
 */
@RestController
@RequestMapping("/v1/agent")
public class AgentController {

    private final AgentService agentService;
    private final InMemoryRagStore store;
    private final ObjectMapper objectMapper;

    private final ExecutorService sseExecutor = Executors.newFixedThreadPool(8, r -> {
        Thread t = new Thread(r, "agent-sse");
        t.setDaemon(true);
        return t;
    });

    public AgentController(AgentService agentService, InMemoryRagStore store, ObjectMapper objectMapper) {
        this.agentService = agentService;
        this.store = store;
        this.objectMapper = objectMapper;
    }

    public record AgentChatReq(String kbId, String question, String conversationId, Boolean stream) {
    }

    @PostMapping("/chat")
    public Object chat(@RequestBody AgentChatReq req) {
        if (req.kbId() == null || req.kbId().isBlank()) {
            throw new IllegalArgumentException("kbId 不能为空");
        }
        if (req.question() == null || req.question().isBlank()) {
            throw new IllegalArgumentException("question 不能为空");
        }
        store.kb(req.kbId()).orElseThrow(() -> new IllegalArgumentException("知识库不存在: " + req.kbId()));
        if (Boolean.TRUE.equals(req.stream())) {
            SseEmitter emitter = new SseEmitter(0L);
            emitter.onTimeout(emitter::complete);
            emitter.onError(emitter::completeWithError);
            sseExecutor.execute(() -> {
                try {
                    AgentService.AgentResult result = agentService.chat(
                            req.kbId(), req.question(), req.conversationId(),
                            step -> {
                                try {
                                    emitter.send(SseEmitter.event().name("tool_call").data(toJson(step)));
                                    emitter.send(SseEmitter.event().name("tool_result").data(toJson(step)));
                                } catch (Exception e) {
                                    throw new IllegalStateException(e);
                                }
                            });
                    emitter.send(SseEmitter.event().name("answer").data(toJson(result)));
                    emitter.send(SseEmitter.event().data("[DONE]"));
                    emitter.complete();
                } catch (Exception e) {
                    emitter.completeWithError(e);
                }
            });
            return emitter;
        }
        return agentService.chat(req.kbId(), req.question(), req.conversationId(), null);
    }

    private String toJson(Object o) {
        try {
            return objectMapper.writeValueAsString(o);
        } catch (Exception e) {
            throw new IllegalStateException("Agent 事件序列化失败", e);
        }
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Object> invalidRequest(IllegalArgumentException error) {
        return ResponseEntity.badRequest().body(Map.of("error", error.getMessage()));
    }

    @PreDestroy
    public void close() {
        sseExecutor.shutdownNow();
    }
}
