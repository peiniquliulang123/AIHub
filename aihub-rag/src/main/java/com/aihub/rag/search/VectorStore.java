package com.aihub.rag.search;

import java.util.List;
import java.util.Map;

/**
 * 向量存储抽象。
 *
 * <p>当前实现：{@link InMemoryVectorStore}（暴力余弦，千级切片规模够用且零依赖）。
 * 部署阶段接入 Milvus（HNSW 索引）时新增实现类并切换装配，检索语义不变——
 *这正是「双路召回 + 融合」链路可以独立演进的原因。
 */
public interface VectorStore {

    /** 原子替换某文档的全部向量（重入库幂等） */
    void replaceDoc(String kbId, String docId, Map<String, float[]> vectorsByChunkId);

    void removeDoc(String kbId, String docId);

    /** 向量近邻检索，返回按相似度降序的 topK */
    List<ScoredId> search(String kbId, float[] query, int topK);
}
