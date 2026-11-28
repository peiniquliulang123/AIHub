package com.aihub.rag.runtime.tools;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import org.springframework.stereotype.Component;

/**
 * 内存工单存储：为「有副作用的写工具」提供落点。
 *
 * <p>刻意保持最小：没有持久化、没有状态机、没有幂等键。它的作用是把「写操作需要审批、
 * 重复执行会产生真实后果」这件事变成可演示的代码，而不是只写在文档里。
 */
@Component
public class TicketStore {

    private final Map<String, Map<String, Object>> tickets = new ConcurrentHashMap<>();
    private final AtomicInteger seq = new AtomicInteger();

    public Map<String, Object> create(String title, String detail, String severity) {
        String id = "T-" + seq.incrementAndGet();
        Map<String, Object> ticket = new LinkedHashMap<>();
        ticket.put("id", id);
        ticket.put("title", title);
        ticket.put("detail", detail == null ? "" : detail);
        ticket.put("severity", severity);
        ticket.put("status", "OPEN");
        ticket.put("createdAtMs", System.currentTimeMillis());
        tickets.put(id, ticket);
        return ticket;
    }

    public List<Map<String, Object>> search(String keyword) {
        String needle = keyword == null ? "" : keyword.strip().toLowerCase(Locale.ROOT);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> ticket : tickets.values()) {
            String title = String.valueOf(ticket.get("title")).toLowerCase(Locale.ROOT);
            String detail = String.valueOf(ticket.get("detail")).toLowerCase(Locale.ROOT);
            if (needle.isEmpty() || title.contains(needle) || detail.contains(needle)) {
                out.add(ticket);
            }
        }
        out.sort((a, b) -> String.valueOf(a.get("id")).compareTo(String.valueOf(b.get("id"))));
        return out;
    }

    public int size() {
        return tickets.size();
    }

    void clearForTest() {
        tickets.clear();
        seq.set(0);
    }
}
