package com.aihub.rag.search;

import java.util.List;
import java.util.Map;

/**
 * 向量存储抽象。
 *
 * <p>生产实现：{@link JdbcVectorStore}（PostgreSQL 持久向量、Java 精确余弦扫描）。
 * {@link InMemoryVectorStore} 保留为机制测试的隔离夹具。
 * 接入 Milvus（HNSW 索引）时新增实现类并切换装配，检索语义不变——
 *这正是「双路召回 + 融合」链路可以独立演进的原因。
 */
public interface VectorStore {

    /** 原子替换某文档的全部向量（重入库幂等） */
    void replaceDoc(String kbId, String docId, Map<String, float[]> vectorsByChunkId);

    void removeDoc(String kbId, String docId);

    /** 向量近邻检索，返回按相似度降序的 topK */
    List<ScoredId> search(String kbId, float[] query, int topK);
}
