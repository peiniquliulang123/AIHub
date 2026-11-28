package com.aihub.rag.runtime;

import java.util.Map;

/** 运行时可调用工具的统一接口。实现可以是内置类，也可以是 MCP 发现出来的远端工具。 */
public interface RuntimeTool {

    ToolSpec spec();

    /** 执行并返回文本结果；失败请抛异常，由运行时转成「工具失败」结果回填给模型。 */
    String execute(Map<String, Object> args, ToolContext ctx) throws Exception;
}
