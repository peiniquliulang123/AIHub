package com.aihub.rag.runtime.tools;

import java.util.List;
import java.util.Map;

import com.aihub.rag.runtime.RuntimeTool;
import com.aihub.rag.runtime.ToolContext;
import com.aihub.rag.runtime.ToolSpec;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.springframework.stereotype.Component;

/** 查询工单：只读工具，与 {@link CreateTicketTool} 配对，用于验证多步任务。 */
@Component
public class SearchTicketsTool implements RuntimeTool {

    private final TicketStore tickets;

    public SearchTicketsTool(TicketStore tickets) {
        this.tickets = tickets;
    }

    @Override
    public ToolSpec spec() {
        ObjectNode params = JsonNodeFactory.instance.objectNode();
        params.put("type", "object");
        ObjectNode props = params.putObject("properties");
        props.putObject("keyword").put("type", "string")
                .put("description", "标题或描述中的关键词；留空表示查询全部");
        return new ToolSpec("search_tickets", "按关键词查询已有工单（只读）", params, false);
    }

    @Override
    public String execute(Map<String, Object> args, ToolContext ctx) {
        Object keyword = args.get("keyword");
        List<Map<String, Object>> found = tickets.search(keyword == null ? "" : keyword.toString());
        if (found.isEmpty()) {
            return "没有匹配的工单（当前共 " + tickets.size() + " 条）";
        }
        StringBuilder sb = new StringBuilder("匹配到 " + found.size() + " 条工单：");
        for (Map<String, Object> ticket : found) {
            sb.append('\n').append(ticket.get("id")).append(" [").append(ticket.get("severity"))
                    .append("] ").append(ticket.get("title")).append(" -> ").append(ticket.get("status"));
        }
        return sb.toString();
    }
}
