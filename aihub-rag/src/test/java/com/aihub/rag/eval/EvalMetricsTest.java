package com.aihub.rag.eval;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.Set;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

/** 固定人工排名作参照，避免评测数字随实现自证。 */
class EvalMetricsTest {

    private final List<String> ranked = IntStream.rangeClosed(1, 12).mapToObj(i -> "c" + i).toList();

    @Test
    void recallIncludesFifthButExcludesSixth() {
        assertEquals(1, EvalMetrics.recallAtK(ranked, Set.of("c5"), 5));
        assertEquals(0, EvalMetrics.recallAtK(ranked, Set.of("c6"), 5));
    }

    @Test
    void multipleAcceptableSourcesUseDocumentedAnyHitSemantics() {
        assertEquals(1, EvalMetrics.recallAtK(ranked, Set.of("c2", "absent"), 5));
        assertEquals(0, EvalMetrics.recallAtK(ranked, Set.of("absent"), 5));
    }

    @Test
    void mrrUsesFirstRelevantRankAndIncludesTenth() {
        assertEquals(0.5, EvalMetrics.mrr(ranked, Set.of("c2", "c5"), 10));
        assertEquals(0.1, EvalMetrics.mrr(ranked, Set.of("c10"), 10));
        assertEquals(0, EvalMetrics.mrr(ranked, Set.of("c11"), 10));
    }

    @Test
    void emptyInputsAndZeroWindowHaveNoHit() {
        assertEquals(0, EvalMetrics.recallAtK(List.of(), Set.of("c1"), 5));
        assertEquals(0, EvalMetrics.recallAtK(ranked, Set.of(), 5));
        assertEquals(0, EvalMetrics.recallAtK(ranked, Set.of("c1"), 0));
        assertEquals(0, EvalMetrics.mrr(List.of(), Set.of("c1"), 10));
        assertEquals(0, EvalMetrics.mrr(ranked, Set.of(), 10));
        assertEquals(0, EvalMetrics.mrr(ranked, Set.of("c1"), 0));
    }

    @Test
    void shortRankingsDoNotPadMissingResults() {
        assertEquals(1, EvalMetrics.recallAtK(List.of("c1"), Set.of("c1"), 5));
        assertEquals(1, EvalMetrics.mrr(List.of("c1"), Set.of("c1"), 10));
    }
}
