# AIHub · 企业级 AI 应用平台

> Java 自研的企业级 AI 应用平台：**模型网关 → RAG 知识库 → 工作流编排 → Agent**，对标 Dify / 扣子（Coze）的核心链路，支持私有化部署，附带可复现的评测体系。

上传企业文档，即可获得带引用溯源的知识库问答；使用 DSL 编排「检索 → 生成 → 条件分支」流程；在同源管理台查看文档、Agent 工具轨迹和评测报告。对话生成经统一网关完成限流、熔断降级与用量计量。

## ✨ 功能特性

- 🚪 **模型网关（W1-W2 已实现）**：OpenAI 兼容协议统一接入 Qwen / DeepSeek / GLM；SSE 流式透传；令牌桶限流（apiKey+model 维度，内存实现，Redis Lua 实现就绪待接入）；Resilience4j 按供应商熔断 + 备用模型降级链；上游 429/5xx 指数退避重试（尊重 Retry-After）；用量异步批量落盘（JSONL，首 token 延迟 / tokens / 供应商全记录）
- 📚 **知识库 RAG（W3-W4 已实现）**：Tika 解析（PDF/Word/MD/TXT）→ 结构化切片（Markdown 标题路径作上下文）→ text-embedding-v3 (1024维) 向量化；**双路召回**：内嵌向量库（余弦）+ Lucene BM25（SmartCN 分词）→ **RRF 融合（k=60）** → gte-rerank-v2 精排（未开通自动降级 RRF）；答案带 [n] 引用溯源（精确到小节标题路径）
- 🧩 **工作流编排（W6 离线端到端验收通过）**：自研 DSL + DAG 前沿调度，支持并行汇聚、条件分支、进程内断点恢复、有界节点重试/超时；SSE 执行事件支持重放；节点执行器 SPI（start/template/llm/knowledge_retrieval）
- 🤖 **Agent（W7 离线端到端验收通过）**：Function Calling 循环 + 实际 **MCP HTTP** 工具发现/调用 + 完整轮次窗口记忆；工具失败回填、轮次耗尽收尾、会话绑定知识库；SSE 输出工具轨迹与答案。内置巡检工具明确返回静态演示数据
- 📊 **评测体系（W5 离线 HTTP 集成验收已补齐，真实模型质量待测）**：LLM 从切片生成评测集（记录 golden chunk）、recall@5 / MRR@10 / LLM-as-judge 答案正确率、**四种检索模式消融对比**（FULL/NO_RERANK/VECTOR_ONLY/BM25_ONLY）；报告记录精排实际生效次数，提供一键评测脚本
- ⚡ **语义缓存（W8 已实现）**：归一化精确命中先于 embedding，相似问答按余弦阈值复用答案与引用；按知识库/资料版本/模型隔离，TTL + LRU 有界存储，提供命中统计；告警码或数值不同不共享答案，评测绕过缓存
- 🧠 **Agent Runtime（W9 已实现）**：把「一次任务」做成可持久化的运行对象——状态机（QUEUED/PLANNING/ACTING/WAITING_APPROVAL/INTERRUPTED/SUCCEEDED/FAILED/CANCELLED/EXPIRED）、每步落盘检查点、**进程重启后从断点 resume**；显式计划 + 四维预算（模型调用/工具调用/token 估算/墙钟）+ **写工具人工审批**（挂起、批准、拒绝都以工具结果回填）+ 一轮多工具并行执行且消息按调用序回填；全部通过 `POST /v1/runtime/runs` 提交并由事件流观察
- 🖥️ **轻量管理台**：无额外前端依赖，随 RAG 服务提供知识库/上传/问答/Agent/工作流/评测/缓存页面；桌面及窄屏浏览器验收通过，密钥只留当前页面内存
- 📖 **[Agent 开发学习与面试指南](docs/interview/AIHub-Agent开发学习与面试指南.md)**：面向熟悉 Java、首次接触本项目的读者，按任务链路讲解工具协议、运行状态、审批恢复、RAG、评测与源码阅读，附复现练习和面试追问
- 📋 **[开发进度与交接文档](docs/PROGRESS.md)**：精确到验证程度的完成度、待办优先级、环境与踩坑清单
- 🗺️ **[开发路线图（W10+）](docs/ROADMAP.md)**：行业难题映射（可靠性/上下文工程/规划/多智能体/轨迹评测/安全/可观测）、里程碑计划、可直接派活的缺陷清单、给 AI 编码助手的执行约定

## 🏗 架构

```
  同源静态管理台 ─────────▶ aihub-rag ─▶ aihub-gateway ─▶ Qwen / DeepSeek / GLM
   （知识库/对话/编排 API）     │    ▲
                          入库  │    │ SSE
                            ▼    │
                      Tika / 切片 / 向量化（进程内异步流水线）
  AI 能力：text-embedding-v3 · gte-rerank-v2（直连） · 对话走网关
  Agent Runtime：运行状态机 → 检查点（./data/runtime/*.json）→ 计划/预算/审批/恢复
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
| 前端管理台 | ✅ 随 RAG jar 提供的静态单页，已浏览器验收 | Vue Flow 可视化画布为后续扩展 |
| 语义缓存 | ✅ 有界内存，精确/语义命中、资料版本失效与统计 | 多实例共享缓存可替换 SemanticCache 实现 |
| Agent Runtime | ✅ 状态机/检查点/预算/审批/并行工具；M1 首批增加幂等键、意图/结果记录、未知写入核实，磁盘快照为文件 JSON | 运行记录切 MySQL + 多实例租约，避免同一 run 被重复接管 |
| 部署 | ✅ 双服务 Dockerfile / Compose，健康检查与本机端口绑定 | 持久化数据库与独立中间件部署 |

详细设计见 [docs/design/总体设计.md](docs/design/总体设计.md)；样例知识库文档见 [docs/sample/运维知识样例.md](docs/sample/运维知识样例.md)。

## 🚀 快速开始

推荐使用 Docker Compose：

```sh
cp .env.example .env
# 编辑 .env，填写 DASHSCOPE_API_KEY 并设置 AIHUB_API_KEY
docker compose up --build -d
docker compose ps
```

Windows PowerShell 可用 `Copy-Item .env.example .env` 复制配置。打开 [管理台](http://localhost:18081/)，在顶部输入 `.env` 的 `AIHUB_API_KEY`（示例值 `sk-aihub-local-dev`），再创建知识库并上传文档。没有百炼 Key 时仍可启动页面、创建知识库和运行基础工作流，向量化及模型功能需要有效 Key。

Compose 默认只向本机暴露 18080/18081；`docker compose down` 停止服务。镜像构建使用 `docker/maven-settings.xml` 的阿里云 Maven 镜像，两个应用共享构建与依赖缓存。**知识库、索引和旧 Agent 会话仍在内存，重启会丢失；新 Runtime 运行记录使用文件快照，恢复取决于数据目录是否保留**；命名卷仅保留网关用量日志。工作流恢复仍仅限进程内；Runtime 可在快照目录保留时恢复，不含跨实例运行接管。

本地开发前置：JDK 17+、Maven 3.9+；模型功能需要百炼 API Key。

```powershell
# 0. 构建
mvn -B -ntp package -DskipTests

# 1. 一键端到端验收（网关 + RAG 全链路：入库/混合检索/引用溯源/流式）
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\smoke-test-rag.ps1 -ApiKey sk-你的百炼Key

# 2. 仅网关验收（限流/熔断/流式透传）
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\smoke-test.ps1 -ApiKey sk-你的百炼Key

# 3. 手动体验 RAG 对话（另开终端，脚本跑完后服务已停；需手动启动两个 jar）
$env:DASHSCOPE_API_KEY = "sk-xxx"
# 分别在两个终端运行，并在每个终端设置 DASHSCOPE_API_KEY
java -jar aihub-gateway/target/aihub-gateway-0.1.0-SNAPSHOT.jar --server.port=18080
java -jar aihub-rag/target/aihub-rag-0.1.0-SNAPSHOT.jar --server.port=18081

# 创建知识库并上传文档（PowerShell，body 用 UTF-8 文件避免引号/编码问题）
$kb = Invoke-RestMethod -Method Post http://localhost:18081/v1/kb -Body (@{name='测试库'}|ConvertTo-Json) -ContentType 'application/json; charset=utf-8'
$body = @{title='手册.md'; content=(Get-Content docs/sample/运维知识样例.md -Raw)} | ConvertTo-Json
Invoke-RestMethod -Method Post "http://localhost:18081/v1/kb/$($kb.id)/documents/text" -Body $body -ContentType 'application/json; charset=utf-8'

# 知识库问答（非流式：JSON 含 answer + sources；stream=true 则为 SSE）
$chat = @{question='E203 告警怎么处理？'; stream=$false} | ConvertTo-Json
Invoke-RestMethod -Method Post "http://localhost:18081/v1/kb/$($kb.id)/chat" -Body $chat -ContentType 'application/json; charset=utf-8'
```

若为本地 RAG 设置了 `AIHUB_RAG_API_KEY`，自托管 MCP 还需显式设置相同的 `AIHUB_MCP_API_KEY`；这是 MCP 端点专用凭证，配置外部 MCP URL 时应使用该端点自己的 Key。Compose 已配置两者一致。

## 工作流、Agent 与缓存验收

`mvn -B -ntp verify` 当前共 **119 项测试**（网关 4 + RAG 115），无需模型 Key。HTTP 集成使用实际入库/索引/调度/MCP/运行时接口，本地模型协议桩提供确定性响应；不据此声称真实模型质量或生产吞吐。

以下脚本针对已启动的服务；未传 KbId 时，工作流/Agent 脚本自行上传样例。真实模型会产生 API 调用。PowerShell 7 使用 `pwsh -NoProfile -File`，Windows PS 5.1 使用 `powershell -NoProfile -ExecutionPolicy Bypass -File`：

```powershell
pwsh -NoProfile -File scripts/smoke-test-workflow.ps1 -ApiKey $env:AIHUB_RAG_API_KEY
pwsh -NoProfile -File scripts/smoke-test-agent.ps1 -ApiKey $env:AIHUB_RAG_API_KEY
pwsh -NoProfile -File scripts/smoke-test-cache.ps1 -ApiKey $env:AIHUB_RAG_API_KEY -KbId '<已入库知识库ID>'
```

工作流支持 `retry: {"max_attempts":2,"timeout_ms":30000}`，最多 5 次尝试，单次超时不超过 300000ms（包含队列等待）。`GET /v1/workflow/runs/{id}/events` 提供 `node_started/node_finished/run_finished` 等 SSE 事件，可用 `after` 参数或 `Last-Event-ID` 重放。生产 DSL 不注册测试用 `fail` 节点。

缓存配置位于 `aihub.rag.cache`：`enabled=true`、`similarity-threshold=0.92`、`ttl-seconds=3600`、`max-entries=1000`。`GET /v1/cache/stats` 查看精确/语义命中、未命中、命中率和淘汰数；`DELETE /v1/cache` 清除答案，累计统计保留。开启 `logging.level.com.aihub.rag.cache=DEBUG` 可查看命中/未命中日志。阈值需要用真实语料校准，缓存命中不等于答案事实正确。

关键设计决策：

- 限流桶维度为什么是 apiKey+model？容量=qpm 允许分钟级突发、补充速率=qpm/60 的取舍
- 为什么双路召回？BM25 强在专有名词精确匹配（E203 这类告警码），向量强在语义泛化
- 为什么 RRF（k=60）而不是加权分数？两路分数量纲不同（余弦 vs BM25），名次融合免归一化
- 熔断降级为什么只能发生在首字节之前？SSE 无法中途换上游
- 计量为什么走异步批量？写路径绝不能拖垮请求路径（写盘失败仅记日志）

## 🧠 Agent Runtime（与 `/v1/agent/chat` 的区别）

`/v1/agent/chat` 是**同步**的工具调用循环：请求返回即结束，崩了就没了，没有预算概念。
`/v1/runtime/runs` 是**运行**驱动：提交即返回，每推进一步落盘检查点，可审批、可取消、可恢复。

```text
QUEUED → PLANNING → ACTING ─┬→ SUCCEEDED
                            ├→ FAILED
                            ├→ CANCELLED
                            ├→ EXPIRED            （预算耗尽，去掉 tools 强制收尾）
                            ├→ WAITING_APPROVAL ──审批──→ ACTING
                            └→ INTERRUPTED        （重启扫描标记）──resume──→ ACTING
```

```powershell
$h = @{ Authorization = "Bearer $env:AIHUB_RAG_API_KEY" }
# 1. 看当前工具与审批要求
Invoke-RestMethod http://localhost:18081/v1/runtime/tools -Headers $h
# 2. 提交任务（立即返回 202 + runId）
$run = Invoke-RestMethod -Method Post http://localhost:18081/v1/runtime/runs -Headers $h `
  -ContentType 'application/json; charset=utf-8' `
  -Body (@{kbId=$kb.id; question='算一下 (12+8)*3/5，并给结果建个工单'}|ConvertTo-Json)
# 3. 轮询状态；写工具会让运行停在 WAITING_APPROVAL
Invoke-RestMethod "http://localhost:18081/v1/runtime/runs/$($run.id)" -Headers $h
# 4. 审批（toolCallId 来自 pendingApprovals）
Invoke-RestMethod -Method Post "http://localhost:18081/v1/runtime/runs/$($run.id)/approve" -Headers $h `
  -ContentType 'application/json' -Body (@{toolCallId='call_1'; approved=$true}|ConvertTo-Json)
# 5. 事件流（支持 after 游标与 Last-Event-ID 重放）
Invoke-WebRequest "http://localhost:18081/v1/runtime/runs/$($run.id)/events?after=0" -Headers $h
```

**四维预算**（`aihub.runtime.*`）：模型调用数、工具调用数、token 估算、墙钟 deadline。耗尽不是异常：
去掉 `tools` 再问一次拿到收尾答案，状态记为 `EXPIRED` —— 与 `FAILED` 区分开（任务没出错，只是被截断）。
预算是**有界超出**：收尾调用多花 1 次模型调用，一批并行工具可能一次超出批次大小。

**写工具审批**：`sideEffect=true` 或出现在 `approval-tools` 名单里的工具，执行前整批挂起
（工具尚不执行）。每次批准只执行对应调用，后续拒绝不回滚之前已批准的写入；批准/拒绝都会以工具结果回填，拒绝时模型应改路而不是重试。
审批全部完成后，整批 tool 消息**按模型给出的调用顺序**一次性回填，保证 `tool_call_id` 配对。

**崩溃恢复**：启动时核查所有非终态，包括部分审批：纯待审批批次继续等待，存在写意图但没有确认结果的运行进入 **NEEDS_RECONCILE**，其他中断进入 INTERRUPTED。启动不自动重跑；显式 resume 会先恢复旧批次，完整配对后才继续请求模型。

### M1 首批：写调用幂等与未知结果核实

- 幂等键由运行时根据 runId + toolCallId 生成 SHA-256，经过 ToolContext 传入，不使用模型提供的键；空/重复调用 ID 在执行前拒绝。
- 写工具执行前先保存 tool_intent 与参数、审批决定；结果确认后保存 tool_result_recorded，再按原调用顺序整批回填。意图与结果仍在运行快照中，不是独立 WAL，也没有新增 fsync 或多实例租约。
- 写后异常或保存结果失败不能当作“确定未执行”。resume 只调用工具的只读 recoverResult；查不到就继续等待核实，不静默重放。查询可见 uncertainCalls（调用 ID、工具、参数与幂等键）。
- 人工核实通过 POST /v1/runtime/runs/{id}/reconcile 提交 toolCallId 和 result；相同结果重复提交幂等，不允许覆盖已确认结果。核实全部完成后显式 resume；若仍有未批准调用，会继续等待审批。审批策略变严时也重新走审批。
- 已取消的运行仍可补录未知写入的核实事实，状态保持 CANCELLED，不恢复模型或写工具。记录人工结果不代表系统自动验证了外部事实，调用者应先在业务系统核查。
- 内置 TicketStore 目前仍是内存实现：有键的创建原子去重，同键不同参数拒绝。完整进程重启丢失业务记录时，无法确认的意图需要人工核实；这不是跨系统 exactly-once。

~~~powershell
# 先查询 uncertainCalls，并到业务系统核查实际结果，再记录已核实事实
Invoke-RestMethod -Method Post "http://localhost:18081/v1/runtime/runs/$($run.id)/reconcile" -Headers $h `
  -ContentType 'application/json; charset=utf-8' `
  -Body (@{toolCallId='call_1'; result='已核实：业务记录 T-1 存在'}|ConvertTo-Json)
# 核实不会自动执行后续步骤；显式继续
Invoke-RestMethod -Method Post "http://localhost:18081/v1/runtime/runs/$($run.id)/resume" -Headers $h
~~~

本批不含步骤级重试与补偿登记，M1 整体仍在进行中。Runtime 快照默认位于容器文件系统，现有 Compose 未挂载运行数据卷；重建容器不会保留这些文件，需要自行配置持久卷后再声称跨容器恢复。

设计细节与已知限制见 [docs/design/运行时设计.md](docs/design/运行时设计.md)。

## 📊 评测报告

W5 已有不依赖 API Key 的回归测试和 HTTP 集成测试（模型端点使用本地协议桩），用于检查入库、生成评测集、四模式评测和报告契约。**这些结果不能作为真实模型质量或消融收益的数据。**

真实评测使用 `docs/sample/` 下三份运维文档，先等待全部入库 READY，再从不少于 60 字的切片生成问题与标准答案，保存来源 chunk/doc ID。应人工抽检生成的 QA；合成问题与单片来源不覆盖多跳和所有等价答案来源。

```powershell
mvn -B -ntp verify
# 事先在本机设置 DASHSCOPE_API_KEY；密钥不写进脚本和报告
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\smoke-test-eval.ps1
# macOS / Linux 安装 PowerShell 7 后：
# pwsh -NoProfile -File scripts/smoke-test-eval.ps1
# 可选：-NoJudge（只测检索）、-QuestionsPerChunk 2、-ReportPath logs/eval-report.json
```

脚本启动并清理网关/RAG 进程，上传样例、轮询生成与运行状态，输出四模式报告，并将原始数据集和报告保存在 `logs/eval-report-*.json`（已 gitignore）。默认使用 qwen-plus / text-embedding-v3 / gte-rerank-v2，会产生真实 API 调用；`-NoJudge` 仍需模型生成 QA。

| 模式 | recall@5 | MRR@10 | 答案正确率 | 精排生效次数 |
|---|---|---|---|---|
| FULL | 待真实评测 | 待真实评测 | 待真实评测 | 待真实评测 |
| NO_RERANK | 待真实评测 | 待真实评测 | — | 0 |
| VECTOR_ONLY | 待真实评测 | 待真实评测 | — | 0 |
| BM25_ONLY | 待真实评测 | 待真实评测 | — | 0 |

指标口径：每个问题只有一个 golden chunk，recall@5 是前五名命中率（多来源用例沿用「命中任一有效来源」口径）；MRR@10 是首个相关切片在前十名中的排名倒数，未命中记 0，按用例平均。评测排名与回答引用条数分开，默认回答最多引用 4 条。查询向量跨模式复用，BM25_ONLY 不调用向量服务。答案正确率仅在 `judge=true` 的 FULL 模式计算，其他情况为 `null`，不代表 0%。

`rerankAppliedCount < caseCount` 表示 FULL 部分或全部回退到 RRF，必须披露降级后再解释消融结果。小样本中 FULL 未优于单路或 NO_RERANK 也是有效观察，应先检查语料覆盖与人工标注，不预设提升结论。

## ⚠️ Non-Goals

明确不做：多租户/计费、复杂 RBAC、绘画与语音、Code 解释器、K8s 生产部署。
理由：把有限时间集中在四个难点上——编排引擎、评测体系、网关治理、检索链路质量。

运行时的范围内明确不做：多 Agent 协作、子任务委派、跨实例运行接管、长期记忆、token 精确计费。
这些都需要先确定状态归属与失败语义，不是加个字段就能算"已支持"。

## 🗺 Roadmap

- [x] W1 模型网关骨架：OpenAI 兼容入站 + SSE 流式
- [x] W2 网关治理：令牌桶限流 + 熔断降级 + 429 重试 + 用量计量
- [x] W3 知识库入库链路（Tika 解析 → 结构化切片 → 向量化 → 状态机）
- [x] W4 混合检索（BM25+向量 RRF 融合 + Reranker 精排）+ 引用溯源 + 对话应用
- [x] W5 评测框架 + 指标回归 + 离线 HTTP 集成验收 + 一键真实评测脚本 → ⏳ 待配置 Key 执行真实模型评测并回填上方表格
- [x] W6 工作流 DSL + DAG 调度（并行/条件/进程内恢复/重试/超时/SSE）+ 离线 HTTP/脚本/页面验收
- [x] W7 Agent（FC 循环 + MCP HTTP + 窗口记忆）+ 离线 HTTP/脚本/页面验收
- [x] W8 语义缓存 + 轻量管理台 + 双服务 Compose
- [x] W9 Agent Runtime：运行状态机 + 检查点/崩溃恢复 + 显式计划 + 四维预算 + 写工具审批 + 并行工具 + 运行 API
- [ ] W9+ 运行时增强：计划步骤级重试、幂等键（写工具去重）、跨实例运行租约、管理台运行视图
- [ ] v0.1.0 发布：真实模型评测与人工校准、代表性压测、发布打包
- [ ] 持久化部署升级：MySQL/Milvus/ES/ClickHouse/Kafka/Redis；可视化画布与 JDK 21 虚拟线程

## License

MIT
