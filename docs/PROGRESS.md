# AIHub 开发进度与交接文档

> **2026-11-29 存储与记忆更新**：当前数据库为 PostgreSQL，Lucene 使用磁盘并从持久切片重建，Runtime/工作流支持跨进程显式恢复，原始上传可重试。两个 Agent 入口已共享完整原文、滚动摘要、长期事实与上下文预算。当前方式以[持久化存储](design/持久化存储.md)和[记忆设计](design/记忆与上下文设计.md)为准。下文 W1—W9 过程记录保留对应版本的历史状态。

> 更新时间：2026-11-28
> 当前状态：**W5/W6/W7 离线 HTTP、实际双服务脚本与管理台浏览器验收通过；W8 语义缓存和轻量管理台已实现；W9 Agent Runtime（持久化运行/预算/审批/恢复）已实现；真实模型质量、多实例运行与发布压测待完成**
> 本文档面向接手开发的工程师/AI Agent，务必先读完再动代码。

---

## 一、项目定位

Java 自研的开源企业级 AI 应用平台，对标 Dify / 扣子（Coze）核心链路，提供模型网关、知识库问答、工作流编排与 Agent 能力。

**不追求功能广度，追求四个技术难点的深度**：
1. 模型网关治理（限流、熔断降级、重试、计量）
2. RAG 检索链路质量（双路召回、RRF、Rerank、引用溯源）
3. 工作流编排引擎（DAG 调度、条件分支、断点恢复）
4. 评测体系（评测集生成、指标计算、消融实验）

## 二、模块与文件布局

```
AIHub/
├── pom.xml                      # 父 POM（Java 17，Spring Boot 3.5.4，两模块）
├── aihub-gateway/               # 模型网关（端口 18080）
│   └── src/main/java/com/aihub/gateway/
│       ├── api/ChatCompletionController.java   # POST /v1/chat/completions（OpenAI 兼容）
│       ├── service/OpenAiProxyService.java     # 核心：路由→重试→熔断降级→SSE 泵→计量
│       ├── ratelimit/                          # 令牌桶：InMemory + Redis(Lua) 双实现
│       ├── resilience/ProviderCircuitBreakers  # Resilience4j 按供应商熔断
│       ├── usage/                              # 用量事件 + JSONL 异步落盘
│       ├── security/ApiKeyInterceptor          # 入站鉴权
│       └── exception/                          # UpstreamException / RateLimitException / 全局处理
├── aihub-rag/                   # RAG 应用（端口 18081）
│   └── src/main/java/com/aihub/rag/
│       ├── kb/                                 # KnowledgeBase / Document / Chunk 领域模型
│       ├── store/InMemoryRagStore              # 元数据内存存储（切片原子替换幂等）
│       ├── ingest/                             # DocumentParser(Tika) / Chunker / IngestionService(状态机)
│       ├── embed/EmbeddingClient               # text-embedding-v3，批量+退避重试
│       ├── search/                             # VectorStore(内嵌余弦) / KeywordSearcher(Lucene BM25)
│       │                                       # RrfMerger(RRF k=60) / ScoredId
│       ├── rerank/RerankClient                 # gte-rerank-v2，失败自动降级 RRF
│       ├── chat/                               # GatewayChatClient / RagChatService(可插拔检索模式)
│       ├── cache/                              # SemanticCache / 内存 TTL+LRU / 命中统计
│       ├── eval/                               # EvalService(数据集生成+消融) / EvalMetrics / EvalStore
│       ├── agent/                              # AgentService(FC循环) / McpServerController / McpClient
│       │                                       # ConversationStore(窗口记忆)
│       ├── workflow/                           # WorkflowDsl / DslParser(校验判环) / WorkflowEngine(前沿调度)
│       │   └── exec/                           # Start/Template/Llm/Retrieval；Fail 仅 test profile
│       └── api/                                # KbController / RagChatController / EvalController
│                                               # AgentController / WorkflowController / CacheController
│   └── src/main/resources/static/              # 同源管理台，无前端构建或 CDN 依赖
├── Dockerfile / compose.yaml / .env.example    # 两服务镜像、本机端口与健康检查
├── scripts/
│   ├── smoke-test.ps1                          # 网关验收（鉴权/流式/非流式）
│   ├── smoke-test-rag.ps1                      # RAG 全链路验收（入库/检索/引用/流式）
│   ├── smoke-test-eval.ps1                     # W5 真实评测（全样例/生成 QA/四模式/原始报告落盘）
│   ├── smoke-test-workflow.ps1                 # W6 已启动服务：DSL/分支/汇聚/SSE/恢复幂等
│   ├── smoke-test-agent.ps1                    # W7 已启动服务：MCP/内置工具/记忆/SSE
│   └── smoke-test-cache.ps1                    # W8 归一化命中与答案/引用一致
├── docs/
│   ├── design/总体设计.md                       # 架构、表结构、DSL、里程碑
│   ├── sample/                                 # 3 份中文运维样例文档（评测语料）
│   └── PROGRESS.md                             # 本文档
└── logs/usage.jsonl                            # 网关计量产物（gitignore）
```

## 三、当前完成度（精确到验证程度）

| 模块 | 代码 | 单元测试 | 端到端验证 |
|---|---|---|---|
| W1 网关骨架（路由/SSE/鉴权） | ✅ | ✅ 1 项上下文 | ✅ 4/4 PASS（`smoke-test.ps1`） |
| W2 网关治理（限流/熔断/重试/计量） | ✅ | ✅ 3 项令牌桶 | ✅ 计量数据真实落盘 |
| W3 文档入库（Tika/切片/向量化/状态机） | ✅ | ✅ 3 项切片器 | ✅ 4 切片入库 READY |
| W4 混合检索+引用溯源+对话 | ✅ | ✅ 5 项（RRF/向量库） | ✅ 8/8 PASS（`smoke-test-rag.ps1`） |
| W5 评测体系（数据集/指标/消融） | ✅ | ✅ 指标/异步报告/检索窗口回归 | ✅ 离线 HTTP 集成（本地模型桩）；❌ **真实模型质量待验收** |
| W6 工作流引擎（DSL/调度/恢复/重试/超时/SSE） | ✅ | ✅ 12 引擎 + 3 HTTP 集成 | ✅ 实际 jar 脚本/浏览器，本地模型桩；真实模型待配置 Key |
| W7 Agent（FC 循环/MCP/记忆） | ✅ | ✅ 10 机制 + 2 HTTP 集成 | ✅ 实际 jar 脚本/浏览器，本地模型桩；真实模型待配置 Key |
| W8 语义缓存 | ✅ | ✅ 缓存/问答集成/中断流共 9 项 | ✅ 脚本与浏览器；真实阈值校准待测 |
| M1 首批（幂等键/意图记录/未知写入核实） | ✅ | 故障窗口、业务去重、HTTP 核实回归 | 离线机制与 API；真实业务与模型待验证 |
| W9 Agent Runtime（状态机/检查点/恢复/预算/审批/并行工具） | ✅ | ✅ W9 运行时 25 项 + HTTP 集成 2 项 | ✅ 离线 HTTP 端到端（本地模型桩）；真实模型与多实例待验证 |
| 轻量管理台 | ✅ 同源静态单页 | ✅ JS 语法/DOM 一致性检查 | ✅ Chrome 实际操作六个页面，1440/390px，无 JS 异常 |
| 双服务 Compose | ✅ 镜像构建/启动/健康检查 | ✅ compose config | ✅ 两容器 healthy，页面/鉴权/建库/工作流分支+SSE/MCP发现/缓存统计通过 |

测试总数：**119 项全绿**（网关 4 + RAG 115），`mvn verify` 打包成功。离线协议桩只验证流程与契约，不支持真实模型质量结论。

W9 运行时新增 27 项：`AgentRuntimeTest` 13（规划/审批/预算/并行/取消/快照）、`RunStoreRecoveryTest` 4（快照往返/中断恢复/终态不被改写/损坏文件跳过）、`ToolRegistryTest` 4（来源优先/降级/审批策略）、`CalculatorToolTest` 4、`RuntimeHttpIntegrationTest` 2（HTTP 提交轮询与审批回调）。

## 四、给接手者的第一批任务（按优先级）

### P0：W5 评测端到端验收与基线报告
1. 启动 gateway + rag（见第六节命令）
2. 建 KB → 上传 `docs/sample/` 三份文档 → 等 READY
3. `POST /v1/kb/{kbId}/eval/dataset/generate` `{"questionsPerChunk":1}` → 轮询 `GET .../eval/dataset` 直到 READY
   - 预期：约 3 份文档 → 约 12 个切片（每片≥60 字符）→ 约 10-12 条用例
   - 若失败率过高：检查 LLM 返回格式；`stripNoise` 需要清理编号/引号
4. `POST /v1/kb/{kbId}/eval/run` `{"modes":["FULL","NO_RERANK","VECTOR_ONLY","BM25_ONLY"],"judge":true}`
5. 轮询 `GET .../eval/runs/{runId}` 直到 FINISHED，**把 report 四个模式的 recall@5 / mrr10 / answerAccuracy 回填 README 评测表**
6. 流程验收：四模式用例计数一致、指标在 [0,1]、原始 QA 与报告可回查。质量验收：报告实际模式差异并人工抽检；只有 FULL 的 `rerankAppliedCount == caseCount` 才能将其解释为完整精排实验。小样本不保证 FULL 必然领先，不能为达到预期而修改数字。
7. 已产出 `scripts/smoke-test-eval.ps1`，兼容 PS 5.1 / PowerShell 7，自动启动/停止服务、上传全部样例、轮询、校验并保存原始报告；使用环境变量 `DASHSCOPE_API_KEY`，可加 `-NoJudge` 降低评测调用量。

### P1：W6 工作流真实模型复验（离线验收已完成）
- `scripts/smoke-test-workflow.ps1` 已对实际 gateway/RAG jar + 本地模型桩通过，覆盖检索→LLM→条件→分支汇聚、SSE 重放、成功恢复幂等。
- 失败重试、节点超时、失败后恢复和并发饥饿死锁由机制/HTTP 集成测试覆盖。
- 配置真实 Key 后重跑脚本；当前运行与事件仅在内存，**跨重启恢复尚未实现**。

### P2：W7 Agent 真实模型复验（离线验收已完成）
- `scripts/smoke-test-agent.ps1` 已通过：实际 MCP HTTP 调用、内置统计、会话标记跨轮保留、SSE tool_call/tool_result/answer/[DONE]。
- MCP 客户端凭证单独配置 `AIHUB_MCP_API_KEY`。本机 MCP 启用 RAG 鉴权时两者应一致；外部端点不自动使用本机入站 key。
- 真实模型是否遵循工具指令、错误后的自纠错质量仍需有效 Key；静态巡检结果已标明示例，不能当实时状态。

### P3：W8 真实语料校准（缓存实现已完成）
- `SemanticCache` + 内存 TTL/LRU 已接入流式/非流式；知识库/资料 revision/模型隔离，告警码与数值不同不复用。
- 默认阈值 0.92、TTL 3600s、容量 1000；统计 API `/v1/cache/stats`，清理 `DELETE /v1/cache`，DEBUG 日志记录命中/未命中。
- 评测调用复用已评分检索结果并绕过答案缓存；不完整 SSE 不回填。已验证文档变更失效及热问答不再调用模型。
- 配置真实 Key 后验证语义阈值、错误命中与延迟收益，再报告缓存质量数字。

### P4：发布与持久化部署升级
- 管理台与双服务 Compose 已新增；Vue Flow 拖拽画布仍为扩展方向。
- MySQL/Milvus/ES/ClickHouse/Redis/Kafka 升级，替换内存业务数据/索引/会话/运行记录；当前重启会丢失这些内容。
- 代表性压测、真实质量报告、v0.1.0 发布打包尚未完成。
- JDK 21 虚拟线程替换 SSE 泵线程池（`OpenAiProxyService.ssePump`）

## 五、已验证的 API 清单

### 网关（18080）
| 方法 | 路径 | 说明 |
|---|---|---|
| POST | `/v1/chat/completions` | OpenAI 兼容；`stream` 切换流式；需要 `Authorization: Bearer <AIHUB_API_KEY>`（配置后） |
| GET | `/actuator/health` | 健康检查 |

### RAG（18081）
| 方法 | 路径 | 说明 |
|---|---|---|
| POST | `/v1/kb` | 建库 `{"name":"..."}` |
| GET | `/v1/kb` | 知识库列表（管理台使用） |
| GET | `/v1/kb/{kbId}` | 库详情 + 文档列表 |
| POST | `/v1/kb/{kbId}/documents/text` | 文本入库 `{"title","content"}`（异步，返回 UPLOADED） |
| POST | `/v1/kb/{kbId}/documents` | 文件入库（multipart `file`） |
| GET | `/v1/kb/{kbId}/documents/{docId}` | 入库状态（UPLOADED→PARSING→CHUNKING→EMBEDDING→INDEXING→READY/FAILED） |
| POST | `/v1/kb/{kbId}/chat` | `{"question","stream"}`；非流式返回 `{answer,sources}`；流式先 `event: sources` |
| POST | `/v1/kb/{kbId}/eval/dataset/generate` | 异步生成评测集 |
| GET | `/v1/kb/{kbId}/eval/dataset` | 数据集状态与用例 |
| POST | `/v1/kb/{kbId}/eval/run` | 异步消融评测 |
| GET | `/v1/kb/{kbId}/eval/runs/{runId}` | 评测报告 |
| POST | `/v1/agent/chat` | `{"kbId","question","conversationId","stream"}`；返回 `{conversationId,answer,trace}` |
| POST | `/v1/workflow/validate` | `{"dsl":{...}}` |
| POST | `/v1/workflow/run` | `{"dsl":{...},"inputs":{...}}` |
| GET | `/v1/workflow/runs/{runId}` | 运行状态 + 节点明细 |
| GET | `/v1/workflow/runs/{runId}/events` | SSE 事件；支持 after / Last-Event-ID 重放 |
| POST | `/v1/workflow/runs/{runId}/resume` | 断点恢复 |
| POST | `/mcp` | MCP JSON-RPC 端点（initialize/tools/list/tools/call） |
| GET | `/v1/cache/stats` | 缓存精确/语义命中、未命中、淘汰、容量、命中率 |
| DELETE | `/v1/cache` | 清除答案条目，保留累计统计 |
| GET | `/` | 同源管理台（Bearer 仅页面内存） |

## 六、构建 / 运行 / 测试

### 开发环境要求
- JDK：**17+**，`JAVA_HOME` 指向安装目录，确保 PATH 中的 `java` 与其一致
- Maven：**3.9+**
- 冒烟脚本：Windows PowerShell 5.1；macOS / Linux 使用 PowerShell 7
- 容器部署需要安装并启动 Docker Desktop 或 Docker Engine

### 命令
```powershell
# 预先将 JAVA_HOME 配置为 JDK 17+ 的实际安装目录
$env:Path = "$env:JAVA_HOME\bin;" + $env:Path

# 构建（跳过测试）
mvn -B -ntp package -DskipTests

# 全部单测
mvn -B -ntp test

# 一键端到端验收（需百炼 API Key）
$env:DASHSCOPE_API_KEY = "sk-..."
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\smoke-test.ps1 -ApiKey $env:DASHSCOPE_API_KEY
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\smoke-test-rag.ps1 -ApiKey $env:DASHSCOPE_API_KEY

# 手动起服务
$env:DASHSCOPE_API_KEY = "sk-..."
$env:AIHUB_API_KEY = "sk-aihub-local-dev"
java -jar aihub-gateway/target/aihub-gateway-0.1.0-SNAPSHOT.jar --server.port=18080
java -jar aihub-rag/target/aihub-rag-0.1.0-SNAPSHOT.jar --server.port=18081
```

### ⚠️ Windows/PowerShell 注意事项（踩过的坑）
1. **POST JSON 必须走文件**：PowerShell 向 `curl.exe` 传 `-d '{"a":1}'` 会剥双引号 → 用 UTF-8 无 BOM 写临时文件 + `--data-binary @file`（脚本里已有 `Post-Json` helper 可复用）
2. **.ps1 脚本必须带 UTF-8 BOM**：PS 5.1 对无 BOM 的 UTF-8 中文脚本按 GBK 误读，会报奇怪的解析错误
3. **脚本执行策略**：用 `powershell -NoProfile -ExecutionPolicy Bypass -File xxx.ps1`
4. **commit message 中文**：遇到终端编码问题时，用 UTF-8（无 BOM）写临时文件，`git commit -F file`

## 七、关键设计决策

1. **限流桶维度 = apiKey+model**：容量=qpm（允许分钟级突发），补充速率=qpm/60。选令牌桶不是漏桶：上游模型 API 既有 RPM 也有突发。Redis 实现用 Lua 原子 refill+扣减；Redis 故障 fail-open（限流组件不可用不该拖垮网关）
2. **熔断降级只在首字节之前**：SSE 一旦开始转发 chunk 就无法中途换上游，因此重试/降级必须发生在建立上游流之前
3. **跨供应商模型名映射**：降级时 `model` 字段替换为备用供应商的模型名（`GatewayProperties.Fallback`），不同供应商模型名不通用
4. **RRF 而非加权分数**：余弦相似度与 BM25 分数量纲不可比，按名次融合 `1/(k+rank)` 免归一化、免调参
5. **Rerank 失败降级 RRF**：精排是可选增强，链路不能因它中断（未开通模型/超时/429 → `Optional.empty()` → 回退）
6. **引用溯源分级**：切片保存 `titlePath`（Markdown 标题层级 + 文档名），提示词注入 `[n]`，答案中的 `[n]` 与 sources 一一对应
7. **入库幂等**：每步以 `docId` 维度**原子替换**切片/向量/索引，重试不产生重复数据；状态机每步落状态
8. **工作流前沿调度**：就绪条件 = 全部前驱 ∈ {SUCCEEDED, SKIPPED} 且至少一个 SUCCEEDED；condition 节点跳过未选中分支并传播 SKIPPED
9. **断点恢复语义**：保留 SUCCEEDED 节点输出、其余重置 PENDING 重跑；副作用节点需业务幂等（当前节点类型均只读/纯计算，安全）
10. **变量语法统一**：`VariableResolver` 同时支持 `{{nodeId}}` 与 `{{nodeId.output}}`（W6 开发中发现的 DSL 文档/实现不一致 bug）
11. **Agent 循环**：FC 优先；助手消息（含 tool_calls）与 `role=tool` 结果必须成对入栈；工具失败把错误作为结果回传让模型自纠错；轮次耗尽强制收尾（去掉 tools）
12. **计量异步批量**：单线程后台，3s 或 64 条 flush；写盘失败只记日志，绝不影响请求路径

## 八、已知问题与技术债

| 问题 | 影响 | 建议 |
|---|---|---|
| W5/W6/W7 真实模型尚未执行 | 无法声称真实模型质量或工具遵循率 | 离线脚本已通过，待有效 Key 复验 |
| `McpServerController` 无会话状态 | 严格 MCP 客户端可能要求 session id | 生产接入多客户端时升级 streamable HTTP |
| 存储全内存 | 重启丢数据 | 部署阶段 MySQL/Milvus/ES 实现 |
| 答案正确率只评估 FULL | 非 FULL 不支持生成质量对比 | README 已明确：非 FULL 或 judge=false 为 null |
| `WorkflowRun`/`EvalRunRecord` 无持久化 | 重启丢运行记录 | 与存储升级一并处理 |
| Gateway `ssePump` 用平台线程池 | 高并发长连接成本高 | JDK 21 虚拟线程（W8+） |
| README 评测表仍是占位 | 缺少可复现的检索质量基线 | W5 验收后回填 |

## 九、代码约定

1. **注释用中文**，优先说明设计原因、约束与取舍，帮助贡献者理解和维护代码
2. 每个 `@Component`/`@Service` 类顶部有 Javadoc 说明职责与设计取舍
3. 新功能优先「接口 + 内存实现 + 部署升级路径」三层：如 `VectorStore`/`RateLimiter`/`UsageRecorder`
4. 单元测试放 `src/test/java`，**不依赖外部 API Key**（LLM 相关逻辑用 template/fail 节点替代测试）
5. 提交信息格式：`feat(module): ...` / `fix(module): ...` / `test: ...` / `docs: ...` / `build: ...`
6. 所有新增外部依赖必须确认国内 Maven 镜像可拉取

## 十、交接记录（2026-11-28）

### 当前轮：M1 首批可靠性（2026-11-28）

- 对齐新交接 docs/ROADMAP.md 后，仅推进 M1 幂等键与意图/结果核实，不再按历史 W5 P0 扩充语料。
- 执行器生成 runId + toolCallId 的稳定 SHA-256 键，通过 ToolContext 传递；TicketStore 在进程内原子去重、同键异参拒绝，CreateTicketTool 提供只读结果查询。
- 工具调用前提交意图快照、确认结果后提交凭证；存储异常不再被当作普通工具错误，也不以 FAILED 覆盖可能已提交的结果。worker 只执行工具，driver 保存记录。
- 启动核查覆盖部分审批。未知写入停在 NEEDS_RECONCILE，resume 仅查询凭证；没有结果则不重放，也不继续请求模型。新审批要求不能被旧只读快照绕过。
- 新增 POST /v1/runtime/runs/{id}/reconcile；查询暴露 uncertainCalls，人工确认后显式 resume。重复核实幂等、结果不可覆盖。已取消运行允许补录事实，但保持终态。
- 本轮 mvn verify：119 项通过（gateway 4 + rag 115），两服务打包成功。新增 RuntimeIdempotencyTest 13、TicketStoreIdempotencyTest 8、RuntimeReconciliationHttpTest 6，覆盖快照保存前/后故障、重新读盘与 MockMvc/SSE；无真实模型调用，既有断言未改弱。
- 边界：仍为快照而非 WAL，无 fsync/多实例租约；TicketStore 仍是内存，不承诺跨系统 exactly-once。步骤重试与补偿登记尚未做，M1 整体进行中。

### 历史轮：W9 Agent Runtime

- 新增 `com.aihub.rag.runtime`：把「一次任务」从方法内循环改成可持久化的运行对象。状态机 `QUEUED → PLANNING → ACTING → WAITING_APPROVAL / INTERRUPTED → 终态`，每次转换都落盘检查点（`<store-dir>/<runId>.json`，tmp + 原子替换）。
- **崩溃恢复**：启动扫描把非终态运行标记为 `INTERRUPTED` 并留事件，**不自动重跑**（节点可能有副作用），由 `POST /v1/runtime/runs/{id}/resume` 从检查点继续；已完成的工具调用不会重复执行。这是「快照式恢复」，不是 WAL，也不是 exactly-once。
- **显式计划**：规划阶段要求模型输出结构化 steps；解析失败退化为单步。当前步骤提示临时插入请求、**不落库**，避免持久化轨迹随轮次膨胀。
- **四维预算**：模型调用数 / 工具调用数 / token 估算 / 墙钟 deadline。耗尽时去掉 `tools` 强制收尾，状态记 `EXPIRED`（与 `FAILED` 区分）。预算是**有界超出**：收尾多 1 次模型调用，一批并行工具可能超出批次大小。
- **写工具审批**：新增 `create_ticket`（sideEffect=true）。一批里任一调用需要审批则整批挂起，避免半批副作用；审批前不回填任何 tool 消息；全部审批完成后按**原调用顺序**一次性回填，保证 `tool_call_id` 配对。拒绝以工具结果回填，模型应改路。
- **并行工具**：一轮多个调用并行执行（可配置），结果按模型给出的顺序入栈；单个工具失败转文本结果交模型自纠错，不让整次运行失败。
- **工具来源 SPI**：`ToolSource` 把 MCP 工具接进运行时，来源优先、内置兜底；审批策略集中在 `ToolRegistry`（`sideEffect || approval-tools` 名单）。
- 新增 23 项测试：运行时 21 项 + HTTP 集成 2 项（真实建库/提交/轮询/审批回调/工具清单，模型为本地协议桩）。设计细节与限制见 `docs/design/运行时设计.md`。
- **未做**：多实例运行租约、写工具幂等键、步骤级重试、管理台运行视图、真实模型 Agent 任务评测。

### 上一轮：W6/W7/W8、管理台与部署

- 本轮交付包括首轮 W5 修复与 W6/W7/W8、管理台及部署入口；当前入口是 RAG jar 同源静态管理台，尚未创建发布版本。
- W6 修复运行序列化、并发调度死锁和条件恢复/汇聚语义；工作线程只计算输出，由协调线程提交状态/事件；增加有界 retry/timeout 和 SSE 重放；fail 节点只在 test profile 注册。
- W7 修复 kb_search 绕过 MCP、强制收尾未保存答案和窗口切断工具消息配对；会话绑定知识库；MCP 使用独立凭证并受 RAG 入站鉴权保护，Agent SSE 补 tool_result。
- W8 由 SemanticCache 单独拥有答案复用与统计；资料写入者推进 revision，问答按 kbId/revision/model 查缓存；评测通过已评分检索结果生成答案，始终绕过缓存。
- 管理台无新前端依赖，支持建库、上传、引用问答、Agent、DSL 编辑与运行、四模式评测导出、缓存维护；密钥仅在当前页面内存。新 GET /v1/kb 支持列出知识库。
- `mvn verify`：92 项通过（网关 4 + RAG 88）；实际 gateway/RAG jar 对本地模型桩运行 workflow/agent/cache 三个脚本全部通过。浏览器 Chrome 实际操作全部六个视图、流式与非流式、报告导出、390px 适配、刷新清除 key，未观察到 JS 异常。
- Docker 构建先遇到基础镜像元数据超时，再遇到不必要 apt 安装依赖的 Ubuntu 源 502；已确认基础镜像自带 curl 并移除安装。容器内 Maven Central TLS 握手失败后，构建改用已验证可访问的阿里云镜像；不复制主机凭证或全局 Maven settings。
- 最终 `docker compose build` 成功，`docker compose up -d --wait` 两容器 healthy；容器实际验证管理台及 JS、无凭证 API/MCP 返回 401、鉴权建库、基础工作流条件分支/SSE、MCP 工具发现及缓存统计。该容器验收未配置真实百炼 Key，未测试容器中的真实模型调用。
- 当前本机管理台入口 `http://localhost:18081/`，连接 Key 是 `.env`/环境的 AIHUB_API_KEY，默认本地示例值 `sk-aihub-local-dev`；业务数据为内存，停止/重启后的边界同 README。
- 模型均为协议桩，**没有生成真实质量或性能数字**。当前数据仍为内存；不能跨服务重启恢复。真实 Key 评测、人工校准、持久化升级和发布压测仍待完成。

### 首轮：W5（历史增量）

- 从远端 `main` 的 `1f407fd` 克隆，按 P0 推进 W5，未推进 W8、部署或管理台。
- 修复：judge=false 误报 0% 正确率、空 QA 集标记 READY、生成/运行结束时覆盖 startedAt、模式重复计数与非法模式后台失败、裁判非 JSON 文本误判为正确。
- 修复检索评测窗口：RRF 候选保留默认 top20，精排至少返回前 10 条供 MRR@10 统计，回答引用仍由 finalTopN 限制；BM25_ONLY 不访问 embedding/vector，裁判生成复用已评分的 FULL 检索结果。
- 报告新增 `rerankAppliedCount`，区分完整精排与回退 RRF；生成集 targetSize 为可用 READY 切片数 × 每片问题数，startedAt 保留提交时间。
- 新增 EvalMetricsTest、EvalServiceTest、RagRetrievalTest、EvalHttpIntegrationTest，后者通过随机本地端口走实际上传/入库/Lucene/向量检索/评测 API，仅模型 HTTP 端点使用协议桩。
- 验证环境：macOS arm64 / JDK 17 / Maven 3.9.9 / PowerShell 7.4.6；不依赖真实模型 API Key 的离线验证。
- 验证：34 项测试通过，两个可执行 jar 构建成功；PowerShell 7.4.6 脚本语法解析通过。PS 5.1 的语法与 BOM 编码已兼顾，但未在 Windows 主机运行。
- 脚本已启动实际 gateway/RAG jar 对接本地模型协议桩：三份样例共 12 切片，生成 10 条有效用例；分别验证启用裁判/精排成功、关闭裁判/精排 403 降级两条路径，检查报告落盘和服务进程清理，缺少 Key 时非零退出。协议桩报告仅用于验收，不录入 README 真实评测表。
- 首轮真实百炼评测及 README 数字未完成；P1/P2 的后续进展见本节「当前轮」。

## 十一、原交接时 git 状态（历史记录）

- 分支：`main`，已推送至 `https://github.com/peiniquliulang123/AIHub`
- 提交历史：9 个提交（W1 骨架 → 冒烟脚本 → [DONE] 修复 → W2 网关治理 → W3-W4 RAG → 实现状态文档 → 根 pom 修复）
- 本次待提交：W5 评测 / W6 工作流 / W7 Agent / 变量解析修复 / 三个样例文档 / 本进度文档

## 十二、Windows 主机复验记录（2026-11-28，第二接任者）

Codex 上一轮在 macOS arm64 + PowerShell 7 上完成验证。以下为**在目标 Windows 主机（PS 5.1 / JDK 17 / Maven 3.9.9）上的独立复验结果**：

### 复验通过项

| 项目 | 结果 |
|---|---|
| `mvn -B -ntp test` | ✅ 92 项全绿（网关 4 + RAG 88），实测约 50s |
| `mvn -B -ntp package -DskipTests` | ✅ 两 jar 构建成功（gateway 28.9MB / rag 77.1MB） |
| 6 个 `.ps1` 脚本 BOM + PS 5.1 语法 | ✅ 全部带 UTF-8 BOM、解析 0 错误 |
| **真实模型 RAG 全链路**（`smoke-test-rag.ps1` + 真实百炼 Key） | ✅ 8/8 PASS：入库 4 切片、E203 问答命中事实带 `[1]` 引用、SSE sources+28 chunk+[DONE] |
| **真实模型四模式评测**（`smoke-test-eval.ps1` + 真实 Key） | ✅ 流程跑通：3 文档 12 切片 → 10 条用例 → 四模式报告，见下方「评测发现」 |

### 复验发现的问题（已修复 / 待处理）

**已修复：PS 5.1 下 JSON 响应中文乱码（双重编码）**

- 现象：`logs/eval-report-*.json` 中 question / goldenAnswer 全是 mojibake；`Invoke-RestMethod` 取回的模型回答中文同样乱码。
- 根因：PS 5.1 的 `Invoke-RestMethod` 对 `Content-Type: application/json`（无 charset 声明）默认按 ISO-8859-1 解码；Spring Boot 3 默认不附加 charset。
- 修复：两个 `application.yml` 的 `server.servlet.encoding` 设 `charset: UTF-8` + `force-response: true`（对所有客户端都是正确做法，非仅脚本 workaround）。
- 验证：响应头变为 `application/json;charset=UTF-8`；PS 5.1 `Invoke-RestMethod` 读取中文名称长度正确（7 个汉字），curl 往返正常。

**待处理（下一轮 P0 重点）：评测集难度过低，消融无区分度**

- 实测数据（10 条用例，真实模型）：
  | mode | recallAt5 | mrr10 | answerAccuracy | rerankApplied |
  |---|---|---|---|---|
  | FULL | 1.0 | 0.95 | 1.0 | 10/10 |
  | NO_RERANK | 1.0 | 0.95 | — | 0 |
  | VECTOR_ONLY | 1.0 | 0.95 | — | 0 |
  | BM25_ONLY | 1.0 | 0.95 | — | 0 |
- 判断：四模式完全相同 = 评测集无区分度。原因：① 语料仅 3 篇 12 切片；② 问题由单切片直接生成（如「E203告警表示什么」），字面高度重合，任何检索方式都能命中。
- 结论：**这些数字不能用于简历宣称「RRF/Rerank 带来检索提升」**，只能作为「评测链路可复现」的证据。也不要为了得到漂亮差异而调参或改数字。
- 改进方向（按性价比）：① 语料扩到 8-10 篇、覆盖更多设备/告警码/规程；② 问题生成 prompt 增加「改写为口语化提问，不得使用原文专有名词」；③ 增加多跳/跨文档问题与负样本（答案不在任何切片）用例；④ 增加同义改写与错别字变体用例，专门检验向量召回相对 BM25 的收益；⑤ 用例扩到 60+ 条后重跑，人工抽检 20%。

### 复验环境备注

- 本机 git 推送需代理：`git -c http.proxy=http://127.0.0.1:7897 push`（GitHub 直连间歇性 reset）。
- Windows 上 `java` 在 PATH 中为 1.8，所有命令必须先设 `JAVA_HOME=D:\jdk17` 并把其 `bin` 前置到 PATH。

## 十三、验收命令速查（供接手者复制）
```powershell
# 预先将 JAVA_HOME 配置为 JDK 17+ 的实际安装目录
$env:Path = "$env:JAVA_HOME\bin;" + $env:Path
mvn -B -ntp package -DskipTests     # 必须成功
mvn -B -ntp verify                  # 单元与 HTTP 集成测试 + 打包
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\smoke-test.ps1 -ApiKey $env:DASHSCOPE_API_KEY
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\smoke-test-rag.ps1 -ApiKey $env:DASHSCOPE_API_KEY
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\smoke-test-eval.ps1
# 以下针对已启动服务，设置 AIHUB_RAG_API_KEY / AIHUB_MCP_API_KEY 后执行
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\smoke-test-workflow.ps1
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\smoke-test-agent.ps1
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\smoke-test-cache.ps1 -KbId '<已入库知识库ID>'
```

推荐 demo 启动：复制 `.env.example` 为 `.env` 并配置 Key，运行 `docker compose up --build -d`，访问 `http://localhost:18081/`。完整部署边界见 README。

任何一步失败，先看 `docs/design/总体设计.md` 与本文第七节设计决策，再改代码。
