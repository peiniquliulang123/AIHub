package com.aihub.rag.search;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.stereotype.Component;

/**
 * 内嵌向量检索实现：暴力余弦扫描。
 *
 * <p>千级切片 × 1024 维单次扫描在毫秒级完成，个人/小团队规模够用；
 * 切片到十万级时切换 Milvus（HNSW）实现——接口 {@link VectorStore} 不变。
 */
@Component
public class InMemoryVectorStore implements VectorStore {

    /** kbId -> docId -> (chunkId -> vector) */
    private final Map<String, Map<String, Map<String, float[]>>> index = new ConcurrentHashMap<>();

    @Override
    public void replaceDoc(String kbId, String docId, Map<String, float[]> vectorsByChunkId) {
        Map<String, Map<String, float[]>> kb = index.computeIfAbsent(kbId, k -> new ConcurrentHashMap<>());
        Map<String, float[]> doc = new ConcurrentHashMap<>();
        vectorsByChunkId.forEach(doc::put);
        kb.put(docId, doc);
    }

    @Override
    public void removeDoc(String kbId, String docId) {
        Map<String, Map<String, float[]>> kb = index.get(kbId);
        if (kb != null) {
            kb.remove(docId);
        }
    }

    @Override
    public List<ScoredId> search(String kbId, float[] query, int topK) {
        Map<String, Map<String, float[]>> kb = index.get(kbId);
        if (kb == null || kb.isEmpty()) {
            return List.of();
        }
        List<ScoredId> all = new ArrayList<>();
        for (Map<String, float[]> doc : kb.values()) {
            for (Map.Entry<String, float[]> e : doc.entrySet()) {
                all.add(new ScoredId(e.getKey(), cosine(query, e.getValue()), 0));
            }
        }
        all.sort(Comparator.comparingDouble(ScoredId::score).reversed());
        List<ScoredId> out = new ArrayList<>();
        for (int i = 0; i < Math.min(topK, all.size()); i++) {
            ScoredId s = all.get(i);
            out.add(new ScoredId(s.id(), s.score(), i + 1));
        }
        return out;
    }

    /** 余弦相似度（零向量返回 0） */
    static float cosine(float[] a, float[] b) {
        if (a == null || b == null || a.length != b.length) {
            return 0f;
        }
        double dot = 0;
        double normA = 0;
        double normB = 0;
        for (int i = 0; i < a.length; i++) {
            dot += (double) a[i] * b[i];
            normA += (double) a[i] * a[i];
            normB += (double) b[i] * b[i];
        }
        if (normA == 0 || normB == 0) {
            return 0f;
        }
        return (float) (dot / (Math.sqrt(normA) * Math.sqrt(normB)));
    }
}
