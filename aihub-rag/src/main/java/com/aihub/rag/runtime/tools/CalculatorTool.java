package com.aihub.rag.runtime.tools;

import java.math.BigDecimal;
import java.util.Map;

import com.aihub.rag.runtime.RuntimeTool;
import com.aihub.rag.runtime.ToolContext;
import com.aihub.rag.runtime.ToolSpec;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.springframework.stereotype.Component;

/**
 * 纯计算工具：不读任何存储、不调模型。
 *
 * <p>存在的意义是提供一个「非检索类工具」，用来证明运行时调度的是通用工具，
 * 而不是把 RAG 查询包装成工具名。同时它也是审批策略的反例：无副作用 → 不需审批。
 */
@Component
public class CalculatorTool implements RuntimeTool {

    @Override
    public ToolSpec spec() {
        ObjectNode params = JsonNodeFactory.instance.objectNode();
        params.put("type", "object");
        ObjectNode props = params.putObject("properties");
        props.putObject("expression")
                .put("type", "string")
                .put("description", "四则运算表达式，支持 + - * / 与括号，例如 (12+8)*3/5");
        params.putArray("required").add("expression");
        return new ToolSpec("calculator",
                "计算四则运算表达式，用于数量、比例、金额等算术问题（不查资料）", params, false);
    }

    @Override
    public String execute(Map<String, Object> args, ToolContext ctx) {
        Object raw = args.get("expression");
        if (raw == null || raw.toString().isBlank()) {
            throw new IllegalArgumentException("expression 不能为空");
        }
        double value = new Parser(raw.toString()).parseAll();
        return raw + " = " + format(value);
    }

    private static String format(double value) {
        if (Double.isNaN(value) || Double.isInfinite(value)) {
            throw new IllegalArgumentException("表达式结果非法（可能是除数为 0）");
        }
        if (value == Math.rint(value) && Math.abs(value) < 1e15) {
            return String.valueOf((long) value);
        }
        return BigDecimal.valueOf(value).stripTrailingZeros().toPlainString();
    }

    /** 递归下降解析：expr = term (('+'|'-') term)*；term = factor (('*'|'/') factor)*。 */
    private static final class Parser {

        private final String src;
        private int pos;

        Parser(String src) {
            this.src = src;
        }

        double parseAll() {
            double value = expr();
            skip();
            if (pos < src.length()) {
                throw new IllegalArgumentException("无法解析的字符: " + src.charAt(pos));
            }
            return value;
        }

        private double expr() {
            double value = term();
            while (true) {
                skip();
                if (eat('+')) {
                    value += term();
                } else if (eat('-')) {
                    value -= term();
                } else {
                    return value;
                }
            }
        }

        private double term() {
            double value = factor();
            while (true) {
                skip();
                if (eat('*')) {
                    value *= factor();
                } else if (eat('/')) {
                    double divisor = factor();
                    if (divisor == 0) {
                        throw new IllegalArgumentException("除数为 0");
                    }
                    value /= divisor;
                } else {
                    return value;
                }
            }
        }

        private double factor() {
            skip();
            if (eat('-')) {
                return -factor();
            }
            if (eat('(')) {
                double value = expr();
                skip();
                if (!eat(')')) {
                    throw new IllegalArgumentException("缺少右括号");
                }
                return value;
            }
            return number();
        }

        private double number() {
            skip();
            int start = pos;
            while (pos < src.length()
                    && (Character.isDigit(src.charAt(pos)) || src.charAt(pos) == '.')) {
                pos++;
            }
            if (start == pos) {
                throw new IllegalArgumentException("表达式在位置 " + pos + " 处缺少数字");
            }
            return Double.parseDouble(src.substring(start, pos));
        }

        private void skip() {
            while (pos < src.length() && Character.isWhitespace(src.charAt(pos))) {
                pos++;
            }
        }

        private boolean eat(char c) {
            skip();
            if (pos < src.length() && src.charAt(pos) == c) {
                pos++;
                return true;
            }
            return false;
        }
    }
}
