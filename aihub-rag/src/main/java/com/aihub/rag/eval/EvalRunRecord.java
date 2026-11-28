package com.aihub.rag.eval;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** 一次评测运行（含各模式指标报告） */
public record EvalRunRecord(String id, String kbId, String status, String error,
                            List<String> modes, boolean judge, int datasetSize,
                            Instant startedAt, Instant finishedAt,
                            Map<String, ModeReport> report) {

    public static final String RUNNING = "RUNNING";
    public static final String FINISHED = "FINISHED";
    public static final String FAILED = "FAILED";

    /** 单模式指标 */
    public record ModeReport(String mode, double recallAt5, double mrr10,
                             Double answerAccuracy, int caseCount, int rerankAppliedCount) {
    }
}
