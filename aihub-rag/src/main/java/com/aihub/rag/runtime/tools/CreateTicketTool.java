package com.aihub.rag.runtime.tools;

import java.util.Locale;
import java.util.Map;
import java.util.Set;

import com.aihub.rag.runtime.RuntimeTool;
import com.aihub.rag.runtime.ToolContext;
import com.aihub.rag.runtime.ToolSpec;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.springframework.stereotype.Component;

/**
 * 创建工单：本项目的第一个<b>写工具</b>（sideEffect=true）。
 *
 * <p>它把 Agent 从「只会读」变成「能改状态」，也因此必须回答三个问题：
 * 谁来批准、重复执行怎么办、失败怎么补偿。当前只实现了第一个（运行时审批），
 * 后两个依赖业务幂等键，尚未实现 —— 这一点在文档里要写清楚，不要含糊过去。
 */
@Component
public class CreateTicketTool implements RuntimeTool {

    private static final Set<String> SEVERITIES = Set.of("low", "medium", "high");

    private final TicketStore tickets;

    public CreateTicketTool(TicketStore tickets) {
        this.tickets = tickets;
    }

    @Override
    public ToolSpec spec() {
        ObjectNode params = JsonNodeFactory.instance.objectNode();
        params.put("type", "object");
        ObjectNode props = params.putObject("properties");
        props.putObject("title").put("type", "string").put("description", "工单标题");
        props.putObject("detail").put("type", "string").put("description", "问题描述、涉及设备与现场现象");
        props.putObject("severity").put("type", "string")
                .put("description", "严重程度：low / medium / high，默认 medium");
        params.putArray("required").add("title");
        return new ToolSpec("create_ticket",
                "在运维系统创建一张工单（写操作，会产生真实记录，需要人工审批）", params, true);
    }

    @Override
    public String execute(Map<String, Object> args, ToolContext ctx) {
        String title = str(args.get("title"));
        if (title.isBlank()) {
            throw new IllegalArgumentException("title 不能为空");
        }
        String severity = str(args.get("severity")).toLowerCase(Locale.ROOT);
        if (severity.isBlank()) {
            severity = "medium";
        }
        if (!SEVERITIES.contains(severity)) {
            throw new IllegalArgumentException("severity 只能是 low / medium / high");
        }
        Map<String, Object> ticket = tickets.create(title, str(args.get("detail")), severity);
        return "工单已创建: id=" + ticket.get("id") + ", title=" + ticket.get("title")
                + ", severity=" + ticket.get("severity") + ", status=OPEN";
    }

    private static String str(Object raw) {
        return raw == null ? "" : raw.toString().strip();
    }
}
