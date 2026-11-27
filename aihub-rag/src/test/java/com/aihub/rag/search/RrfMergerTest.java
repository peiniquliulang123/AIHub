package com.aihub.rag.search;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

/**
 * RRF 融合公式验证：score = Σ 1/(k + rank)，双路名次互补。
 */
class RrfMergerTest {

    @Test
    void dualHitsRankHigherThanSingleHits() {
        List<ScoredId> vector = List.of(
                new ScoredId("a", 0.9, 1),
                new ScoredId("b", 0.8, 2),
                new ScoredId("c", 0.7, 3));
        List<ScoredId> keyword = List.of(
                new ScoredId("b", 12.3, 1),
                new ScoredId("d", 9.1, 2));

        List<RrfMerger.Merged> merged = RrfMerger.merge(vector, keyword, 60, 10);

        // b 同时出现在两路（2+1 名）→ 得分最高
        assertEquals("b", merged.get(0).chunkId());
        assertEquals(1.0 / 62 + 1.0 / 61, merged.get(0).rrfScore(), 1e-9);
        assertEquals(2, merged.get(0).vectorRank());
        assertEquals(1, merged.get(0).keywordRank());

        // a 只有向量路命中
        assertEquals("a", merged.get(1).chunkId());
        assertNull(merged.get(1).keywordRank());

        // d 只有关键词路命中
        assertTrue(merged.stream().anyMatch(m -> m.chunkId().equals("d")
                && m.vectorRank() == null && m.keywordRank() == 2));
    }

    @Test
    void respectsTopN() {
        List<ScoredId> vector = List.of(
                new ScoredId("a", 0.9, 1), new ScoredId("b", 0.8, 2),
                new ScoredId("c", 0.7, 3), new ScoredId("d", 0.6, 4));
        List<RrfMerger.Merged> merged = RrfMerger.merge(vector, List.of(), 60, 2);
        assertEquals(2, merged.size());
    }
}
