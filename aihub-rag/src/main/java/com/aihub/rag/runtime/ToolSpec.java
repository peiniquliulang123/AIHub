package com.aihub.rag.runtime;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * 工具描述（映射为 OpenAI Function Calling 定义）。
 *
 * @param name        工具名，模型侧的唯一标识
 * @param description 给模型看的用途说明
 * @param parameters  JSON Schema
 * @param sideEffect  是否产生外部副作用（写操作）。有副作用的工具默认需要人工审批
 */
public record ToolSpec(String name, String description, JsonNode parameters, boolean sideEffect) {
}
