package com.aihub.rag.runtime;

/**
 * 运行状态机。
 *
 * <pre>
 *   QUEUED ──▶ PLANNING ──▶ ACTING ──┬──▶ SUCCEEDED
 *                                   ├──▶ FAILED
 *                                   ├──▶ CANCELLED
 *                                   ├──▶ EXPIRED      （预算耗尽，强制收尾）
 *                                   ├──▶ WAITING_APPROVAL ──审批──▶ ACTING
 *                                   └──▶ INTERRUPTED  （进程重启后由恢复扫描标记）
 *
 *   INTERRUPTED ──resume──▶ ACTING
 * </pre>
 *
 * <p>每次状态转换都会落盘，因此崩溃后能从最后一个检查点继续，而不是从头重跑。
 */
public enum RunState {

    QUEUED,
    PLANNING,
    ACTING,
    WAITING_APPROVAL,
    INTERRUPTED,
    SUCCEEDED,
    FAILED,
    CANCELLED,
    EXPIRED;

    /** 终态：不再推进，也不再接受审批或取消。 */
    public boolean terminal() {
        return this == SUCCEEDED || this == FAILED || this == CANCELLED || this == EXPIRED;
    }

    /** 需要人工或恢复介入才能继续的状态。 */
    public boolean resumable() {
        return this == INTERRUPTED;
    }

    public static RunState parse(String name) {
        try {
            return RunState.valueOf(name);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("未知运行状态: " + name, e);
        }
    }
}
