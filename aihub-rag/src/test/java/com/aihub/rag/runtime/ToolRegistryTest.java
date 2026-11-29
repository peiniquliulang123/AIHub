package com.aihub.rag.runtime;

import com.aihub.rag.support.TestDatabase;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;

import com.aihub.rag.runtime.tools.CalculatorTool;
import com.aihub.rag.runtime.tools.CreateTicketTool;
import com.aihub.rag.runtime.tools.SearchTicketsTool;
import com.aihub.rag.runtime.tools.TicketStore;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 工具注册表：来源优先级、降级、审批策略。 */
class ToolRegistryTest {

    private final RuntimeSettings settings =
            RuntimeSettings.of(8, 8, 10_000, 10_000, true, "create_ticket");
    private final TicketStore tickets = new TicketStore(TestDatabase.jdbc());

    private ToolRegistry registryWith(List<ToolSource> sources) {
        return new ToolRegistry(
                List.<RuntimeTool>of(new CalculatorTool(), new CreateTicketTool(tickets),
                        new SearchTicketsTool(tickets)),
                sources, settings);
    }

    @Test
    @DisplayName("内置工具都注册进来，写工具要求审批、只读工具不要求")
    void exposesBuiltinsAndApprovalPolicy() {
        Map<String, RuntimeTool> tools = registryWith(List.of()).resolve();
        assertEquals(3, tools.size());
        assertTrue(tools.containsKey("calculator"));
        assertTrue(tools.containsKey("create_ticket"));
        assertTrue(tools.containsKey("search_tickets"));

        assertTrue(registryWith(List.of()).needsApproval(tools.get("create_ticket").spec()));
        assertTrue(tools.get("create_ticket").spec().sideEffect());
        assertFalse(registryWith(List.of()).needsApproval(tools.get("calculator").spec()));
        assertFalse(registryWith(List.of()).needsApproval(tools.get("search_tickets").spec()));
    }

    @Test
    @DisplayName("来源（MCP）工具优先于同名内置工具，内置只做兜底")
    void sourceToolsTakePrecedence() throws Exception {
        RuntimeTool remote = new RuntimeTool() {
            @Override
            public ToolSpec spec() {
                return new ToolSpec("calculator", "远端 MCP 实现",
                        JsonNodeFactory.instance.objectNode(), false);
            }

            @Override
            public String execute(Map<String, Object> args, ToolContext ctx) {
                return "from-mcp";
            }
        };
        ToolRegistry registry = registryWith(List.of(() -> List.of(remote)));
        RuntimeTool resolved = registry.resolve().get("calculator");
        assertSame(remote, resolved);
        assertEquals("from-mcp", resolved.execute(Map.of(), new ToolContext("r", "kb")));
    }

    @Test
    @DisplayName("来源解析失败时降级为内置工具，不影响运行")
    void brokenSourceDegradesToBuiltins() {
        ToolSource broken = () -> {
            throw new IllegalStateException("mcp server 不可达");
        };
        Map<String, RuntimeTool> tools = registryWith(List.of(broken)).resolve();
        assertEquals(3, tools.size());
        assertTrue(tools.containsKey("calculator"));
    }

    @Test
    @DisplayName("审批名单里的工具即便没声明副作用也要求审批")
    void approvalListCanForceApproval() {
        RuntimeSettings strict = RuntimeSettings.of(8, 8, 10_000, 10_000, true,
                "create_ticket,search_tickets");
        ToolRegistry registry = new ToolRegistry(
                List.<RuntimeTool>of(new CalculatorTool(), new SearchTicketsTool(tickets)),
                List.of(), strict);
        Map<String, RuntimeTool> tools = registry.resolve();
        assertTrue(registry.needsApproval(tools.get("search_tickets").spec()));
        assertFalse(registry.needsApproval(tools.get("calculator").spec()));
    }
}
