package com.aihub.rag.store;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;

import com.aihub.rag.kb.Chunk;
import com.aihub.rag.kb.DocumentStatus;
import com.aihub.rag.search.JdbcVectorStore;
import com.aihub.rag.support.TestDatabase;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

class JdbcRagStoreTest {
    @Test
    void failedReplacementRollsBackChunksVectorsAndRevision() {
        var jdbc = TestDatabase.jdbc();
        var store = new JdbcRagStore(jdbc);
        var vector = new JdbcVectorStore(jdbc, new ObjectMapper());
        String kb = store.createKb("kb").id();
        String doc = store.createDoc(kb, "doc").id();
        store.replaceDocChunks(List.of(new Chunk("c1", doc, kb, "path", "original")));
        vector.replaceDoc(kb, doc, Map.of("c1", new float[] {1, 0}));
        store.updateDocStatus(doc, DocumentStatus.READY);
        long revision = store.revision(kb);

        assertThatThrownBy(() -> store.replaceDocChunks(List.of(new Chunk("duplicate", doc, kb, "p", "a"),
                new Chunk("duplicate", doc, kb, "p", "b")))).isInstanceOf(RuntimeException.class);
        assertThat(store.chunksOfDoc(doc)).extracting(Chunk::id).containsExactly("c1");
        assertThat(vector.search(kb, new float[] {1, 0}, 5)).hasSize(1);
        assertThat(store.revision(kb)).isEqualTo(revision);

        assertThatThrownBy(() -> vector.replaceDoc(kb, doc, Map.of("wrong", new float[] {0, 1})))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(vector.search(kb, new float[] {1, 0}, 5)).extracting(hit -> hit.id()).containsExactly("c1");
    }

    @Test
    void restartPreservesUploadsAndOnlyOneRetryClaimsAFailedDocument() {
        var jdbc = TestDatabase.jdbc();
        var store = new JdbcRagStore(jdbc);
        String kb = store.createKb("kb").id();
        String doc = store.createDoc(kb, "original.md").id();
        byte[] content = "原始资料".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        store.saveSource(doc, new RagStore.DocumentSource(true, content));
        store.updateDocStatus(doc, DocumentStatus.EMBEDDING);
        var restarted = new JdbcRagStore(jdbc);
        restarted.recoverInterruptedUploads();

        assertThat(restarted.doc(doc).orElseThrow().status()).isEqualTo(DocumentStatus.FAILED);
        assertThat(restarted.source(doc).orElseThrow().content()).isEqualTo(content);
        assertThat(restarted.retryFailedDocument(doc)).isTrue();
        assertThat(store.retryFailedDocument(doc)).isFalse();
        assertThat(store.doc(doc).orElseThrow().status()).isEqualTo(DocumentStatus.UPLOADED);
    }
}
