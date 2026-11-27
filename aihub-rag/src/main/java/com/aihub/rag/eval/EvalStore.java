package com.aihub.rag.eval;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.stereotype.Component;

/**
 * 评测产物内存存储（数据集按知识库、运行记录按 runId）。
 */
@Component
public class EvalStore {

    private final Map<String, EvalDataset> datasets = new ConcurrentHashMap<>();
    private final Map<String, EvalRunRecord> runs = new ConcurrentHashMap<>();

    public void saveDataset(EvalDataset dataset) {
        datasets.put(dataset.kbId(), dataset);
    }

    public EvalDataset dataset(String kbId) {
        return datasets.get(kbId);
    }

    public void saveRun(EvalRunRecord run) {
        runs.put(run.id(), run);
    }

    public EvalRunRecord run(String runId) {
        return runs.get(runId);
    }

    public Map<String, EvalRunRecord> runs() {
        return runs;
    }
}
