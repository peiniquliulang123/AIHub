package com.aihub.rag.runtime;

import java.util.Map;
import java.util.Optional;

/** 运行时可调用工具的统一接口。实现可以是内置类，也可以是 MCP 发现出来的远端工具。 */
public interface RuntimeTool {

    ToolSpec spec();

    /** 执行并返回文本结果；失败请抛异常，由运行时转成「工具失败」结果回填给模型。 */
    String execute(Map<String, Object> args, ToolContext ctx) throws Exception;

    /**
     * 只读核对已执行结果。空值表示无法确认，而不是“确定未执行”；不得在查询中重放写入。
     * 未实现查询的外部工具停在人工核实状态，不假设远端具有业务幂等性。
     */
    default Optional<String> recoverResult(Map<String, Object> args, ToolContext ctx) throws Exception {
        return Optional.empty();
    }
}
