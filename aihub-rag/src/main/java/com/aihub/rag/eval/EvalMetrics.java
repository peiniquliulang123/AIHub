package com.aihub.rag.eval;

import java.util.List;
import java.util.Set;

/**
 * 检索指标：
 * <ul>
 *   <li>recall@k：golden 切片是否出现在最终排序前 k 位（命中任一即记 1）</li>
 *   <li>MRR：首个 golden 切片排名倒数的均值（未命中记 0），衡量排序质量</li>
 * </ul>
 */
public final class EvalMetrics {

    private EvalMetrics() {
    }

    public static double recallAtK(List<String> ranked, Set<String> golden, int k) {
        if (golden.isEmpty()) {
            return 0;
        }
        for (int i = 0; i < Math.min(k, ranked.size()); i++) {
            if (golden.contains(ranked.get(i))) {
                return 1;
            }
        }
        return 0;
    }

    public static double mrr(List<String> ranked, Set<String> golden, int maxRank) {
        for (int i = 0; i < Math.min(maxRank, ranked.size()); i++) {
            if (golden.contains(ranked.get(i))) {
                return 1.0 / (i + 1);
            }
        }
        return 0;
    }
}
