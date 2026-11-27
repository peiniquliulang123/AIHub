package com.aihub.rag.search;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * RRF（Reciprocal Rank Fusion）双路融合。
 *
 * <p>score(d) = Σ 1/(k + rank_i(d))，k 默认 60：
 * <ul>
 *   <li>名次越靠前贡献越大，且天然抑制「某一路第一名」的过度影响</li>
 *   <li>相比加权分数法，RRF 直接用名次融合，两路分数量纲不同（余弦 vs BM25）也无需归一化</li>
 * </ul>
 */
public final class RrfMerger {

    private RrfMerger() {
    }

    /** 融合结果：chunkId + 融合得分 + 各路名次（未命中的路为 null） */
    public record Merged(String chunkId, double rrfScore, Integer vectorRank, Integer keywordRank) {
    }

    public static List<Merged> merge(List<ScoredId> vectorHits, List<ScoredId> keywordHits,
                                     int k, int topN) {
        Map<String, Merged> merged = new LinkedHashMap<>();
        for (ScoredId hit : vectorHits) {
            merged.computeIfAbsent(hit.id(), id -> new Merged(id, 0.0, null, null));
            Merged m = merged.get(hit.id());
            double add = 1.0 / (k + hit.rank());
            merged.put(hit.id(), new Merged(m.chunkId(), m.rrfScore() + add, hit.rank(), m.keywordRank()));
        }
        for (ScoredId hit : keywordHits) {
            merged.computeIfAbsent(hit.id(), id -> new Merged(id, 0.0, null, null));
            Merged m = merged.get(hit.id());
            double add = 1.0 / (k + hit.rank());
            merged.put(hit.id(), new Merged(m.chunkId(), m.rrfScore() + add, m.vectorRank(), hit.rank()));
        }
        List<Merged> out = new ArrayList<>(merged.values());
        out.sort(Comparator.comparingDouble(Merged::rrfScore).reversed());
        return out.subList(0, Math.min(topN, out.size()));
    }
}
