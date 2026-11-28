package com.aihub.rag.runtime;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.stereotype.Component;

/**
 * 工具注册表：把「来源（MCP）」与「内置工具」合成一份当前可用工具表。
 *
 * <p>优先级：<b>来源优先，内置兜底</b>。这样生产配置下 {@code kb_search} 来自 MCP Server
 * （协议链路真实生效），离线/单测环境下退回内置实现，同一份运行时逻辑不改。
 *
 * <p>审批策略也在这里统一判定，而不是散落在各工具里：
 * {@code spec.sideEffect() || approvalTools.contains(name)}。
 */
@Component
public class ToolRegistry {

    private static final Logger log = LoggerFactory.getLogger(ToolRegistry.class);

    private final List<RuntimeTool> builtins;
    private final List<ToolSource> sources;
    private final RuntimeSettings settings;

    public ToolRegistry(List<RuntimeTool> builtins, List<ToolSource> sources,
                        RuntimeSettings settings) {
        this.builtins = builtins;
        this.sources = sources;
        this.settings = settings;
    }

    /** 解析当前可用工具；每次调用都会重新拉取来源（MCP 工具变更即时生效）。 */
    public Map<String, RuntimeTool> resolve() {
        Map<String, RuntimeTool> out = new LinkedHashMap<>();
        for (ToolSource source : sources) {
            try {
                for (RuntimeTool tool : source.tools()) {
                    String name = tool.spec().name();
                    if (out.putIfAbsent(name, tool) != null) {
                        log.debug("[runtime] 工具 {} 已由前序来源提供，跳过重复定义", name);
                    }
                }
            } catch (Exception e) {
                log.warn("[runtime] 工具来源 {} 解析失败，已降级: {}",
                        source.getClass().getSimpleName(), e.getMessage());
            }
        }
        for (RuntimeTool tool : builtins) {
            out.putIfAbsent(tool.spec().name(), tool);
        }
        return out;
    }

    public List<ToolSpec> specs(Map<String, RuntimeTool> tools) {
        List<ToolSpec> out = new ArrayList<>(tools.size());
        tools.values().forEach(t -> out.add(t.spec()));
        return out;
    }

    public boolean needsApproval(ToolSpec spec) {
        return spec.sideEffect() || settings.approvalTools().contains(spec.name());
    }
}
