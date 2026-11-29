package com.aihub.rag.store;

import java.util.List;
import java.util.Optional;

import com.aihub.rag.kb.Chunk;
import com.aihub.rag.kb.Document;
import com.aihub.rag.kb.DocumentStatus;
import com.aihub.rag.kb.KnowledgeBase;

/** Knowledge metadata and original upload ownership; indexes are derived from these records. */
public interface RagStore {
    KnowledgeBase createKb(String name);
    Optional<KnowledgeBase> kb(String kbId);
    List<KnowledgeBase> knowledgeBases();
    long revision(String kbId);
    Document createDoc(String kbId, String name);
    Optional<Document> doc(String docId);
    void updateDocStatus(String docId, DocumentStatus status);
    void updateDocStatus(String docId, DocumentStatus status, String error);
    void setChunkCount(String docId, int count);
    List<Document> docsOfKb(String kbId);
    void replaceDocChunks(List<Chunk> chunks);
    Optional<Chunk> chunk(String chunkId);
    List<Chunk> chunksOfDoc(String docId);
    void saveSource(String docId, DocumentSource source);
    Optional<DocumentSource> source(String docId);
    boolean retryFailedDocument(String docId);

    record DocumentSource(boolean text, byte[] content) { }
}
