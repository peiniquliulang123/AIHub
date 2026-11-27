package com.aihub.rag;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/**
 * AIHub 知识库 RAG 应用。
 *
 * <p>链路：文档上传 -> Tika 解析 -> 结构化切片 -> text-embedding-v3 向量化
 * -> 双路检索（内嵌向量库 + Lucene BM25）-> RRF 融合 -> gte-rerank-v2 精排
 * -> 走网关调用大模型生成 -> 答案带 [n] 引用溯源。
 *
 * <p>架构约定：本模块所有模型调用统一走 aihub-gateway（不经供应商直连），
 * embedding/rerank 属非对话类 API，暂直连 DashScope 原生接口。
 */
@SpringBootApplication
@ConfigurationPropertiesScan
public class RagApplication {

    public static void main(String[] args) {
        SpringApplication.run(RagApplication.class, args);
    }
}
