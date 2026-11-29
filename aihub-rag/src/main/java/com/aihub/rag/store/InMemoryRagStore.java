package com.aihub.rag.store;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import com.aihub.rag.kb.Chunk;
import com.aihub.rag.kb.Document;
import com.aihub.rag.kb.DocumentStatus;
import com.aihub.rag.kb.KnowledgeBase;

/**
 * Isolated in-memory fixture for mechanism tests. Production is wired to JdbcRagStore.
 */
public class InMemoryRagStore implements RagStore {

    private final Map<String, KnowledgeBase> kbs = new ConcurrentHashMap<>();
    private final Map<String, Document> docs = new ConcurrentHashMap<>();
    private final Map<String, List<String>> kbDocIds = new ConcurrentHashMap<>();
    private final Map<String, Chunk> chunks = new ConcurrentHashMap<>();
    private final Map<String, List<String>> docChunkIds = new ConcurrentHashMap<>();
    private final Map<String, AtomicLong> revisions = new ConcurrentHashMap<>();
    private final Map<String, DocumentSource> sources = new ConcurrentHashMap<>();

    // ---------------------------------------------------------------- KB

    public KnowledgeBase createKb(String name) {
        KnowledgeBase kb = new KnowledgeBase(UUID.randomUUID().toString(), name, Instant.now());
        kbs.put(kb.id(), kb);
        return kb;
    }

    public Optional<KnowledgeBase> kb(String kbId) {
        return Optional.ofNullable(kbs.get(kbId));
    }

    public List<KnowledgeBase> knowledgeBases() {
        return kbs.values().stream().sorted(java.util.Comparator.comparing(KnowledgeBase::createdAt)).toList();
    }

    /** 资料版本只由入库状态和切片写入者推进，缓存不能自行判断资料是否过期。 */
    public long revision(String kbId) {
        return revisions.computeIfAbsent(kbId, key -> new AtomicLong()).get();
    }

    private void changed(String kbId) {
        revisions.computeIfAbsent(kbId, key -> new AtomicLong()).incrementAndGet();
    }

    // ---------------------------------------------------------------- Document

    public Document createDoc(String kbId, String name) {
        Document doc = new Document(UUID.randomUUID().toString(), kbId, name,
                DocumentStatus.UPLOADED, null, 0, Instant.now(), Instant.now());
        docs.put(doc.id(), doc);
        changed(kbId);
        List<String> ids = kbDocIds.computeIfAbsent(kbId, k -> new ArrayList<>());
        synchronized (ids) {
            if (!ids.contains(doc.id())) {
                ids.add(doc.id());
            }
        }
        return doc;
    }

    public Optional<Document> doc(String docId) {
        return Optional.ofNullable(docs.get(docId));
    }

    public void updateDocStatus(String docId, DocumentStatus status) {
        updateDocStatus(docId, status, null);
    }

    public void updateDocStatus(String docId, DocumentStatus status, String error) {
        docs.computeIfPresent(docId, (k, old) -> new Document(old.id(), old.kbId(), old.name(),
                status, error, status == DocumentStatus.READY ? old.chunkCount() : old.chunkCount(),
                old.createdAt(), Instant.now()));
        doc(docId).ifPresent(doc -> changed(doc.kbId()));
    }

    public void setChunkCount(String docId, int count) {
        docs.computeIfPresent(docId, (k, old) -> new Document(old.id(), old.kbId(), old.name(),
                old.status(), old.error(), count, old.createdAt(), Instant.now()));
    }

    public List<Document> docsOfKb(String kbId) {
        List<String> ids = kbDocIds.getOrDefault(kbId, List.of());
        List<Document> out = new ArrayList<>();
        synchronized (ids) {
            for (String id : ids) {
                Document d = docs.get(id);
                if (d != null) {
                    out.add(d);
                }
            }
        }
        return out;
    }

    // ---------------------------------------------------------------- Chunk

    /** 原子替换某文档的全部切片（重入库幂等） */
    public void replaceDocChunks(List<Chunk> newChunks) {
        if (newChunks.isEmpty()) {
            return;
        }
        String docId = newChunks.get(0).docId();
        List<String> oldIds = docChunkIds.remove(docId);
        if (oldIds != null) {
            oldIds.forEach(chunks::remove);
        }
        List<String> ids = new ArrayList<>();
        for (Chunk c : newChunks) {
            chunks.put(c.id(), c);
            ids.add(c.id());
        }
        docChunkIds.put(docId, ids);
        changed(newChunks.get(0).kbId());
    }

    public Optional<Chunk> chunk(String chunkId) {
        return Optional.ofNullable(chunks.get(chunkId));
    }

    public List<Chunk> chunksOfDoc(String docId) {
        List<Chunk> out = new ArrayList<>();
        for (String id : docChunkIds.getOrDefault(docId, List.of())) {
            Chunk c = chunks.get(id);
            if (c != null) {
                out.add(c);
            }
        }
        return out;
    }

    public void saveSource(String docId, DocumentSource source) { sources.put(docId, source); }
    public Optional<DocumentSource> source(String docId) { return Optional.ofNullable(sources.get(docId)); }
    public synchronized boolean retryFailedDocument(String docId) {
        Document doc = docs.get(docId);
        if (doc == null || doc.status() != DocumentStatus.FAILED) { return false; }
        updateDocStatus(docId, DocumentStatus.UPLOADED);
        return true;
    }
}
