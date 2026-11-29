package com.aihub.rag.store;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import com.aihub.rag.kb.Chunk;
import com.aihub.rag.kb.Document;
import com.aihub.rag.kb.DocumentStatus;
import com.aihub.rag.kb.KnowledgeBase;
import jakarta.annotation.PostConstruct;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/** PostgreSQL is the authoritative store; mutations publish their revision in the same transaction. */
@Component
@DependsOnDatabaseInitialization
public class JdbcRagStore implements RagStore {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;

    public JdbcRagStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        tx = new TransactionTemplate(new DataSourceTransactionManager(Objects.requireNonNull(jdbc.getDataSource())));
    }

    @PostConstruct
    public void recoverInterruptedUploads() {
        for (Document doc : jdbc.query("SELECT * FROM document WHERE status NOT IN ('READY','FAILED')",
                (rs, row) -> document(rs))) {
            updateDocStatus(doc.id(), DocumentStatus.FAILED, "服务重启中断入库，请使用文档 retry 接口重试原始资料");
        }
    }

    public KnowledgeBase createKb(String name) {
        long now = System.currentTimeMillis();
        KnowledgeBase kb = new KnowledgeBase(UUID.randomUUID().toString(), name, Instant.ofEpochMilli(now));
        jdbc.update("INSERT INTO knowledge_base(id,name,created_at_ms,revision) VALUES (?,?,?,0)", kb.id(), name, now);
        return kb;
    }

    public Optional<KnowledgeBase> kb(String id) {
        return jdbc.query("SELECT * FROM knowledge_base WHERE id=?", (rs, row) -> knowledgeBase(rs), id)
                .stream().findFirst();
    }

    public List<KnowledgeBase> knowledgeBases() {
        return jdbc.query("SELECT * FROM knowledge_base ORDER BY created_at_ms,id", (rs, row) -> knowledgeBase(rs));
    }

    public long revision(String id) {
        return jdbc.query("SELECT revision FROM knowledge_base WHERE id=?", (rs, row) -> rs.getLong(1), id)
                .stream().findFirst().orElse(0L);
    }

    public Document createDoc(String kbId, String name) {
        return tx.execute(status -> {
            long now = System.currentTimeMillis();
            Document doc = new Document(UUID.randomUUID().toString(), kbId, name, DocumentStatus.UPLOADED,
                    null, 0, Instant.ofEpochMilli(now), Instant.ofEpochMilli(now));
            jdbc.update("INSERT INTO document(id,kb_id,name,status,chunk_count,created_at_ms,updated_at_ms) "
                    + "VALUES (?,?,?,'UPLOADED',0,?,?)", doc.id(), kbId, name, now, now);
            changed(kbId);
            return doc;
        });
    }

    public Optional<Document> doc(String id) {
        return jdbc.query("SELECT * FROM document WHERE id=?", (rs, row) -> document(rs), id).stream().findFirst();
    }

    public void updateDocStatus(String id, DocumentStatus status) { updateDocStatus(id, status, null); }

    public void updateDocStatus(String id, DocumentStatus status, String error) {
        tx.executeWithoutResult(ignored -> {
            if (jdbc.update("UPDATE document SET status=?,error_message=?,updated_at_ms=? WHERE id=?",
                    status.name(), error, System.currentTimeMillis(), id) > 0) {
                changed(doc(id).orElseThrow().kbId());
            }
        });
    }

    public void setChunkCount(String id, int count) {
        jdbc.update("UPDATE document SET chunk_count=?,updated_at_ms=? WHERE id=?", count, System.currentTimeMillis(), id);
    }

    public List<Document> docsOfKb(String id) {
        return jdbc.query("SELECT * FROM document WHERE kb_id=? ORDER BY created_at_ms,id", (rs, row) -> document(rs), id);
    }

    public void replaceDocChunks(List<Chunk> chunks) {
        if (chunks.isEmpty()) { return; }
        Chunk first = chunks.get(0);
        if (chunks.stream().anyMatch(c -> !c.docId().equals(first.docId()) || !c.kbId().equals(first.kbId()))) {
            throw new IllegalArgumentException("切片必须属于同一文档与知识库");
        }
        tx.executeWithoutResult(ignored -> {
            Document doc = doc(first.docId()).orElseThrow(() -> new IllegalArgumentException("文档不存在"));
            if (!doc.kbId().equals(first.kbId())) { throw new IllegalArgumentException("知识库范围不匹配"); }
            jdbc.update("DELETE FROM chunk WHERE doc_id=?", first.docId());
            for (int i = 0; i < chunks.size(); i++) {
                Chunk c = chunks.get(i);
                jdbc.update("INSERT INTO chunk(id,doc_id,kb_id,chunk_order,title_path,content) VALUES (?,?,?,?,?,?)",
                        c.id(), c.docId(), c.kbId(), i, c.titlePath(), c.text());
            }
            changed(first.kbId());
        });
    }

    /** Only published documents can contribute evidence to retrieval. */
    public Optional<Chunk> chunk(String id) {
        return jdbc.query("SELECT c.* FROM chunk c JOIN document d ON d.id=c.doc_id "
                + "WHERE c.id=? AND d.status='READY'", (rs, row) -> chunk(rs), id).stream().findFirst();
    }

    public List<Chunk> chunksOfDoc(String id) {
        return jdbc.query("SELECT * FROM chunk WHERE doc_id=? ORDER BY chunk_order", (rs, row) -> chunk(rs), id);
    }

    public void saveSource(String docId, DocumentSource source) {
        String type = source.text() ? "TEXT" : "FILE";
        tx.executeWithoutResult(ignored -> {
            int inserted = jdbc.update("INSERT INTO document_source(doc_id,source_type,content) VALUES (?,?,?) "
                    + "ON CONFLICT DO NOTHING", docId, type, source.content());
            if (inserted == 0) {
                jdbc.update("UPDATE document_source SET source_type=?,content=? WHERE doc_id=?", type, source.content(), docId);
            }
        });
    }

    public Optional<DocumentSource> source(String id) {
        return jdbc.query("SELECT source_type,content FROM document_source WHERE doc_id=?",
                (rs, row) -> new DocumentSource("TEXT".equals(rs.getString(1)), rs.getBytes(2)), id)
                .stream().findFirst();
    }

    public boolean retryFailedDocument(String id) {
        return Boolean.TRUE.equals(tx.execute(ignored -> {
            int changed = jdbc.update("UPDATE document SET status='UPLOADED',error_message=NULL,updated_at_ms=? "
                    + "WHERE id=? AND status='FAILED'", System.currentTimeMillis(), id);
            if (changed > 0) { changed(doc(id).orElseThrow().kbId()); }
            return changed > 0;
        }));
    }

    private void changed(String kbId) { jdbc.update("UPDATE knowledge_base SET revision=revision+1 WHERE id=?", kbId); }

    private static KnowledgeBase knowledgeBase(ResultSet rs) throws SQLException {
        return new KnowledgeBase(rs.getString("id"), rs.getString("name"), Instant.ofEpochMilli(rs.getLong("created_at_ms")));
    }

    private static Document document(ResultSet rs) throws SQLException {
        return new Document(rs.getString("id"), rs.getString("kb_id"), rs.getString("name"),
                DocumentStatus.valueOf(rs.getString("status")), rs.getString("error_message"), rs.getInt("chunk_count"),
                Instant.ofEpochMilli(rs.getLong("created_at_ms")), Instant.ofEpochMilli(rs.getLong("updated_at_ms")));
    }

    private static Chunk chunk(ResultSet rs) throws SQLException {
        return new Chunk(rs.getString("id"), rs.getString("doc_id"), rs.getString("kb_id"),
                rs.getString("title_path"), rs.getString("content"));
    }
}
