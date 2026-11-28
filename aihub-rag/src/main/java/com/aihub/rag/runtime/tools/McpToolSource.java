package com.aihub.rag.runtime.tools;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.aihub.rag.agent.McpClient;
import com.aihub.rag.runtime.RuntimeTool;
import com.aihub.rag.runtime.ToolContext;
import com.aihub.rag.runtime.ToolSpec;
import com.aihub.rag.runtime.ToolSource;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * MCP 工具源：把远端 MCP Server 发现的工具接进运行时。
 *
 * <p>这是「运行时」与「协议」的交点：运行时不知道工具从哪来，只知道它实现了
 * {@link RuntimeTool}；新增一个 MCP Server 只需要它返回 tools/list，不需要改运行时。
 *
 * <p>发现失败（网络/协议错误）返回空列表，运行时会退回内置工具，而不是整体不可用。
 */
@Component
public class McpToolSource implements ToolSource {

    private final McpClient client;
    private final boolean enabled;

    public McpToolSource(McpClient client,
                         @Value("${aihub.runtime.mcp-tools:true}") boolean enabled) {
        this.client = client;
        this.enabled = enabled;
    }

    @Override
    public List<RuntimeTool> tools() {
        if (!enabled) {
            return List.of();
        }
        List<RuntimeTool> out = new ArrayList<>();
        for (McpClient.McpTool def : client.listTools()) {
            out.add(new McpRuntimeTool(client, def));
        }
        return out;
    }

    /** 单个远端工具的适配器。协议细节（JSON-RPC 校验、错误码）仍由 {@link McpClient} 负责。 */
    static final class McpRuntimeTool implements RuntimeTool {

        private final McpClient client;
        private final McpClient.McpTool def;

        McpRuntimeTool(McpClient client, McpClient.McpTool def) {
            this.client = client;
            this.def = def;
        }

        @Override
        public ToolSpec spec() {
            // 远端工具的副作用无法从协议判断，保守按「可能有副作用」处理由配置的审批白名单决定；
            // 这里标 false，避免把只读检索工具也强行挂起。
            return new ToolSpec(def.name(), def.description(), def.inputSchema(), false);
        }

        @Override
        public String execute(Map<String, Object> args, ToolContext ctx) {
            return client.callTool(def.name(), args);
        }
    }
}
