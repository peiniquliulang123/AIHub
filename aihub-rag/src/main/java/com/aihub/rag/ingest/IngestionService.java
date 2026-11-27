package com.aihub.rag.ingest;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import com.aihub.rag.config.RagProperties;
import com.aihub.rag.embed.EmbeddingClient;
import com.aihub.rag.kb.Chunk;
import com.aihub.rag.kb.Document;
import com.aihub.rag.kb.DocumentStatus;
import com.aihub.rag.search.InMemoryVectorStore;
import com.aihub.rag.search.KeywordSearcher;
import com.aihub.rag.search.VectorStore;
import com.aihub.rag.store.InMemoryRagStore;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.stereotype.Component;

/**
 * 异步入库流水线（文档状态机驱动）：
 * <pre>
 * UPLOADED -> PARSING -> CHUNKING -> EMBEDDING -> INDEXING -> READY
 *     \_________________________________________any error________/ ^ FAILED(error)
 * </pre>
 *
 * <p>每一步落状态，失败即 FAILED 并保留 error，可重新上传重试；
 * 每步幂等（docId 维度原子替换切片/向量/索引），重试不会产生重复数据。
 * Kafka 驱动的独立 worker 为部署阶段演进项（当前进程内线程池隔离）。
 */
@Component
public class IngestionService {

    private static final Logger log = LoggerFactory.getLogger(IngestionService.class);

    private final ExecutorService executor = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "ingest-worker");
        t.setDaemon(true);
        return t;
    });

    private final RagProperties properties;
    private final InMemoryRagStore store;
    private final DocumentParser parser;
    private final Chunker chunker;
    private final EmbeddingClient embeddingClient;
    private final VectorStore vectorStore;
    private final KeywordSearcher keywordSearcher;

    public IngestionService(RagProperties properties, InMemoryRagStore store, DocumentParser parser,
                            Chunker chunker, EmbeddingClient embeddingClient,
                            VectorStore vectorStore, KeywordSearcher keywordSearcher) {
        this.properties = properties;
        this.store = store;
        this.parser = parser;
        this.chunker = chunker;
        this.embeddingClient = embeddingClient;
        this.vectorStore = vectorStore;
        this.keywordSearcher = keywordSearcher;
    }

    /** 提交纯文本文档（txt/markdown 直传） */
    public void submitText(Document doc, String content) {
        executor.submit(() -> ingest(doc.id(), doc.kbId(), doc.name(), () -> content));
    }

    /** 提交文件（PDF/Word 等，worker 内解析） */
    public void submitFile(Document doc, byte[] bytes) {
        executor.submit(() -> ingest(doc.id(), doc.kbId(), doc.name(), () ->
                parser.parse(new java.io.ByteArrayInputStream(bytes))));
    }

    private void ingest(String docId, String kbId, String docName, java.util.function.Supplier<String> content) {
        try {
            // 1) 解析
            store.updateDocStatus(docId, DocumentStatus.PARSING);
            String text = content.get();

            // 2) 切片
            store.updateDocStatus(docId, DocumentStatus.CHUNKING);
            List<Chunker.ChunkDraft> drafts = chunker.chunk(docName, text);
            if (drafts.isEmpty()) {
                throw new IllegalStateException("切片结果为空（文档可能为空或全是空白）");
            }
            List<Chunk> chunks = new ArrayList<>();
            for (Chunker.ChunkDraft draft : drafts) {
                chunks.add(new Chunk(UUID.randomUUID().toString(), docId, kbId,
                        draft.titlePath(), draft.text()));
            }
            store.replaceDocChunks(chunks);
            store.setChunkCount(docId, chunks.size());

            // 3) 向量化（批量，429 退避重试在 client 内）
            store.updateDocStatus(docId, DocumentStatus.EMBEDDING);
            List<String> texts = chunks.stream().map(Chunk::text).toList();
            float[][] vectors = embeddingClient.embed(texts);
            Map<String, float[]> vectorsByChunkId = new LinkedHashMap<>();
            for (int i = 0; i < chunks.size(); i++) {
                vectorsByChunkId.put(chunks.get(i).id(), vectors[i]);
            }
            vectorStore.replaceDoc(kbId, docId, vectorsByChunkId);

            // 4) 关键词索引
            store.updateDocStatus(docId, DocumentStatus.INDEXING);
            keywordSearcher.replaceDoc(kbId, docId, chunks, docName);

            // 5) 完成
            store.updateDocStatus(docId, DocumentStatus.READY);
            log.info("文档入库完成: docId={} chunks={}", docId, chunks.size());
        } catch (Exception e) {
            log.error("文档入库失败: docId={}", docId, e);
            store.updateDocStatus(docId, DocumentStatus.FAILED, e.getMessage());
        }
    }
}
