package com.aihub.rag.config;

import java.util.List;
import java.util.Map;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * RAG 应用配置（application.yml 中 aihub.rag 前缀）。
 */
@ConfigurationProperties(prefix = "aihub.rag")
public record RagProperties(
        List<String> apiKeys,
        Gateway gateway,
        Dashscope dashscope,
        Rag rag,
        Agent agent) {

    /** Agent 配置：MCP 自托管服务器地址 + FC 循环轮次上限 */
    public record Agent(String mcpServerUrl, Boolean mcpEnabled, Integer maxRounds) {
    }

    /** 生成阶段：所有对话请求经 aihub-gateway 转发 */
    public record Gateway(String baseUrl, String apiKey, String model) {
    }

    /** 非对话类 AI 能力：embedding 与 rerank（DashScope 原生接口） */
    public record Dashscope(String baseUrl, String apiKey, String embeddingModel, Integer embeddingDimensions,
                            String rerankBaseUrl, String rerankModel, Boolean rerankEnabled) {
    }

    /** 检索参数 */
    public record Rag(Integer chunkSizeChars, Integer chunkOverlapChars, Integer vectorTopK, Integer keywordTopK,
                      Integer rrfK, Integer rerankTopN, Integer finalTopN, Integer embeddingBatchSize) {
    }

    public List<String> effectiveApiKeys() {
        return apiKeys == null ? List.of()
                : apiKeys.stream().filter(k -> k != null && !k.isBlank()).toList();
    }

    public Gateway effectiveGateway() {
        if (gateway == null) {
            return new Gateway("http://localhost:18080", "", "qwen-plus");
        }
        String url = gateway.baseUrl() == null ? "http://localhost:18080" : gateway.baseUrl();
        String key = gateway.apiKey() == null ? "" : gateway.apiKey();
        String model = gateway.model() == null ? "qwen-plus" : gateway.model();
        return new Gateway(url, key, model);
    }

    public Dashscope effectiveDashscope() {
        if (dashscope == null) {
            return new Dashscope("https://dashscope.aliyuncs.com", "", "text-embedding-v3",
                    1024, "https://dashscope.aliyuncs.com/api/v1/services/rerank/text-rerank/text-rerank",
                    "gte-rerank-v2", false);
        }
        String base = dashscope.baseUrl() == null ? "https://dashscope.aliyuncs.com" : dashscope.baseUrl();
        String key = dashscope.apiKey() == null ? "" : dashscope.apiKey();
        String embModel = dashscope.embeddingModel() == null ? "text-embedding-v3" : dashscope.embeddingModel();
        Integer dims = dashscope.embeddingDimensions() == null ? 1024 : dashscope.embeddingDimensions();
        String rerankUrl = dashscope.rerankBaseUrl() == null
                ? base + "/api/v1/services/rerank/text-rerank/text-rerank" : dashscope.rerankBaseUrl();
        String rerankModel = dashscope.rerankModel() == null ? "gte-rerank-v2" : dashscope.rerankModel();
        Boolean rerankOn = dashscope.rerankEnabled() == null ? false : dashscope.rerankEnabled();
        return new Dashscope(base, key, embModel, dims, rerankUrl, rerankModel, rerankOn);
    }

    public Agent effectiveAgent() {
        if (agent == null) {
            return new Agent("http://localhost:18081/mcp", true, 5);
        }
        return new Agent(
                agent.mcpServerUrl() == null ? "http://localhost:18081/mcp" : agent.mcpServerUrl(),
                agent.mcpEnabled() == null ? true : agent.mcpEnabled(),
                agent.maxRounds() == null ? 5 : agent.maxRounds());
    }

    public Rag effectiveRag() {
        if (rag == null) {
            return new Rag(600, 60, 20, 20, 60, 10, 4, 10);
        }
        return new Rag(
                rag.chunkSizeChars() == null ? 600 : rag.chunkSizeChars(),
                rag.chunkOverlapChars() == null ? 60 : rag.chunkOverlapChars(),
                rag.vectorTopK() == null ? 20 : rag.vectorTopK(),
                rag.keywordTopK() == null ? 20 : rag.keywordTopK(),
                rag.rrfK() == null ? 60 : rag.rrfK(),
                rag.rerankTopN() == null ? 10 : rag.rerankTopN(),
                rag.finalTopN() == null ? 4 : rag.finalTopN(),
                rag.embeddingBatchSize() == null ? 10 : rag.embeddingBatchSize());
    }
}
