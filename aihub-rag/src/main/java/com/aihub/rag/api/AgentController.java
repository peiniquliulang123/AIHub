package com.aihub.rag.api;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import com.aihub.rag.agent.AgentService;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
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

    private final ExecutorService sseExecutor = Executors.newFixedThreadPool(8, r -> {
        Thread t = new Thread(r, "agent-sse");
        t.setDaemon(true);
        return t;
    });

    public AgentController(AgentService agentService) {
        this.agentService = agentService;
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
                                    // 工具结果预览随 tool_result 事件补发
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
            return new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(o);
        } catch (Exception e) {
            return "{}";
        }
    }
}
