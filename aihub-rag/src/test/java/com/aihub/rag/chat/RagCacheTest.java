package com.aihub.rag.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;

import com.aihub.rag.cache.InMemorySemanticCache;
import com.aihub.rag.cache.SemanticCacheProperties;
import com.aihub.rag.config.RagProperties;
import com.aihub.rag.embed.EmbeddingClient;
import com.aihub.rag.kb.Chunk;
import com.aihub.rag.kb.DocumentStatus;
import com.aihub.rag.rerank.RerankClient;
import com.aihub.rag.search.KeywordSearcher;
import com.aihub.rag.search.ScoredId;
import com.aihub.rag.search.VectorStore;
import com.aihub.rag.store.InMemoryRagStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** 检查用户路径真正跳过了网络调用，以及资料更新与失败流不返回旧/残缺答案。 */
class RagCacheTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final InMemoryRagStore store = new InMemoryRagStore();
    private final EmbeddingClient embed = mock(EmbeddingClient.class);
    private final VectorStore vector = mock(VectorStore.class);
    private final KeywordSearcher keyword = mock(KeywordSearcher.class);
    private final RerankClient rerank = mock(RerankClient.class);
    private final GatewayChatClient gateway = mock(GatewayChatClient.class);
    private final InMemorySemanticCache cache = new InMemorySemanticCache(new SemanticCacheProperties(null, null, null, null));
    private final RagChatService chat = new RagChatService(new RagProperties(null, null, null, null, null),
            store, embed, vector, keyword, rerank, gateway, mapper, cache);

    private void seed() throws Exception {
        store.replaceDocChunks(List.of(new Chunk("c1", "doc", "kb", "水泵", "检查水泵")));
        when(embed.embed(anyList())).thenReturn(new float[][] {{1, 0}});
        when(vector.search(eq("kb"), any(), anyInt())).thenReturn(List.of(new ScoredId("c1", 1, 1)));
        when(keyword.search(eq("kb"), anyString(), anyInt())).thenReturn(List.of());
        when(rerank.rerank(anyString(), anyList(), anyInt())).thenReturn(Optional.empty());
        when(gateway.blocking(any())).thenReturn(mapper.readTree("{\"choices\":[{\"message\":{\"content\":\"检查水泵[1]\"}}]}"));
    }

    @Test
    void exactHitSkipsEmbeddingAndGenerationAndSemanticHitSkipsRetrieval() throws Exception {
        seed();
        var original = chat.answer("kb", "E203 故障");
        assertThat(chat.answer("kb", "  E203  故障  ")).isEqualTo(original);
        assertThat(chat.answer("kb", "E203 该怎么维修？")).isEqualTo(original);
        verify(embed, times(2)).embed(anyList());
        verify(vector, times(1)).search(anyString(), any(), anyInt());
        verify(gateway, times(1)).blocking(any());
        assertThat(cache.stats().exactHits()).isEqualTo(1);
        assertThat(cache.stats().semanticHits()).isEqualTo(1);
    }

    @Test
    void documentChangeInvalidatesAnswerAndEvaluationAlwaysGenerates() throws Exception {
        seed();
        chat.answer("kb", "E203 故障");
        store.createDoc("kb", "新规程");
        chat.answer("kb", "E203 故障");
        var retrieval = chat.retrieve("kb", "E203 故障", RagChatService.RetrievalMode.FULL);
        chat.answer("E203 故障", retrieval);
        verify(gateway, times(3)).blocking(any());
        assertThat(cache.stats().size()).isEqualTo(1);
    }

    @Test
    void streamingReusesCompleteCachedAnswerWithoutCallingUpstream() throws Exception {
        seed();
        chat.answer("kb", "E203 故障");
        SseEmitter emitter = mock(SseEmitter.class);
        chat.streamAnswer("kb", "E203 故障", emitter);
        verify(gateway, never()).streaming(any(), any());
        verify(emitter, times(3)).send(any(SseEmitter.SseEventBuilder.class));
        verify(emitter).complete();
    }

    @Test
    void interruptedStreamDoesNotPopulateCache() throws Exception {
        seed();
        doAnswer(call -> {
            Consumer<String> consumer = call.getArgument(1);
            consumer.accept("{\"choices\":[{\"delta\":{\"content\":\"半句\"}}]}");
            throw new IllegalStateException("连接中断");
        }).when(gateway).streaming(any(Map.class), any());
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                () -> chat.streamAnswer("kb", "E203 故障", mock(SseEmitter.class)));
        assertThat(cache.stats().size()).isZero();
    }
}
