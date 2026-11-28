package com.aihub.rag.runtime.tools;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import org.springframework.stereotype.Component;

/**
 * 内存工单存储：为「有副作用的写工具」提供落点。
 *
 * <p>有幂等键的创建在本进程内按 key 原子去重；同 key 不同参数拒绝复用。
 * 无 key 的旧接口仍每次创建新工单。记录没有持久化，进程重启后不能据此证明写入结果。
 */
@Component
public class TicketStore {

    private final Map<String, Map<String, Object>> tickets = new ConcurrentHashMap<>();
    private final Map<String, KeyedTicket> keyedTickets = new ConcurrentHashMap<>();
    private final AtomicInteger seq = new AtomicInteger();

    private record Parameters(String title, String detail, String severity) {
        static Parameters of(String title, String detail, String severity) {
            return new Parameters(title, detail == null ? "" : detail, severity);
        }
    }

    private record KeyedTicket(Parameters parameters, Map<String, Object> ticket) { }

    public Map<String, Object> create(String title, String detail, String severity) {
        return copy(createTicket(Parameters.of(title, detail, severity)));
    }

    /** key 是调用身份，不按参数去重；不同 key 即便参数相同也代表两次创建。 */
    public Map<String, Object> create(String title, String detail, String severity, String idempotencyKey) {
        if (!hasKey(idempotencyKey)) {
            return create(title, detail, severity);
        }
        Parameters parameters = Parameters.of(title, detail, severity);
        KeyedTicket existing = keyedTickets.computeIfAbsent(idempotencyKey,
                ignored -> new KeyedTicket(parameters, createTicket(parameters)));
        requireSameParameters(existing, parameters);
        return copy(existing.ticket());
    }

    /** 仅查询已完成的创建记录；无 key 或未查到时不执行任何写入。 */
    public Optional<Map<String, Object>> findByIdempotencyKey(String idempotencyKey) {
        if (!hasKey(idempotencyKey)) {
            return Optional.empty();
        }
        KeyedTicket found = keyedTickets.get(idempotencyKey);
        return found == null ? Optional.empty() : Optional.of(copy(found.ticket()));
    }

    /** 恢复时同时核对原参数，防止错误的 key 绑定到另一张工单。 */
    public Optional<Map<String, Object>> findByIdempotencyKey(String idempotencyKey,
            String title, String detail, String severity) {
        if (!hasKey(idempotencyKey)) {
            return Optional.empty();
        }
        KeyedTicket found = keyedTickets.get(idempotencyKey);
        if (found == null) {
            return Optional.empty();
        }
        requireSameParameters(found, Parameters.of(title, detail, severity));
        return Optional.of(copy(found.ticket()));
    }

    private Map<String, Object> createTicket(Parameters parameters) {
        String id = "T-" + seq.incrementAndGet();
        Map<String, Object> ticket = new LinkedHashMap<>();
        ticket.put("id", id);
        ticket.put("title", parameters.title());
        ticket.put("detail", parameters.detail());
        ticket.put("severity", parameters.severity());
        ticket.put("status", "OPEN");
        ticket.put("createdAtMs", System.currentTimeMillis());
        Map<String, Object> stored = Collections.unmodifiableMap(ticket);
        tickets.put(id, stored);
        return stored;
    }

    private static void requireSameParameters(KeyedTicket found, Parameters requested) {
        if (!found.parameters().equals(requested)) {
            throw new IllegalArgumentException("幂等键已用于不同工单参数");
        }
    }

    private static boolean hasKey(String key) {
        return key != null && !key.isBlank();
    }

    private static Map<String, Object> copy(Map<String, Object> ticket) {
        return new LinkedHashMap<>(ticket);
    }

    public List<Map<String, Object>> search(String keyword) {
        String needle = keyword == null ? "" : keyword.strip().toLowerCase(Locale.ROOT);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> ticket : tickets.values()) {
            String title = String.valueOf(ticket.get("title")).toLowerCase(Locale.ROOT);
            String detail = String.valueOf(ticket.get("detail")).toLowerCase(Locale.ROOT);
            if (needle.isEmpty() || title.contains(needle) || detail.contains(needle)) {
                out.add(copy(ticket));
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
        keyedTickets.clear();
        seq.set(0);
    }
}
