package com.aihub.rag.runtime;

import java.util.List;

/**
 * 工具来源 SPI。
 *
 * <p>运行时启动时按顺序收集所有来源的工具（来源优先于内置工具），
 * 因此接入一个新的 MCP Server 只需要新增一个 source 实现，不用改运行时。
 */
public interface ToolSource {

    /** 返回当前可用工具；实现方负责自己的超时与降级（失败返回空列表）。 */
    List<RuntimeTool> tools();
}
