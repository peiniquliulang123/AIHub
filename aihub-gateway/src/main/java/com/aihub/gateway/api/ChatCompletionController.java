package com.aihub.gateway.api;

import java.util.Map;

import com.aihub.gateway.service.OpenAiProxyService;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * OpenAI 兼容入站端点：POST /v1/chat/completions
 *
 * <ul>
 *   <li>stream=false：同步代理，原样返回上游 JSON（含状态码）</li>
 *   <li>stream=true ：SSE 流式透传，逐 chunk 转发，[DONE] 结束</li>
 *   <li>准入限流按 apiKey+model 维度执行；熔断降级对调用方透明</li>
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
    public Object chatCompletions(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestBody Map<String, Object> body) {
        String apiKey = "anonymous";
        if (authorization != null && authorization.startsWith("Bearer ")) {
            apiKey = authorization.substring("Bearer ".length()).trim();
        }
        boolean stream = Boolean.TRUE.equals(body.get("stream"));
        if (stream) {
            return proxyService.streamChat(apiKey, body);
        }
        return proxyService.blockingChat(apiKey, body);
    }
}
