package com.aihub.rag.search;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;

import org.junit.jupiter.api.Test;

/**
 * 内嵌向量检索验证：余弦排序与隔离性。
 */
class InMemoryVectorStoreTest {

    @Test
    void nearestVectorRanksFirst() {
        InMemoryVectorStore store = new InMemoryVectorStore();
        store.replaceDoc("kb1", "d1", Map.of(
                "c1", new float[]{1f, 0f, 0f},
                "c2", new float[]{0f, 1f, 0f}));
        store.replaceDoc("kb1", "d2", Map.of(
                "c3", new float[]{0.9f, 0.1f, 0f}));

        var hits = store.search("kb1", new float[]{1f, 0f, 0f}, 3);

        assertEquals("c1", hits.get(0).id());
        assertEquals(1, hits.get(0).rank());
        assertEquals("c3", hits.get(1).id()); // 与查询夹角更小
        assertTrue(hits.get(1).score() > 0.99f);
        assertEquals(3, hits.size());
    }

    @Test
    void knowledgeBasesAreIsolated() {
        InMemoryVectorStore store = new InMemoryVectorStore();
        store.replaceDoc("kb1", "d1", Map.of("c1", new float[]{1f, 0f}));
        var hits = store.search("kb2", new float[]{1f, 0f}, 5);
        assertTrue(hits.isEmpty(), "不同知识库之间不应串数据");
    }

    @Test
    void replaceDocIsIdempotent() {
        InMemoryVectorStore store = new InMemoryVectorStore();
        store.replaceDoc("kb1", "d1", Map.of("c1", new float[]{1f, 0f}));
        store.replaceDoc("kb1", "d1", Map.of("c9", new float[]{0f, 1f}));
        var hits = store.search("kb1", new float[]{1f, 0f}, 5);
        assertTrue(hits.stream().noneMatch(h -> h.id().equals("c1")),
                "旧切片向量应被整体替换，不应再命中");
        assertEquals("c9", hits.get(0).id());
    }
}
