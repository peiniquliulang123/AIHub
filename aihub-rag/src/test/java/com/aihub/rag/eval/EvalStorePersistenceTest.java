package com.aihub.rag.eval;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import com.aihub.rag.store.JdbcRecordStore;
import com.aihub.rag.support.TestDatabase;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class EvalStorePersistenceTest {
    private final JdbcTemplate jdbc = TestDatabase.jdbc();
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();

    private EvalStore freshStore() {
        return new EvalStore(new JdbcRecordStore(new JdbcTemplate(jdbc.getDataSource()), mapper));
    }

    @Test
    void datasetAndCompletedReportSurviveFreshConnection() {
        Instant started = Instant.parse("2026-11-29T02:00:00.123456789Z");
        var dataset = new EvalDataset("kb", EvalDataset.READY, null, 1,
                List.of(new EvalCase("case", "如何处理？", List.of("chunk"), List.of("doc"), "fact", "答案")),
                started, started.plusSeconds(1));
        var report = Map.of("FULL", new EvalRunRecord.ModeReport("FULL", 1.0, 0.5, null, 1, 0));
        var run = new EvalRunRecord("run", "kb", EvalRunRecord.FINISHED, null, List.of("FULL"),
                false, 1, started, started.plusSeconds(2), report);
        EvalStore before = freshStore();
        before.saveDataset(dataset);
        before.saveRun(run);

        EvalStore restarted = freshStore();
        restarted.recoverInterrupted();
        assertThat(restarted.dataset("kb")).isEqualTo(dataset);
        assertThat(restarted.run("run")).isEqualTo(run);
        assertThat(restarted.runs()).containsEntry("run", run);
        restarted.runs().clear();
        assertThat(freshStore().run("run")).isEqualTo(run);
    }

    @Test
    void startupMarksOnlyUnfinishedWorkAndPreservesExistingEvidence() {
        Instant started = Instant.parse("2026-11-29T02:00:00Z");
        var cases = List.of(new EvalCase("partial", "问题", List.of("chunk"), List.of("doc"), "fact", "答案"));
        var partial = Map.of("BM25_ONLY", new EvalRunRecord.ModeReport("BM25_ONLY", 1.0, 1.0, null, 1, 0));
        EvalStore before = freshStore();
        before.saveDataset(new EvalDataset("kb", EvalDataset.GENERATING, null, 5, cases, started, null));
        before.saveRun(new EvalRunRecord("pending", "kb", EvalRunRecord.RUNNING, null,
                List.of("BM25_ONLY"), false, 5, started, null, partial));
        var finished = new EvalRunRecord("done", "kb", EvalRunRecord.FINISHED, null,
                List.of("BM25_ONLY"), false, 1, started, started.plusSeconds(1), partial);
        before.saveRun(finished);

        EvalStore restarted = freshStore();
        assertThat(restarted.dataset("kb").status()).isEqualTo(EvalDataset.GENERATING);
        assertThat(restarted.run("pending").status()).isEqualTo(EvalRunRecord.RUNNING);
        restarted.recoverInterrupted();
        EvalDataset recoveredDataset = restarted.dataset("kb");
        EvalRunRecord recoveredRun = restarted.run("pending");
        assertThat(recoveredDataset.status()).isEqualTo(EvalDataset.FAILED);
        assertThat(recoveredDataset.error()).contains("服务重启");
        assertThat(recoveredDataset.cases()).isEqualTo(cases);
        assertThat(recoveredDataset.startedAt()).isEqualTo(started);
        assertThat(recoveredDataset.finishedAt()).isNotNull();
        assertThat(recoveredRun.status()).isEqualTo(EvalRunRecord.FAILED);
        assertThat(recoveredRun.report()).isEqualTo(partial);
        assertThat(recoveredRun.finishedAt()).isNotNull();
        assertThat(restarted.run("done")).isEqualTo(finished);

        restarted.recoverInterrupted();
        assertThat(freshStore().dataset("kb")).isEqualTo(recoveredDataset);
        assertThat(freshStore().run("pending")).isEqualTo(recoveredRun);
    }
}
