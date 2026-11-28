package com.aihub.rag.runtime;

import java.util.List;

/**
 * 运行记录存储。
 *
 * <p>当前实现是文件快照（{@link FileRunStore}）。接口设计成非阻塞语义的普通 CRUD，
 * 便于后续替换成 MySQL / Redis 而不改运行时逻辑。
 */
public interface RunStore {

    /** 创建一条 QUEUED 运行并立即落盘。 */
    AgentRun create(String kbId, String question, String conversationId);

    /** 保存快照（原子替换）。 */
    void save(AgentRun run);

    /** 读取；不存在抛 {@link IllegalArgumentException}。 */
    AgentRun get(String id);

    /** 全部运行，按开始时间倒序。 */
    List<AgentRun> list();

    /** 启动核查所有非终态；运行时区分纯待审批、待核实与可安全恢复的检查点。 */
    List<AgentRun> findUnfinished();
}
