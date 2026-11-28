package com.aihub.rag.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.util.List;
import java.util.Optional;
import java.util.stream.IntStream;

import com.aihub.rag.config.RagProperties;
import com.aihub.rag.cache.SemanticCache;
import com.aihub.rag.embed.EmbeddingClient;
import com.aihub.rag.kb.Chunk;
import com.aihub.rag.rerank.RerankClient;
import com.aihub.rag.search.KeywordSearcher;
import com.aihub.rag.search.ScoredId;
import com.aihub.rag.search.VectorStore;
import com.aihub.rag.store.InMemoryRagStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

/** 第十名是真实评测窗口的一部分；返回给回答模型的引用仍受 finalTopN 限制。 */
class RagRetrievalTest {

    private final EmbeddingClient embed = mock(EmbeddingClient.class);
    private final VectorStore vector = mock(VectorStore.class);
    private final KeywordSearcher keyword = mock(KeywordSearcher.class);
    private final RerankClient rerank = mock(RerankClient.class);
    private final InMemoryRagStore store = new InMemoryRagStore();
    private final RagChatService chat = new RagChatService(new RagProperties(null, null, null, null, null),
            store, embed, vector, keyword, rerank, mock(GatewayChatClient.class), new ObjectMapper(), mock(SemanticCache.class));
    private final List<ScoredId> hits = IntStream.rangeClosed(1, 12)
            .mapToObj(i -> new ScoredId("c" + i, 1.0 / i, i)).toList();

    private void seed() {
        store.replaceDocChunks(hits.stream().map(h -> new Chunk(h.id(), "doc", "kb", "运维", h.id())).toList());
        when(vector.search(eq("kb"), any(), anyInt())).thenReturn(hits);
        when(keyword.search(eq("kb"), anyString(), anyInt())).thenReturn(hits);
    }

    @Test
    void fullReranksBeyondFifthWhileKeepingFourSources() {
        seed();
        when(rerank.rerank(eq("问题"), anyList(), eq(10))).thenReturn(Optional.of(hits.subList(0, 10)));
        var out = chat.retrieve("kb", "问题", RagChatService.RetrievalMode.FULL, new float[] {1});
        assertThat(out.rankedChunkIds()).hasSize(10).endsWith("c10");
        assertThat(out.sources()).hasSize(4);
        assertThat(out.rerankApplied()).isTrue();
        verify(rerank).rerank(eq("问题"), argThat(candidates -> candidates.size() == 12), eq(10));
    }

    @Test
    void failedRerankKeepsTenRrfRanksAndReportsFallback() {
        seed();
        when(rerank.rerank(anyString(), anyList(), anyInt())).thenReturn(Optional.empty());
        var full = chat.retrieve("kb", "问题", RagChatService.RetrievalMode.FULL, new float[] {1});
        var noRerank = chat.retrieve("kb", "问题", RagChatService.RetrievalMode.NO_RERANK, new float[] {1});
        assertThat(full.rankedChunkIds()).hasSize(10).endsWith("c10");
        assertThat(full.rankedChunkIds()).isEqualTo(noRerank.rankedChunkIds());
        assertThat(full.rerankApplied()).isFalse();
    }

    @Test
    void bm25OnlyUsesNoVectorInfrastructure() {
        seed();
        var out = chat.retrieve("kb", "问题", RagChatService.RetrievalMode.BM25_ONLY);
        assertThat(out.rankedChunkIds()).hasSize(10);
        verifyNoInteractions(embed, vector, rerank);
    }
}
