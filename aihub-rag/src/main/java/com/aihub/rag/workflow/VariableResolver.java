package com.aihub.rag.workflow;

import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * DSL 变量引用解析：统一支持 {{nodeId}} 与 {{nodeId.field}} 两种写法。
 *
 * <p>语义：
 * <ul>
 *   <li>{{nodeId}} 或 {{nodeId.output}}：取该节点的输出字符串</li>
 *   <li>{{nodeId.otherField}}：若节点输出可被解析为对象，取其中字段；否则退化为输出原文</li>
 *   <li>未命中的引用替换为空字符串（不抛异常：编排容错优先，缺值由下游提示词体现）</li>
 * </ul>
 */
public final class VariableResolver {

    private static final Pattern VAR =
            Pattern.compile("\\{\\{\\s*([a-zA-Z0-9_-]+)(?:\\.([a-zA-Z0-9_-]+))?\\s*}}");

    private VariableResolver() {
    }

    public static String resolve(String template, Map<String, Object> context) {
        if (template == null || template.isEmpty()) {
            return "";
        }
        Matcher matcher = VAR.matcher(template);
        StringBuilder sb = new StringBuilder();
        while (matcher.find()) {
            String nodeId = matcher.group(1);
            String field = matcher.group(2);
            Object value = lookup(nodeId, field, context);
            matcher.appendReplacement(sb, Matcher.quoteReplacement(value == null ? "" : value.toString()));
        }
        matcher.appendTail(sb);
        return sb.toString();
    }

    /** 提取单个引用（如 {{a}} 整体即一个引用）的目标节点 id；非纯引用返回 null */
    public static String singleRef(String template) {
        if (template == null) {
            return null;
        }
        Matcher m = VAR.matcher(template.strip());
        return m.matches() ? m.group(1) : null;
    }

    private static Object lookup(String nodeId, String field, Map<String, Object> context) {
        Object raw = context.get(nodeId);
        if (raw == null) {
            return null;
        }
        // 无字段或 output 字段：直接返回节点输出
        if (field == null || "output".equals(field)) {
            return raw;
        }
        // 其他字段：节点输出为 Map 时取字段，否则退化为输出原文
        if (raw instanceof Map<?, ?> map) {
            return map.get(field);
        }
        return raw;
    }
}
