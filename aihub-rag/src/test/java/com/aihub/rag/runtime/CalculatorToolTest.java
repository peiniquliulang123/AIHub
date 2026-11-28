package com.aihub.rag.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;

import com.aihub.rag.runtime.tools.CalculatorTool;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 计算器工具：既是「非检索类工具」的样例，也是参数校验与异常回填的样例。 */
class CalculatorToolTest {

    private final CalculatorTool tool = new CalculatorTool();
    private final ToolContext ctx = new ToolContext("run-1", "kb-1");

    @Test
    @DisplayName("四则运算与括号按优先级求值")
    void evaluatesArithmeticWithPrecedence() {
        assertTrue(tool.execute(Map.of("expression", "(12+8)*3/5"), ctx).contains("= 12"));
        assertTrue(tool.execute(Map.of("expression", "2+3*4"), ctx).contains("= 14"));
        assertTrue(tool.execute(Map.of("expression", "10-2-3"), ctx).contains("= 5"));
        assertTrue(tool.execute(Map.of("expression", "-3*(2+1)"), ctx).contains("= -9"));
    }

    @Test
    @DisplayName("非整数结果保留小数，去掉浮点尾差")
    void keepsDecimalResultWithoutFloatNoise() {
        assertTrue(tool.execute(Map.of("expression", "1/8"), ctx).contains("= 0.125"));
    }

    @Test
    @DisplayName("非法输入抛异常，由运行时转成工具失败结果而不是中断运行")
    void rejectsInvalidExpressions() {
        assertThrows(IllegalArgumentException.class,
                () -> tool.execute(Map.of("expression", "1/0"), ctx));
        assertThrows(IllegalArgumentException.class,
                () -> tool.execute(Map.of("expression", "1+"), ctx));
        assertThrows(IllegalArgumentException.class,
                () -> tool.execute(Map.of("expression", "abc"), ctx));
        assertThrows(IllegalArgumentException.class,
                () -> tool.execute(Map.of("expression", "   "), ctx));
        assertThrows(IllegalArgumentException.class,
                () -> tool.execute(Map.of(), ctx));
    }

    @Test
    @DisplayName("工具声明为无副作用，参数是合法 JSON Schema")
    void declaresReadOnlySchema() {
        ToolSpec spec = tool.spec();
        assertEquals("calculator", spec.name());
        assertEquals(false, spec.sideEffect());
        assertEquals("object", spec.parameters().path("type").asText());
        assertEquals("expression",
                spec.parameters().path("required").get(0).asText());
        assertTrue(spec.parameters().path("properties").path("expression").isObject());
        assertTrue(List.of("calculator", "create_ticket", "search_tickets", "kb_search")
                .contains(spec.name()));
    }
}
