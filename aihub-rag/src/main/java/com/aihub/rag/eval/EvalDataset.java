package com.aihub.rag.eval;

import java.time.Instant;
import java.util.List;

/** 评测数据集（按知识库维度） */
public record EvalDataset(String kbId, String status, String error, int targetSize,
                          List<EvalCase> cases, Instant startedAt, Instant finishedAt) {

    public static final String GENERATING = "GENERATING";
    public static final String READY = "READY";
    public static final String FAILED = "FAILED";
}
