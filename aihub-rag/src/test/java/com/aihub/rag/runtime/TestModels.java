package com.aihub.rag.runtime;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.ArrayDeque;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * 测试用模型：按脚本依次返回响应，并记录每次请求体。
 *
 * <p>有了它，运行时的状态机分支（计划、审批、预算、审批后回填顺序）全部可以离线断言，
 * 不需要真实模型 Key，也不会因为供应商抖动而让测试变红。
 */
final class TestModels {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private TestModels() {
    }

    /** 依次返回给定的响应 JSON。 */
    static final class Scripted implements ChatModel {

        private final Deque<String> responses = new ArrayDeque<>();
        private final List<Map<String, Object>> requests =
                Collections.synchronizedList(new ArrayList<>());

        Scripted(String... responses) {
            for (String response : responses) {
                this.responses.add(response);
            }
        }

        @Override
        public JsonNode chat(Map<String, Object> body) {
            requests.add(body);
            String next = responses.poll();
            if (next == null) {
                throw new IllegalStateException("脚本响应已耗尽，已收到 " + requests.size() + " 次请求");
            }
            try {
                return MAPPER.readTree(next);
            } catch (Exception e) {
                throw new IllegalStateException("脚本响应不是合法 JSON", e);
            }
        }

        List<Map<String, Object>> requests() {
            return requests;
        }

        Map<String, Object> lastRequest() {
            synchronized (requests) {
                return requests.get(requests.size() - 1);
            }
        }

        int requestCount() {
            return requests.size();
        }
    }

    // ---------------------------------------------------------------- 响应构造

    static String text(String content) {
        return json(Map.of("choices", List.of(Map.of("message", Map.of(
                "role", "assistant", "content", content)))));
    }

    static String plan(String... goalToolPairs) {
        List<Map<String, Object>> steps = new ArrayList<>();
        for (int i = 0; i < goalToolPairs.length; i += 2) {
            Map<String, Object> step = new LinkedHashMap<>();
            step.put("goal", goalToolPairs[i]);
            step.put("tool", goalToolPairs[i + 1]);
            steps.add(step);
        }
        return text(json(Map.of("steps", steps)));
    }

    /** 参数三元组：id, 工具名, arguments JSON 字符串。 */
    static String toolCalls(String... idNameArgs) {
        List<Map<String, Object>> calls = new ArrayList<>();
        for (int i = 0; i < idNameArgs.length; i += 3) {
            Map<String, Object> function = new LinkedHashMap<>();
            function.put("name", idNameArgs[i + 1]);
            function.put("arguments", idNameArgs[i + 2]);
            Map<String, Object> call = new LinkedHashMap<>();
            call.put("id", idNameArgs[i]);
            call.put("type", "function");
            call.put("function", function);
            calls.add(call);
        }
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", "assistant");
        message.put("content", "");
        message.put("tool_calls", calls);
        return json(Map.of("choices", List.of(Map.of("message", message))));
    }

    static String json(Object payload) {
        try {
            return MAPPER.writeValueAsString(payload);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
