package com.aihub.rag.workflow;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * DSL 解析与静态校验。
 *
 * <p>校验项：节点 id 唯一且合法、类型已知、有且仅有一个 start、边引用存在、
 * 无环（Kahn 拓扑排序判定）。校验失败抛 IllegalArgumentException（含全部错误）。
 */
public final class DslParser {

    private DslParser() {
    }

    public static WorkflowDsl parse(JsonNode root, Set<String> allowedTypes) {
        List<String> errors = new ArrayList<>();

        if (root == null || root.isMissingNode()) {
            throw new IllegalArgumentException("DSL 为空");
        }
        String version = root.path("version").asText("1.0");
        List<WorkflowDsl.NodeDef> nodes = new ArrayList<>();
        Map<String, String> typeById = new HashMap<>();
        for (JsonNode n : root.path("nodes")) {
            String id = n.path("id").asText("");
            String type = n.path("type").asText("");
            if (id.isBlank() || !id.matches("[a-zA-Z0-9_-]+")) {
                errors.add("节点 id 非法: '" + id + "'（仅允许字母数字_-）");
                continue;
            }
            if (typeById.containsKey(id)) {
                errors.add("节点 id 重复: " + id);
            }
            if (!allowedTypes.contains(type)) {
                errors.add("未知节点类型 '" + type + "'（id=" + id + "）");
            }
            Map<String, Object> config = new HashMap<>();
            n.path("config").properties().forEach(entry ->
                    config.put(entry.getKey(), objectMapperValue(entry.getValue())));
            nodes.add(new WorkflowDsl.NodeDef(id, type, config));
            typeById.put(id, type);
        }

        List<WorkflowDsl.EdgeDef> edges = new ArrayList<>();
        for (JsonNode e : root.path("edges")) {
            String from = e.path("from").asText("");
            String to = e.path("to").asText("");
            if (!typeById.containsKey(from) || !typeById.containsKey(to)) {
                errors.add("边引用不存在的节点: " + from + " -> " + to);
            } else {
                edges.add(new WorkflowDsl.EdgeDef(from, to));
            }
        }

        WorkflowDsl dsl = new WorkflowDsl(version, nodes, edges);
        errors.addAll(validate(dsl, allowedTypes));

        if (!errors.isEmpty()) {
            throw new IllegalArgumentException("DSL 校验失败: " + String.join("; ", errors));
        }
        return dsl;
    }

    /** 静态校验（含无环检查），返回错误列表（/validate 端点直接返回给调用方） */
    public static List<String> validate(WorkflowDsl dsl, Set<String> allowedTypes) {
        List<String> errors = new ArrayList<>();
        Map<String, String> typeById = new HashMap<>();
        for (WorkflowDsl.NodeDef n : dsl.nodes()) {
            if (typeById.containsKey(n.id())) {
                errors.add("节点 id 重复: " + n.id());
            }
            if (!allowedTypes.contains(n.type())) {
                errors.add("未知节点类型 '" + n.type() + "'（id=" + n.id() + "）");
            }
            typeById.put(n.id(), n.type());
        }

        long starts = dsl.nodes().stream().filter(n -> "start".equals(n.type())).count();
        if (starts != 1) {
            errors.add("必须有且仅有一个 start 节点，实际 " + starts);
        }

        // Kahn 判环
        Map<String, Integer> inDegree = new HashMap<>();
        Map<String, List<String>> adj = new HashMap<>();
        for (WorkflowDsl.NodeDef n : dsl.nodes()) {
            inDegree.putIfAbsent(n.id(), 0);
            adj.putIfAbsent(n.id(), new ArrayList<>());
        }
        for (WorkflowDsl.EdgeDef e : dsl.edges()) {
            adj.computeIfAbsent(e.from(), k -> new ArrayList<>()).add(e.to());
            inDegree.merge(e.to(), 1, Integer::sum);
        }
        Set<String> visited = new HashSet<>();
        List<String> queue = new ArrayList<>(inDegree.keySet().stream()
                .filter(k -> inDegree.get(k) == 0).toList());
        while (!queue.isEmpty()) {
            String cur = queue.remove(queue.size() - 1);
            visited.add(cur);
            for (String next : adj.getOrDefault(cur, List.of())) {
                int left = inDegree.merge(next, -1, Integer::sum);
                if (left == 0) {
                    queue.add(next);
                }
            }
        }
        if (visited.size() != dsl.nodes().size()) {
            List<String> cycleNodes = dsl.nodes().stream().map(WorkflowDsl.NodeDef::id)
                    .filter(id -> !visited.contains(id)).toList();
            errors.add("存在环，涉及节点: " + cycleNodes);
        }
        return errors;
    }

    /** JsonNode 值转为普通 Java 对象（递归） */
    private static Object objectMapperValue(JsonNode v) {
        if (v.isObject()) {
            Map<String, Object> map = new HashMap<>();
            v.properties().forEach(entry ->
                    map.put(entry.getKey(), objectMapperValue(entry.getValue())));
            return map;
        }
        if (v.isArray()) {
            List<Object> list = new ArrayList<>();
            v.forEach(item -> list.add(objectMapperValue(item)));
            return list;
        }
        if (v.isTextual()) {
            return v.asText();
        }
        if (v.isBoolean()) {
            return v.asBoolean();
        }
        if (v.isNumber()) {
            return v.asDouble() == v.asLong() ? (Object) v.asLong() : (Object) v.asDouble();
        }
        return v.isNull() ? null : v.toString();
    }
}
