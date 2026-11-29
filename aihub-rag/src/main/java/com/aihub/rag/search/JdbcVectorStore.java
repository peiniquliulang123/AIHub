package com.aihub.rag.search;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/** Durable vectors in PostgreSQL; exact cosine ranking is unchanged, not an ANN index. */
@Component
@DependsOnDatabaseInitialization
public class JdbcVectorStore implements VectorStore {
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final TransactionTemplate tx;

    public JdbcVectorStore(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        tx = new TransactionTemplate(new DataSourceTransactionManager(Objects.requireNonNull(jdbc.getDataSource())));
    }

    public void replaceDoc(String kbId, String docId, Map<String, float[]> vectors) {
        tx.executeWithoutResult(ignored -> {
            removeDoc(kbId, docId);
            for (var entry : vectors.entrySet()) {
                try {
                    String encoded = mapper.writeValueAsString(entry.getValue());
                    int inserted = jdbc.update("INSERT INTO chunk_vector(chunk_id,embedding) "
                            + "SELECT id,? FROM chunk WHERE id=? AND doc_id=? AND kb_id=?",
                            encoded, entry.getKey(), docId, kbId);
                    if (inserted != 1) { throw new IllegalArgumentException("向量切片不属于指定文档"); }
                } catch (JsonProcessingException e) {
                    throw new IllegalStateException("向量序列化失败", e);
                }
            }
        });
    }

    public void removeDoc(String kbId, String docId) {
        jdbc.update("DELETE FROM chunk_vector WHERE chunk_id IN (SELECT id FROM chunk WHERE kb_id=? AND doc_id=?)", kbId, docId);
    }

    public List<ScoredId> search(String kbId, float[] query, int topK) {
        List<ScoredId> hits = jdbc.query("SELECT v.chunk_id,v.embedding FROM chunk_vector v "
                + "JOIN chunk c ON c.id=v.chunk_id JOIN document d ON d.id=c.doc_id WHERE c.kb_id=? AND d.status='READY'",
                (rs, row) -> {
                    try {
                        return new ScoredId(rs.getString(1), InMemoryVectorStore.cosine(query,
                                mapper.readValue(rs.getString(2), float[].class)), 0);
                    } catch (JsonProcessingException e) { throw new IllegalStateException("持久化向量无法读取", e); }
                }, kbId);
        hits.sort(Comparator.comparingDouble(ScoredId::score).reversed().thenComparing(ScoredId::id));
        List<ScoredId> ranked = new ArrayList<>();
        for (int i = 0; i < Math.min(topK, hits.size()); i++) {
            ranked.add(new ScoredId(hits.get(i).id(), hits.get(i).score(), i + 1));
        }
        return ranked;
    }
}
