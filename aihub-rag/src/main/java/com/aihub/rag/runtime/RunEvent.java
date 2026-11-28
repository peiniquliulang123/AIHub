package com.aihub.rag.runtime;

/**
 * 运行事件：追加写入、序号单调递增，用于 SSE 重放（{@code after} 游标）。
 *
 * <p>注意边界：事件在内存结构中追加，随快照一起落盘，不是独立的 WAL；
 * 能让同一进程内断线续读，也能让重启后看到历史事件，但不构成端到端 exactly-once 消息。
 */
public record RunEvent(long seq, long atMs, String type, String detail) {
}
