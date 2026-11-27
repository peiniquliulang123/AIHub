package com.aihub.rag.api;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import com.aihub.rag.chat.RagChatService;
import com.aihub.rag.store.InMemoryRagStore;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 知识库对话 API：POST /v1/kb/{kbId}/chat
 *
 * <ul>
 *   <li>stream=false（默认）：JSON 返回 {answer, sources}</li>
 *   <li>stream=true：SSE —— 先推 event: sources（引用列表），再逐 chunk 推正文，最后 data:[DONE]</li>
 * </ul>
 */
@RestController
@RequestMapping("/v1/kb/{kbId}/chat")
public class RagChatController {

    private final RagChatService ragChatService;
    private final InMemoryRagStore store;

    /** SSE 泵线程池：检索+生成在后台线程执行，避免占用 Tomcat 工作线程 */
    private final ExecutorService sseExecutor = Executors.newFixedThreadPool(8, r -> {
        Thread t = new Thread(r, "rag-chat-sse");
        t.setDaemon(true);
        return t;
    });

    public RagChatController(RagChatService ragChatService, InMemoryRagStore store) {
        this.ragChatService = ragChatService;
        this.store = store;
    }

    @PostMapping
    public Object chat(@PathVariable String kbId, @RequestBody ChatReq req) {
        store.kb(kbId).orElseThrow(() -> new IllegalArgumentException("知识库不存在: " + kbId));
        if (req.question() == null || req.question().isBlank()) {
            throw new IllegalArgumentException("question 不能为空");
        }
        if (req.streamOrDefault()) {
            SseEmitter emitter = new SseEmitter(0L);
            emitter.onTimeout(emitter::complete);
            emitter.onError(t -> emitter.completeWithError(t));
            sseExecutor.execute(() -> {
                try {
                    ragChatService.streamAnswer(kbId, req.question(), emitter);
                } catch (Exception e) {
                    emitter.completeWithError(e);
                }
            });
            return emitter;
        }
        RagChatService.RagAnswer answer = ragChatService.answer(kbId, req.question());
        return ResponseEntity.ok(answer);
    }
}
