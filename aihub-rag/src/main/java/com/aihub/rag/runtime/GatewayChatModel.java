package com.aihub.rag.runtime;

import java.util.Map;

import com.aihub.rag.chat.GatewayChatClient;

import com.fasterxml.jackson.databind.JsonNode;

import org.springframework.stereotype.Component;

/** 生产实现：所有生成请求仍然经 aihub-gateway（限流/熔断/计量在网关侧生效）。 */
@Component
public class GatewayChatModel implements ChatModel {

    private final GatewayChatClient client;

    public GatewayChatModel(GatewayChatClient client) {
        this.client = client;
    }

    @Override
    public JsonNode chat(Map<String, Object> body) {
        return client.blocking(body);
    }
}
