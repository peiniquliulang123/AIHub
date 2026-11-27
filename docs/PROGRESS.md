# AIHub 开发进度与交接文档

> 更新时间：2026-11-27
> 当前状态：**W1-W4 已端到端验证通过；W5/W6/W7 代码已完成并通过单元测试，端到端验收待执行**
> 本文档面向接手开发的工程师/AI Agent，务必先读完再动代码。

---

## 一、项目定位

Java 自研的企业级 AI 应用平台，对标 Dify / 扣子（Coze）核心链路，用于个人作品集（27 届春招投递 AI 应用 / Agent / 高性能后端岗）。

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
│       ├── eval/                               # EvalService(数据集生成+消融) / EvalMetrics / EvalStore
│       ├── agent/                              # AgentService(FC循环) / McpServerController / McpClient
│       │                                       # ConversationStore(窗口记忆)
│       ├── workflow/                           # WorkflowDsl / DslParser(校验判环) / WorkflowEngine(前沿调度)
│       │   └── exec/                           # Start/Template/Llm/Retrieval/Fail 节点执行器
│       └── api/                                # KbController / RagChatController / EvalController
│                                               # AgentController / WorkflowController
├── scripts/
│   ├── smoke-test.ps1                          # 网关验收（鉴权/流式/非流式）
│   └── smoke-test-rag.ps1                      # RAG 全链路验收（入库/检索/引用/流式）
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
| W5 评测体系（数据集/指标/消融） | ✅ | ⚠️ 指标函数无独立测试 | ❌ **待端到端验收** |
| W6 工作流引擎（DSL/调度/恢复） | ✅ | ✅ 5 项（并行/条件/判环/恢复） | ❌ **待端到端验收** |
| W7 Agent（FC 循环/MCP/记忆） | ✅ | ❌ 无单测 | ❌ **待端到端验收** |
| W8 语义缓存 | ❌ 未开始 | — | — |

测试总数：**17 项全绿**（`mvn test`）。构建：`mvn package -DskipTests` ✅。

## 四、给接手者的第一批任务（按优先级）

### P0：W5 评测端到端验收（最重要，简历数字来源）
1. 启动 gateway + rag（见第六节命令）
2. 建 KB → 上传 `docs/sample/` 三份文档 → 等 READY
3. `POST /v1/kb/{kbId}/eval/dataset/generate` `{"questionsPerChunk":1}` → 轮询 `GET .../eval/dataset` 直到 READY
   - 预期：约 3 份文档 → 约 12 个切片（每片≥60 字符）→ 约 10-12 条用例
   - 若失败率过高：检查 LLM 返回格式；`stripNoise` 需要清理编号/引号
4. `POST /v1/kb/{kbId}/eval/run` `{"modes":["FULL","NO_RERANK","VECTOR_ONLY","BM25_ONLY"],"judge":true}`
5. 轮询 `GET .../eval/runs/{runId}` 直到 FINISHED，**把 report 四个模式的 recall@5 / mrr10 / answerAccuracy 回填 README 评测表**
6. 验收标准：FULL 的 recall@5 ≥ 其他单路模式；rerank 开启比 NO_RERANK 有提升（若不明显，说明评测集太小/太简单，需扩充样例文档到 8-10 篇）
7. 产出 `scripts/smoke-test-eval.ps1`（参考现有两个脚本风格）

### P1：W6 工作流端到端验收
- `POST /v1/workflow/validate` → `POST /v1/workflow/run` → `GET /v1/workflow/runs/{runId}`
- 必测 DSL：`start → knowledge_retrieval → llm → condition → (分支)`，验证节点输出、分支跳过、断点恢复
- 注意：`llm` 节点和 `knowledge_retrieval` 节点会真实调用 LLM/embedding，耗时数秒
- 产出 `scripts/smoke-test-workflow.ps1`

### P2：W7 Agent 端到端验收
- 关键验证点：模型是否会正确调用 `kb_search`（MCP 工具）和内置工具；trace 是否逐步记录；多轮对话 conversationId 是否持续
- 若模型不主动调用工具：把 system prompt 的引导写得更强，或临时设 `tool_choice:"required"` 调试
- 产出 `scripts/smoke-test-agent.ps1`

### P3：W8 语义缓存（未开始）
- 位置建议：`RagChatService` 检索前 / 对话后回填；`GatewayChatClient` 层亦可
- 实现要点：query 归一化 → embedding → 与缓存条目余弦相似度 ≥ 阈值（0.92 起步，需可配置）→ 命中直接返回
- 必须有命中率统计（日志 + 简单指标），否则无法证明价值
- 存储抽象为 `SemanticCache` 接口，内存实现先行

### P4：其他
- Vue3 管理台（可用 CDN 单文件起步，不必工程化）
- Docker Compose（MySQL/Milvus/ES/ClickHouse/Redis/Kafka 升级路径）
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
| POST | `/v1/workflow/runs/{runId}/resume` | 断点恢复 |
| POST | `/mcp` | MCP JSON-RPC 端点（initialize/tools/list/tools/call） |

## 六、构建 / 运行 / 测试

### 环境（本机事实）
- JDK：**17** 在 `D:\jdk17`（PATH 里的 `java` 是 1.8，**必须先设 JAVA_HOME**）
- Maven：3.9.9（`D:\DevelopTools\maven\apache-maven-3.9.9`）
- OS：Windows，**PowerShell 5.1**（不是 pwsh 7）
- Docker Desktop 已安装但**默认未启动**
- 依赖镜像走阿里云 Maven

### 命令
```powershell
$env:JAVA_HOME = 'D:\jdk17'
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
4. **git 推送**：GitHub 直连不稳，用代理 `git -c http.proxy=http://127.0.0.1:7897 push`（本机 Clash 端口 7897）
5. **commit message 中文**：用 UTF-8（无 BOM）写临时文件，`git commit -F file`；直接 `-m "中文"` 会变 GBK 乱码

## 七、关键设计决策（面试深挖点，改动前务必理解）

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
| 评测指标函数无独立单测 | 指标算错会污染简历数字 | 补 `EvalMetricsTest`（手工构造 ranked/golden） |
| Agent/W5 无端到端脚本 | 未验证即写进简历有风险 | P0/P2 任务 |
| `McpServerController` 无会话状态 | 严格 MCP 客户端可能要求 session id | 生产接入多客户端时升级 streamable HTTP |
| 存储全内存 | 重启丢数据 | 部署阶段 MySQL/Milvus/ES 实现 |
| `FailNodeExecutor` 为测试专用节点类型 | 生产 DSL 暴露了测试节点 | 后续按 profile 隔离（如 `@Profile("test")` 或从 allowedTypes 剔除） |
| `EvalService` 中 `acc[2]`（judge 累计）仅 FULL 模式累加，其他模式 accuracy=null | 报告可能让读者困惑 | 前端/README 明确标注「仅 FULL 评估答案正确率」 |
| `WorkflowRun`/`EvalRunRecord` 无持久化 | 重启丢运行记录 | 与存储升级一并处理 |
| Gateway `ssePump` 用平台线程池 | 高并发长连接成本高 | JDK 21 虚拟线程（W8+） |
| README 评测表仍是占位 | 简历数字缺失 | W5 验收后回填 |

## 九、代码约定

1. **注释用中文**，且要求写「为什么」而非「是什么」——这些注释是面试答题素材，改动时保持这个风格
2. 每个 `@Component`/`@Service` 类顶部有 Javadoc 说明职责与设计取舍
3. 新功能优先「接口 + 内存实现 + 部署升级路径」三层：如 `VectorStore`/`RateLimiter`/`UsageRecorder`
4. 单元测试放 `src/test/java`，**不依赖外部 API Key**（LLM 相关逻辑用 template/fail 节点替代测试）
5. 提交信息格式：`feat(module): ...` / `fix(module): ...` / `test: ...` / `docs: ...` / `build: ...`
6. 所有新增外部依赖必须确认国内 Maven 镜像可拉取

## 十、当前 git 状态

- 分支：`main`，已推送至 `https://github.com/peiniquliulang123/AIHub`
- 提交历史：9 个提交（W1 骨架 → 冒烟脚本 → [DONE] 修复 → W2 网关治理 → W3-W4 RAG → 实现状态文档 → 根 pom 修复）
- 本次待提交：W5 评测 / W6 工作流 / W7 Agent / 变量解析修复 / 三个样例文档 / 本进度文档

## 十一、验收命令速查（供接手者复制）

```powershell
$env:JAVA_HOME = 'D:\jdk17'; $env:Path = "$env:JAVA_HOME\bin;" + $env:Path
mvn -B -ntp package -DskipTests     # 必须成功
mvn -B -ntp test                    # 必须 17 tests 全绿
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\smoke-test.ps1 -ApiKey $env:DASHSCOPE_API_KEY
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\smoke-test-rag.ps1 -ApiKey $env:DASHSCOPE_API_KEY
```

任何一步失败，先看 `docs/design/总体设计.md` 与本文第七节设计决策，再改代码。
