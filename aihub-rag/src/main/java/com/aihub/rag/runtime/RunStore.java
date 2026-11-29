package com.aihub.rag.runtime;

import java.util.List;

/**
 * 运行记录存储。
 *
 * <p>生产使用 PostgreSQL 检查点（{@link JdbcRunStore}）；文件实现保留为旧数据与机制测试的读取入口。
 * 保存是同步提交：失败必须向运行时传播，禁止回退为仅更新内存。
 */
public interface RunStore {

    /** 创建一条 QUEUED 运行并立即持久化。 */
    AgentRun create(String kbId, String question, String conversationId);

    /** 提交完整检查点；单次保存原子更新。 */
    void save(AgentRun run);

    /** 读取；不存在抛 {@link IllegalArgumentException}。 */
    AgentRun get(String id);

    /** 全部运行，按开始时间倒序。 */
    List<AgentRun> list();

    /** 启动核查所有非终态；运行时区分纯待审批、待核实与可安全恢复的检查点。 */
    List<AgentRun> findUnfinished();
}
