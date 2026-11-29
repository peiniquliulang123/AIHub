package com.aihub.rag.eval;

import com.aihub.rag.support.TestDatabase;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import com.aihub.rag.chat.GatewayChatClient;
import com.aihub.rag.chat.RagChatService;
import com.aihub.rag.config.RagProperties;
import com.aihub.rag.embed.EmbeddingClient;
import com.aihub.rag.kb.Chunk;
import com.aihub.rag.kb.DocumentStatus;
import com.aihub.rag.store.InMemoryRagStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** 隔离模型随机性，验证异步状态与报告含义，不把桩结果当作检索质量。 */
class EvalServiceTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final InMemoryRagStore store = new InMemoryRagStore();
    private final EvalStore evalStore = new EvalStore(TestDatabase.records());
    private final RagChatService chat = mock(RagChatService.class);
    private final EmbeddingClient embed = mock(EmbeddingClient.class);
    private final GatewayChatClient gateway = mock(GatewayChatClient.class);
    private final EvalService service = new EvalService(new RagProperties(null, null, null, null, null),
            store, evalStore, chat, embed, gateway, mapper);

    @AfterEach
    void close() {
        service.close();
    }

    private void dataset() {
        evalStore.saveDataset(new EvalDataset("kb", EvalDataset.READY, null, 1,
                List.of(new EvalCase("case", "问题", List.of("gold"), List.of("doc"), "fact", "答案")),
                Instant.now(), Instant.now()));
        when(embed.embed(anyList())).thenReturn(new float[][] {{1, 0}});
        when(chat.retrieve(eq("kb"), eq("问题"), any(), any())).thenReturn(
                new RagChatService.RetrievalOutput(List.of(), List.of("other", "gold"), false));
    }

    private EvalRunRecord finished(String id) {
        await().atMost(Duration.ofSeconds(5)).until(() -> !EvalRunRecord.RUNNING.equals(evalStore.run(id).status()));
        return evalStore.run(id);
    }

    @Test
    void disabledJudgeIsUnmeasuredAndModesAreDeduplicated() {
        dataset();
        String id = service.startRun("kb", List.of("FULL", "FULL", "NO_RERANK", "VECTOR_ONLY", "BM25_ONLY"), false);
        EvalRunRecord run = finished(id);
        assertThat(run.status()).isEqualTo(EvalRunRecord.FINISHED);
        assertThat(run.modes()).hasSize(4);
        run.report().values().forEach(r -> {
            assertThat(r.caseCount()).isEqualTo(1);
            assertThat(r.recallAt5()).isEqualTo(1);
            assertThat(r.mrr10()).isEqualTo(0.5);
            assertThat(r.answerAccuracy()).isNull();
            assertThat(r.rerankAppliedCount()).isZero();
        });
        verify(embed, times(1)).embed(anyList());
        verifyNoInteractions(gateway);
    }

    @Test
    void judgeReusesScoredRetrievalAndCountsActualReranking() throws Exception {
        dataset();
        var retrieval = new RagChatService.RetrievalOutput(List.of(), List.of("gold"), true);
        when(chat.retrieve(eq("kb"), eq("问题"), any(), any())).thenReturn(retrieval);
        when(chat.answer("问题", retrieval)).thenReturn(new RagChatService.RagAnswer("答案[1]", List.of()));
        when(gateway.blocking(any())).thenReturn(mapper.readTree(
                "{\"choices\":[{\"message\":{\"content\":\"{\\\"correct\\\":true}\"}}]}"));
        EvalRunRecord run = finished(service.startRun("kb", List.of("FULL"), true));
        assertThat(run.status()).isEqualTo(EvalRunRecord.FINISHED);
        assertThat(run.report().get("FULL").answerAccuracy()).isEqualTo(1);
        assertThat(run.report().get("FULL").rerankAppliedCount()).isEqualTo(1);
        verify(chat).answer("问题", retrieval);
        verify(chat, never()).answer("kb", "问题");
        verify(embed, times(1)).embed(anyList());
    }

    @Test
    void invalidJudgeOutputFailsInsteadOfInventingAccuracy() throws Exception {
        dataset();
        when(chat.answer(eq("问题"), any(RagChatService.RetrievalOutput.class)))
                .thenReturn(new RagChatService.RagAnswer("答案", List.of()));
        when(gateway.blocking(any())).thenReturn(mapper.readTree(
                "{\"choices\":[{\"message\":{\"content\":\"maybe true\"}}]}"));
        EvalRunRecord run = finished(service.startRun("kb", List.of("FULL"), true));
        assertThat(run.status()).isEqualTo(EvalRunRecord.FAILED);
        assertThat(run.error()).contains("correct");
        assertThat(run.report()).isNull();
    }

    @Test
    void bm25OnlyNeverEmbedsAndUnknownModesNeverQueue() {
        dataset();
        assertThrows(IllegalArgumentException.class, () -> service.startRun("kb", List.of("UNKNOWN"), false));
        assertThat(evalStore.runs()).isEmpty();
        EvalRunRecord run = finished(service.startRun("kb", List.of("BM25_ONLY"), false));
        assertThat(run.status()).isEqualTo(EvalRunRecord.FINISHED);
        verifyNoInteractions(embed);
    }

    @Test
    void generationWithoutReadyChunksFailsAndKeepsStartTime() {
        String kb = store.createKb("空库").id();
        assertThat(service.startDatasetGeneration(kb, 1)).isTrue();
        Instant started = evalStore.dataset(kb).startedAt();
        await().atMost(Duration.ofSeconds(5)).until(() -> EvalDataset.FAILED.equals(evalStore.dataset(kb).status()));
        assertThat(evalStore.dataset(kb).startedAt()).isEqualTo(started);
        assertThat(evalStore.dataset(kb).cases()).isEmpty();
        verifyNoInteractions(gateway);
    }

    @Test
    void blankAnswersCannotCreateReadyDataset() throws Exception {
        String kb = store.createKb("运维").id();
        var doc = store.createDoc(kb, "手册");
        store.replaceDocChunks(List.of(new Chunk("chunk", doc.id(), kb, "手册", "运维规程".repeat(30))));
        store.updateDocStatus(doc.id(), DocumentStatus.READY);
        when(gateway.blocking(any())).thenReturn(
                mapper.readTree("{\"choices\":[{\"message\":{\"content\":\"如何巡检？\"}}]}"),
                mapper.readTree("{\"choices\":[{\"message\":{\"content\":\" \"}}]}"));
        service.startDatasetGeneration(kb, 1);
        await().atMost(Duration.ofSeconds(5)).until(() -> EvalDataset.FAILED.equals(evalStore.dataset(kb).status()));
        assertThat(evalStore.dataset(kb).targetSize()).isEqualTo(1);
        verify(gateway, times(2)).blocking(any());
        assertThrows(IllegalStateException.class, () -> service.startRun(kb, List.of("FULL"), false));
    }
}
