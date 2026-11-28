package com.aihub.rag.eval;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import com.aihub.rag.chat.RagChatService;
import com.aihub.rag.config.RagProperties;
import com.aihub.rag.embed.EmbeddingClient;
import com.aihub.rag.kb.Chunk;
import com.aihub.rag.kb.Document;
import com.aihub.rag.kb.DocumentStatus;
import com.aihub.rag.store.InMemoryRagStore;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.stereotype.Component;
import jakarta.annotation.PreDestroy;

/**
 * 评测编排：
 * <ol>
 *   <li><b>数据集生成</b>：对知识库每个切片用 LLM 生成 1..n 个「答案完全包含在该切片中」的问题，
 *       并生成标准答案——goldenChunkId 在生成时即记录（合成评测 + 人工抽检校准的标准做法）</li>
 *   <li><b>消融运行</b>：同一数据集分别在 FULL / NO_RERANK / VECTOR_ONLY / BM25_ONLY
 *       四种检索模式下打分，产出 recall@5 / MRR@10 / 答案正确率（LLM-as-judge）对比报告</li>
 * </ol>
 *
 * <p>同一问题的查询向量在模式间复用，embedding 调用量降为 1/4。
 */
@Component
public class EvalService {

    private static final Logger log = LoggerFactory.getLogger(EvalService.class);
    private static final int MIN_CHUNK_CHARS = 60;

    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "eval-worker");
        t.setDaemon(true);
        return t;
    });

    private final RagProperties properties;
    private final InMemoryRagStore store;
    private final EvalStore evalStore;
    private final RagChatService ragChatService;
    private final EmbeddingClient embeddingClient;
    private final com.aihub.rag.chat.GatewayChatClient gatewayChatClient;
    private final ObjectMapper objectMapper;

    public EvalService(RagProperties properties, InMemoryRagStore store, EvalStore evalStore,
                       RagChatService ragChatService, EmbeddingClient embeddingClient,
                       com.aihub.rag.chat.GatewayChatClient gatewayChatClient, ObjectMapper objectMapper) {
        this.properties = properties;
        this.store = store;
        this.evalStore = evalStore;
        this.ragChatService = ragChatService;
        this.embeddingClient = embeddingClient;
        this.gatewayChatClient = gatewayChatClient;
        this.objectMapper = objectMapper;
    }

    // ---------------------------------------------------------------- 数据集生成

    public synchronized boolean startDatasetGeneration(String kbId, int questionsPerChunk) {
        EvalDataset existing = evalStore.dataset(kbId);
        if (existing != null && EvalDataset.GENERATING.equals(existing.status())) {
            return false;
        }
        List<Chunk> chunks = allChunks(kbId).stream()
                .filter(c -> c.text() != null && c.text().strip().length() >= MIN_CHUNK_CHARS)
                .toList();
        EvalDataset started = new EvalDataset(kbId, EvalDataset.GENERATING, null,
                chunks.size() * questionsPerChunk, List.of(), Instant.now(), null);
        evalStore.saveDataset(started);
        executor.submit(() -> generateDataset(started, chunks, questionsPerChunk));
        return true;
    }

    private void generateDataset(EvalDataset started, List<Chunk> chunks, int questionsPerChunk) {
        String kbId = started.kbId();
        try {
            List<EvalCase> cases = new ArrayList<>();
            for (Chunk chunk : chunks) {
                for (int j = 0; j < questionsPerChunk; j++) {
                    try {
                        String question = llm("根据以下资料片段，生成一个用户可能会问的问题。要求：答案必须完全包含在资料片段中；"
                                + "只输出问题本身，不要编号、引号或任何解释。\n\n资料片段：\n" + chunk.text());
                        if (question == null || question.isBlank()) {
                            continue;
                        }
                        question = stripNoise(question);
                        if (question.isBlank()) {
                            continue;
                        }
                        String goldenAnswer = llm("根据资料片段回答下面的问题，不超过 100 字，只输出答案本身。\n\n资料片段：\n"
                                + chunk.text() + "\n\n问题：" + question);
                        if (goldenAnswer.isBlank()) {
                            continue;
                        }
                        cases.add(new EvalCase(UUID.randomUUID().toString(), question,
                                List.of(chunk.id()), List.of(chunk.docId()), "fact", goldenAnswer));
                    } catch (Exception e) {
                        log.warn("[eval] 单条用例生成失败（跳过）: {}", e.getMessage());
                    }
                }
            }
            if (cases.isEmpty()) {
                throw new IllegalStateException("未生成有效评测用例，请确认存在 READY 且不少于 60 字的切片，并检查模型输出");
            }
            evalStore.saveDataset(new EvalDataset(kbId, EvalDataset.READY, null,
                    started.targetSize(), List.copyOf(cases), started.startedAt(), Instant.now()));
            log.info("[eval] 数据集生成完成: kbId={} cases={}", kbId, cases.size());
        } catch (Exception e) {
            log.error("[eval] 数据集生成失败: kbId={}", kbId, e);
            evalStore.saveDataset(new EvalDataset(kbId, EvalDataset.FAILED, e.getMessage(),
                    started.targetSize(), List.of(), started.startedAt(), Instant.now()));
        }
    }

    private List<Chunk> allChunks(String kbId) {
        List<Chunk> out = new ArrayList<>();
        for (Document doc : store.docsOfKb(kbId)) {
            if (doc.status() == DocumentStatus.READY) {
                out.addAll(store.chunksOfDoc(doc.id()));
            }
        }
        return out;
    }

    // ---------------------------------------------------------------- 消融运行

    public String startRun(String kbId, List<String> modes, boolean judge) {
        // 启动前拒绝非法模式，并冻结请求，避免后台执行受到调用方修改影响。
        List<String> selectedModes = modes.stream()
                .map(RagChatService.RetrievalMode::valueOf).map(Enum::name).distinct().toList();
        if (selectedModes.isEmpty()) {
            throw new IllegalArgumentException("至少选择一种检索模式");
        }
        EvalDataset dataset = evalStore.dataset(kbId);
        if (dataset == null || !EvalDataset.READY.equals(dataset.status()) || dataset.cases().isEmpty()) {
            throw new IllegalStateException("评测数据集不存在或未就绪，先生成数据集");
        }
        String runId = UUID.randomUUID().toString();
        evalStore.saveRun(new EvalRunRecord(runId, kbId, EvalRunRecord.RUNNING, null,
                selectedModes, judge, dataset.cases().size(), Instant.now(), null, null));
        executor.submit(() -> runEval(runId, kbId, dataset, selectedModes, judge));
        return runId;
    }

    private void runEval(String runId, String kbId, EvalDataset dataset, List<String> modes, boolean judge) {
        try {
            Map<String, double[]> accums = new LinkedHashMap<>(); // mode -> [recallSum, mrrSum, correctSum, count, rerankCount]
            int done = 0;
            for (EvalCase tc : dataset.cases()) {
                float[] queryVec = modes.stream().anyMatch(m -> !m.equals("BM25_ONLY"))
                        ? embeddingClient.embed(List.of(tc.question()))[0] : null;
                Set<String> golden = Set.copyOf(tc.goldenChunkIds());
                for (String modeName : modes) {
                    RagChatService.RetrievalMode mode = RagChatService.RetrievalMode.valueOf(modeName);
                    RagChatService.RetrievalOutput retrieval = ragChatService
                            .retrieve(kbId, tc.question(), mode, queryVec);
                    List<String> ranked = retrieval.rankedChunkIds();
                    double[] acc = accums.computeIfAbsent(modeName, k -> new double[5]);
                    acc[0] += EvalMetrics.recallAtK(ranked, golden, 5);
                    acc[1] += EvalMetrics.mrr(ranked, golden, 10);
                    acc[3] += 1;
                    acc[4] += retrieval.rerankApplied() ? 1 : 0;
                    if (judge && mode == RagChatService.RetrievalMode.FULL) {
                        RagChatService.RagAnswer answer = ragChatService.answer(tc.question(), retrieval);
                        acc[2] += judgeCorrect(tc.question(), tc.goldenAnswer(), answer.answer()) ? 1 : 0;
                    }
                }
                done++;
                if (done % 5 == 0) {
                    log.info("[eval] 进度 {}/{}", done, dataset.cases().size());
                }
            }

            Map<String, EvalRunRecord.ModeReport> report = new LinkedHashMap<>();
            for (Map.Entry<String, double[]> e : accums.entrySet()) {
                double[] acc = e.getValue();
                Double accuracy = judge && acc[3] > 0
                        && e.getKey().equals(RagChatService.RetrievalMode.FULL.name())
                        ? acc[2] / acc[3] : null;
                report.put(e.getKey(), new EvalRunRecord.ModeReport(e.getKey(),
                        acc[0] / acc[3], acc[1] / acc[3], accuracy, (int) acc[3], (int) acc[4]));
            }
            evalStore.saveRun(new EvalRunRecord(runId, kbId, EvalRunRecord.FINISHED, null,
                    modes, judge, dataset.cases().size(), evalStore.run(runId).startedAt(), Instant.now(), report));
            log.info("[eval] 运行完成: runId={}", runId);
        } catch (Exception e) {
            log.error("[eval] 运行失败: runId={}", runId, e);
            EvalRunRecord old = evalStore.run(runId);
            evalStore.saveRun(new EvalRunRecord(runId, kbId, EvalRunRecord.FAILED, e.getMessage(),
                    old == null ? modes : old.modes(), judge,
                    old == null ? 0 : old.datasetSize(), old == null ? Instant.now() : old.startedAt(),
                    Instant.now(), old == null ? null : old.report()));
        }
    }

    /** LLM-as-judge：依据标准答案判定系统回答正误，仅输出 JSON */
    private boolean judgeCorrect(String question, String goldenAnswer, String answer) {
        String prompt = "你是评测裁判。判断「系统回答」与「标准答案」在事实层面是否一致（措辞可以不同）。"
                + "只输出 JSON，不要任何解释：{\"correct\": true} 或 {\"correct\": false}。\n\n"
                + "问题：" + question + "\n标准答案：" + goldenAnswer + "\n系统回答：" + answer;
        String out = llm(prompt);
        try {
            int brace = out.indexOf('{');
            if (brace >= 0) {
                JsonNode node = objectMapper.readTree(out.substring(brace));
                if (node.path("correct").isBoolean()) {
                    return node.path("correct").booleanValue();
                }
            }
        } catch (java.io.IOException ignore) {
            // 裁判解析失败由下方统一终止本次运行，不生成看似有效的分数。
        }
        // 格式错误是裁判失败，不能伪装成答错或因为解释中包含 true 就算答对。
        throw new IllegalStateException("评测裁判未返回有效的 correct 布尔值");
    }

    // ---------------------------------------------------------------- LLM 工具

    private String llm(String prompt) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", "user");
        message.put("content", prompt);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", properties.effectiveGateway().model());
        body.put("stream", false);
        body.put("messages", List.of(message));
        JsonNode root = gatewayChatClient.blocking(body);
        String content = root.path("choices").path(0).path("message").path("content").asText("").strip();
        return stripNoise(content);
    }

    private String stripNoise(String text) {
        return text == null ? "" : text.strip().replaceFirst("^\\d+[.、）)]\\s*", "")
                .replaceAll("^[\"“]|[\"”]$", "").strip();
    }

    @PreDestroy
    public void close() {
        executor.shutdownNow();
    }
}
