package com.aihub.gateway.api;

import java.util.Map;

import com.aihub.gateway.service.OpenAiProxyService;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * OpenAI 兼容入站端点：POST /v1/chat/completions
 *
 * <ul>
 *   <li>stream=false：同步代理，原样返回上游 JSON（含状态码）</li>
 *   <li>stream=true ：SSE 流式透传，逐 chunk 转发，[DONE] 结束</li>
 * </ul>
 */
@RestController
@RequestMapping("/v1")
public class ChatCompletionController {

    private final OpenAiProxyService proxyService;

    public ChatCompletionController(OpenAiProxyService proxyService) {
        this.proxyService = proxyService;
    }

    @PostMapping("/chat/completions")
    public Object chatCompletions(@RequestBody Map<String, Object> body) {
        boolean stream = Boolean.TRUE.equals(body.get("stream"));
        if (stream) {
            return proxyService.streamChat(body);
        }
        return proxyService.blockingChat(body);
    }
}
