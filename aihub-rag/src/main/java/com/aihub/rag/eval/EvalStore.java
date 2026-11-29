package com.aihub.rag.eval;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

import com.aihub.rag.store.JdbcRecordStore;
import jakarta.annotation.PostConstruct;

import org.springframework.stereotype.Component;

/**
 * SQL 评测产物存储（数据集按知识库、运行记录按 runId）。
 */
@Component
public class EvalStore {

    private static final String DATASETS = "eval_dataset";
    private static final String RUNS = "eval_run";
    private final JdbcRecordStore records;

    public EvalStore(JdbcRecordStore records) {
        this.records = records;
    }

    /** 启动时只标记被中断的工作，不自动重跑模型调用或改写已经完成的报告。 */
    @PostConstruct
    public void recoverInterrupted() {
        Instant now = Instant.now();
        for (EvalDataset dataset : records.list(DATASETS, EvalDataset.class)) {
            if (EvalDataset.GENERATING.equals(dataset.status())) {
                saveDataset(new EvalDataset(dataset.kbId(), EvalDataset.FAILED,
                        "服务重启中断了数据集生成，请重新发起", dataset.targetSize(), dataset.cases(),
                        dataset.startedAt(), now));
            }
        }
        for (EvalRunRecord run : records.list(RUNS, EvalRunRecord.class)) {
            if (EvalRunRecord.RUNNING.equals(run.status())) {
                saveRun(new EvalRunRecord(run.id(), run.kbId(), EvalRunRecord.FAILED,
                        "服务重启中断了评测，请重新发起", run.modes(), run.judge(), run.datasetSize(),
                        run.startedAt(), now, run.report()));
            }
        }
    }

    public void saveDataset(EvalDataset dataset) {
        records.put(DATASETS, dataset.kbId(), dataset);
    }

    public EvalDataset dataset(String kbId) {
        return records.find(DATASETS, kbId, EvalDataset.class).orElse(null);
    }

    public void saveRun(EvalRunRecord run) {
        records.put(RUNS, run.id(), run);
    }

    public EvalRunRecord run(String runId) {
        return records.find(RUNS, runId, EvalRunRecord.class).orElse(null);
    }

    public Map<String, EvalRunRecord> runs() {
        Map<String, EvalRunRecord> runs = new LinkedHashMap<>();
        records.list(RUNS, EvalRunRecord.class).forEach(run -> runs.put(run.id(), run));
        return runs;
    }
}
