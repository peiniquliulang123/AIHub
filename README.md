# AIHub · 企业级 AI 应用平台

> Java 自研的企业级 AI 应用平台：**模型网关 → RAG 知识库 → 工作流编排 → Agent**，对标 Dify / 扣子（Coze）的核心链路，支持私有化部署，附带可复现的评测体系。

上传企业文档，配置一个应用，即可获得带引用溯源的知识库问答；在画布上拖拽节点，即可编排「检索 → 判断 → 工具调用」的自动化流程；所有模型调用经统一网关完成限流、熔断降级与成本计量。

## ✨ 功能特性

- 🚪 **模型网关**：OpenAI 兼容协议统一接入 Qwen / DeepSeek / GLM；SSE 流式转发；令牌桶限流（W2）；熔断降级（W2）；Token 用量与成本落 ClickHouse（W2）；语义缓存（W8）
- 📚 **知识库 RAG**（W3-W4）：Tika 解析 → 结构化切片（父子块）→ BGE-M3 向量化 → Milvus；BM25 + 向量双路召回、RRF 融合（k=60）→ BGE-Reranker 精排；答案带 [1][2] 引用溯源
- 🧩 **工作流编排**（W6-W7）：自研 DSL 与 DAG 调度引擎（拓扑排序 + 就绪队列），支持并行分支、条件分支、节点级超时重试、**断点恢复**；执行事件 SSE 实时推送
- 🤖 **Agent**（W7）：Function Calling 任务循环 + MCP 协议接入工具市场；多轮记忆（窗口 + 滚动摘要）
- 📊 **评测体系**（W5）：自建评测集，指标 recall@k / MRR / 答案正确性（LLM-as-judge + 人工抽检校准）；消融实验报告（去 Reranker / 去 BM25 / 缓存开关对比）

## 🏗 架构

```
  admin-web (Vue3) ──▶ aihub-app ──▶ aihub-gateway ──▶ Qwen / DeepSeek / GLM
                          │    ▲
                     Kafka   SSE
                          ▼    │
                      aihub-worker
  存储：MySQL · Redis · Milvus · Elasticsearch · ClickHouse
```

- `aihub-gateway`：独立进程，长连接 + 高 QPS，无状态可水平扩容（**W1 已实现**）
- `aihub-app`：应用编排、知识库、Agent、评测的模块化单体（规划中）
- `aihub-worker`：文档解析/切片/向量化等异步批任务，Kafka 驱动（规划中）

详细设计见 [docs/design/总体设计.md](docs/design/总体设计.md)。

## 🚀 快速开始（W1：模型网关）

前置：JDK 17+、Maven 3.9+；准备任一供应商的 API Key（阿里云百炼 / DeepSeek / 智谱，免费额度即可）。

```powershell
# 1. 设置供应商 API Key（环境变量，不落盘）
$env:DASHSCOPE_API_KEY = "sk-xxxx"      # 或 DEEPSEEK_API_KEY / ZHIPU_API_KEY

# 2. 启动网关
mvn -pl aihub-gateway spring-boot:run

# 3. 流式对话验证（另一个终端）
$body = '{"model":"qwen-plus","stream":true,"messages":[{"role":"user","content":"用一句话介绍你自己"}]}'
curl.exe -N -X POST http://localhost:8080/v1/chat/completions -H "Content-Type: application/json" -d $body
```

当前网关能力：

- OpenAI 兼容入站（`POST /v1/chat/completions`），`stream` 参数自动切换阻塞/流式
- 按 `model` 字段路由到供应商（路由表见 `application.yml`）
- SSE 逐 chunk 透传，`[DONE]` 结束；错误统一返回 OpenAI 错误协议
- 入站 API Key 鉴权：配置 `AIHUB_API_KEY` 后生效，未配置为开发模式

## 📊 评测报告

（占位：W5 结束时回填消融实验表格，含评测集构建方法）

## ⚠️ Non-Goals

明确不做：多租户/计费、复杂 RBAC、绘画与语音、Code 解释器、K8s 生产部署。
理由：把有限时间集中在四个难点上——编排引擎、评测体系、网关治理、检索链路质量。

## 🗺 Roadmap

- [x] W1 模型网关骨架：OpenAI 兼容入站 + SSE 流式
- [ ] W2 多模型路由增强：限流熔断 + 用量计量 + JDK 21 虚拟线程
- [ ] W3 知识库入库链路（解析 → 切片 → 向量化）
- [ ] W4 混合检索 + 引用溯源 + 对话应用
- [ ] W5 评测框架与基线报告（300 条评测集）
- [ ] W6 工作流 DSL + DAG 调度引擎
- [ ] W7 断点恢复 + Agent（FC + MCP）
- [ ] W8 语义缓存 + 消融实验 + 一键部署 + v0.1.0

## License

MIT
