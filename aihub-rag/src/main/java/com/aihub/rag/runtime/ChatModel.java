package com.aihub.rag.runtime;

import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * 模型调用抽象。
 *
 * <p>抽这一层不是为了「解耦而解耦」：运行时是状态机，必须能在没有真实模型的情况下
 * 用脚本化响应驱动每一轮（测试里的 ScriptedChatModel），否则预算、审批、恢复这些
 * 分支只能靠手工点页面验证。生产实现见 {@link GatewayChatModel}。
 */
public interface ChatModel {

    /**
     * 非流式对话，返回 OpenAI 兼容响应 JSON。
     *
     * @param body 请求体（model / messages / tools / tool_choice）
     */
    JsonNode chat(Map<String, Object> body);
}
