package com.aihub.rag.search;

/** 检索命中：id + 得分 + 名次（rank 从 1 开始） */
public record ScoredId(String id, double score, int rank) {
}
