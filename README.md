# AIHub · 企业级 AI 应用平台

> Java 自研的企业级 AI 应用平台：**模型网关 → RAG 知识库 → 工作流编排 → Agent**，对标 Dify / 扣子（Coze）的核心链路，支持私有化部署，附带可复现的评测体系。

上传企业文档，配置一个应用，即可获得带引用溯源的知识库问答；后续版本支持画布编排「检索 → 判断 → 工具调用」的自动化流程；所有模型调用经统一网关完成限流、熔断降级与成本计量。

## ✨ 功能特性

- 🚪 **模型网关（W1-W2 已实现）**：OpenAI 兼容协议统一接入 Qwen / DeepSeek / GLM；SSE 流式透传；令牌桶限流（apiKey+model 维度，内存实现，Redis Lua 实现就绪待接入）；Resilience4j 按供应商熔断 + 备用模型降级链；上游 429/5xx 指数退避重试（尊重 Retry-After）；用量异步批量落盘（JSONL，首 token 延迟 / tokens / 供应商全记录）
- 📚 **知识库 RAG（W3-W4 已实现）**：Tika 解析（PDF/Word/MD/TXT）→ 结构化切片（Markdown 标题路径作上下文）→ text-embedding-v3 (1024维) 向量化；**双路召回**：内嵌向量库（余弦）+ Lucene BM25（SmartCN 分词）→ **RRF 融合（k=60）** → gte-rerank-v2 精排（未开通自动降级 RRF）；答案带 [n] 引用溯源（精确到小节标题路径）
- 🧩 **工作流编排（W6 代码完成，待端到端验收）**：自研 DSL + DAG 前沿调度引擎，支持并行分支、条件分支（未选中分支 SKIPPED 传播）、断点恢复（保留 SUCCEEDED 输出重跑其余）；节点执行器 SPI（start/template/llm/knowledge_retrieval）
- 🤖 **Agent（W7 代码完成，待端到端验收）**：Function Calling 任务循环（工具结果回填自纠错、轮次耗尽强制收尾）+ **MCP 协议**（自托管 MCP Server 暴露知识库检索工具 + MCP Client 握手/工具发现/调用）+ 多轮窗口记忆；trace 逐步记录工具调用明细
- 📊 **评测体系（W5 代码完成，待端到端验收）**：LLM 从切片生成评测集（记录 golden chunk）、recall@5 / MRR@10 / LLM-as-judge 答案正确率、**四种检索模式消融对比**（FULL/NO_RERANK/VECTOR_ONLY/BM25_ONLY）
- 📋 **[开发进度与交接文档](docs/PROGRESS.md)**：精确到验证程度的完成度、待办优先级、环境与踩坑清单

## 🏗 架构

```
  admin-web (Vue3, 规划) ─▶ aihub-rag ─▶ aihub-gateway ─▶ Qwen / DeepSeek / GLM
   （知识库/对话/编排 API）     │    ▲
                          入库  │    │ SSE
                            ▼    │
                      Tika / 切片 / 向量化（进程内异步流水线）
  AI 能力：text-embedding-v3 · gte-rerank-v2（直连） · 对话走网关
  存储：内嵌（元数据/向量/Lucene 内存索引）· 部署阶段切换 MySQL/Milvus/ES/ClickHouse
```

## 📊 实现状态（诚实清单）

| 组件 | 当前实现（已在本机验证） | 部署阶段升级路径 |
|---|---|---|
| 模型网关 | ✅ 限流/熔断降级/重试/计量全链路真实运行 | 限流切 Redis Lua（实现已就绪）；计量切 ClickHouse |
| 文档解析 | ✅ Tika（MD/TXT 已验证，PDF/Word 同链路） | — |
| 向量检索 | ✅ 内嵌余弦（暴力扫描，千级切片毫秒级） | Milvus（HNSW），接口 `VectorStore` 不变 |
| 关键词检索 | ✅ 内嵌 Lucene BM25 + SmartCN | Elasticsearch（同为 Lucene BM25 语义） |
| Rerank | ✅ gte-rerank-v2 真实调用（未开通/失败自动降级 RRF） | — |
| 元数据存储 | ✅ 内存 | MySQL（表结构见设计文档第 4 节） |
| 入库流水线 | ✅ 进程内异步状态机 | Kafka 独立 worker |
| 前端管理台 | ⏳ 规划（REST API 已完备，curl 可验收） | Vue3 + Element Plus + Vue Flow |

详细设计见 [docs/design/总体设计.md](docs/design/总体设计.md)；样例知识库文档见 [docs/sample/运维知识样例.md](docs/sample/运维知识样例.md)。

## 🚀 快速开始

前置：JDK 17+、Maven 3.9+；百炼 API Key（新用户有免费额度）。

```powershell
# 0. 构建
mvn -B -ntp package -DskipTests

# 1. 一键端到端验收（网关 + RAG 全链路：入库/混合检索/引用溯源/流式）
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\smoke-test-rag.ps1 -ApiKey sk-你的百炼Key

# 2. 仅网关验收（限流/熔断/流式透传）
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\smoke-test.ps1 -ApiKey sk-你的百炼Key

# 3. 手动体验 RAG 对话（另开终端，脚本跑完后服务已停；需手动启动两个 jar）
$env:DASHSCOPE_API_KEY = "sk-xxx"
java -jar aihub-gateway/target/aihub-gateway-0.1.0-SNAPSHOT.jar --server.port=18080 &
java -jar aihub-rag/target/aihub-rag-0.1.0-SNAPSHOT.jar --server.port=18081 &

# 创建知识库并上传文档（PowerShell，body 用 UTF-8 文件避免引号/编码问题）
$kb = Invoke-RestMethod -Method Post http://localhost:18081/v1/kb -Body (@{name='测试库'}|ConvertTo-Json) -ContentType 'application/json; charset=utf-8'
$body = @{title='手册.md'; content=(Get-Content docs/sample/运维知识样例.md -Raw)} | ConvertTo-Json
Invoke-RestMethod -Method Post "http://localhost:18081/v1/kb/$($kb.id)/documents/text" -Body $body -ContentType 'application/json; charset=utf-8'

# 知识库问答（非流式：JSON 含 answer + sources；stream=true 则为 SSE）
$chat = @{question='E203 告警怎么处理？'; stream=$false} | ConvertTo-Json
Invoke-RestMethod -Method Post "http://localhost:18081/v1/kb/$($kb.id)/chat" -Body $chat -ContentType 'application/json; charset=utf-8'
```

关键设计决策（面试深挖点）：

- 限流桶维度为什么是 apiKey+model？容量=qpm 允许分钟级突发、补充速率=qpm/60 的取舍
- 为什么双路召回？BM25 强在专有名词精确匹配（E203 这类告警码），向量强在语义泛化
- 为什么 RRF（k=60）而不是加权分数？两路分数量纲不同（余弦 vs BM25），名次融合免归一化
- 熔断降级为什么只能发生在首字节之前？SSE 无法中途换上游
- 计量为什么走异步批量？写路径绝不能拖垮请求路径（写盘失败仅记日志）

## 📊 评测报告

（占位：W5 结束时回填消融实验表格，含评测集构建方法）

## ⚠️ Non-Goals

明确不做：多租户/计费、复杂 RBAC、绘画与语音、Code 解释器、K8s 生产部署。
理由：把有限时间集中在四个难点上——编排引擎、评测体系、网关治理、检索链路质量。

## 🗺 Roadmap

- [x] W1 模型网关骨架：OpenAI 兼容入站 + SSE 流式
- [x] W2 网关治理：令牌桶限流 + 熔断降级 + 429 重试 + 用量计量
- [x] W3 知识库入库链路（Tika 解析 → 结构化切片 → 向量化 → 状态机）
- [x] W4 混合检索（BM25+向量 RRF 融合 + Reranker 精排）+ 引用溯源 + 对话应用
- [x] W5 评测框架代码（数据集生成 + 指标 + 四模式消融）→ ⏳ 待端到端验收并回填下方评测表
- [x] W6 工作流 DSL + DAG 调度引擎（并行/条件/断点恢复）→ ⏳ 待端到端验收
- [x] W7 Agent（FC 循环 + MCP Server/Client + 窗口记忆）→ ⏳ 待端到端验收
- [ ] W8 语义缓存 + 一键部署 + v0.1.0
- [ ] 部署阶段：Docker Compose（Milvus/ES/MySQL/ClickHouse/Kafka）+ Vue3 管理台 + JDK 21 虚拟线程

## License

MIT
