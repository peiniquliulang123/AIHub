package com.aihub.rag.api;

import java.util.List;
import java.util.Map;

import com.aihub.rag.eval.EvalDataset;
import com.aihub.rag.eval.EvalRunRecord;
import com.aihub.rag.eval.EvalService;
import com.aihub.rag.eval.EvalStore;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 评测 API：
 * <pre>
 *   POST /v1/kb/{kbId}/eval/dataset/generate  异步生成评测集（LLM 从切片生成问题+标准答案）
 *   GET  /v1/kb/{kbId}/eval/dataset           数据集状态与内容
 *   POST /v1/kb/{kbId}/eval/run               异步执行消融评测（FULL/NO_RERANK/VECTOR_ONLY/BM25_ONLY）
 *   GET  /v1/kb/{kbId}/eval/runs/{runId}      运行状态与指标报告
 *   GET  /v1/kb/{kbId}/eval/runs              运行列表
 * </pre>
 */
@RestController
@RequestMapping("/v1/kb/{kbId}/eval")
public class EvalController {

    private final EvalService evalService;
    private final EvalStore evalStore;
    private final com.aihub.rag.store.InMemoryRagStore store;

    public EvalController(EvalService evalService, EvalStore evalStore,
                          com.aihub.rag.store.InMemoryRagStore store) {
        this.evalService = evalService;
        this.evalStore = evalStore;
        this.store = store;
    }

    public record GenerateDatasetReq(Integer questionsPerChunk) {
    }

    public record RunEvalReq(List<String> modes, Boolean judge) {
    }

    @PostMapping("/dataset/generate")
    public ResponseEntity<Object> generate(@PathVariable String kbId,
                                           @RequestBody(required = false) GenerateDatasetReq req) {
        requireKb(kbId);
        int qpc = req == null || req.questionsPerChunk() == null ? 1
                : Math.min(Math.max(req.questionsPerChunk(), 1), 3);
        boolean started = evalService.startDatasetGeneration(kbId, qpc);
        if (!started) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of("error", "数据集正在生成中，请稍后查询"));
        }
        return ResponseEntity.accepted().body(Map.of("status", "GENERATING", "questionsPerChunk", qpc));
    }

    @GetMapping("/dataset")
    public EvalDataset dataset(@PathVariable String kbId) {
        EvalDataset dataset = evalStore.dataset(kbId);
        if (dataset == null) {
            throw new IllegalArgumentException("该知识库尚未生成评测数据集");
        }
        return dataset;
    }

    @PostMapping("/run")
    public ResponseEntity<Object> run(@PathVariable String kbId, @RequestBody RunEvalReq req) {
        requireKb(kbId);
        List<String> modes = req.modes() == null || req.modes().isEmpty()
                ? List.of("FULL", "NO_RERANK", "VECTOR_ONLY", "BM25_ONLY") : req.modes();
        String runId = evalService.startRun(kbId, modes, Boolean.TRUE.equals(req.judge()));
        return ResponseEntity.accepted().body(Map.of("runId", runId, "modes", modes));
    }

    @GetMapping("/runs/{runId}")
    public EvalRunRecord runStatus(@PathVariable String kbId, @PathVariable String runId) {
        EvalRunRecord run = evalStore.run(runId);
        if (run == null || !run.kbId().equals(kbId)) {
            throw new IllegalArgumentException("评测运行不存在: " + runId);
        }
        return run;
    }

    @GetMapping("/runs")
    public List<EvalRunRecord> runs(@PathVariable String kbId) {
        return evalStore.runs().values().stream()
                .filter(r -> r.kbId().equals(kbId))
                .toList();
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Object> invalidRequest(IllegalArgumentException error) {
        return ResponseEntity.badRequest().body(Map.of("error", error.getMessage()));
    }

    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<Object> notReady(IllegalStateException error) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", error.getMessage()));
    }

    private void requireKb(String kbId) {
        store.kb(kbId).orElseThrow(() -> new IllegalArgumentException("知识库不存在: " + kbId));
    }
}
