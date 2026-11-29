# AIHub 开发进度与路线图（W10+ 交接文档）

> 用途：交接给 AI 编码助手（Codex）或其他开发者继续开发。
> 当前更新：2026-11-29，业务与执行存储改为 PostgreSQL，两个 Agent 入口共享完整会话、滚动摘要、长期事实与有界上下文。
> 历史基线：2026-11-28，W1–W9 完成时 **92 项测试全绿**（网关 4 + RAG 88）；下文 119 项也属于 M1 首批的历史快照，当前测试数量与结果以本次实际运行输出为准。
> 定位：个人开源项目，目标是 **Java 生态里一个"像样的 Agent 运行时"**，用于秋招补录 / 春招投递。
>
> 阅读顺序：第 1–3 节了解现状与不可回退的约定 → 第 4 节看行业难题映射 → 第 5 节领任务 →
> 第 6 节按约定执行 → 第 7 节是已知缺陷清单（可直接派活）。

---

## 1. 当前状态快照

### 1.1 一句话

`模型网关 → RAG 知识库 → DAG 工作流 → Function Calling Agent → 可持久化 Agent Runtime`，
全部 Java 17 + Spring Boot 3 自研，双应用服务与 PostgreSQL 通过 Docker Compose 部署，附带检索评测、会话记忆与恢复机制。

### 1.2 完成度

| 里程碑 | 内容 | 状态 | 验证方式 |
|---|---|---|---|
| W1–W2 | 模型网关：OpenAI 兼容入站、SSE 透传、令牌桶限流、Resilience4j 供应商熔断、429 退避、用量异步计量 | ✅ | `TokenBucketTest` 3 项 + 脚本冒烟 |
| W3–W4 | 知识库：Tika 解析 → 结构化切片 → 向量化 → 向量库 + Lucene BM25 → RRF → Rerank → 引用溯源 | ✅ | `ChunkerTest` / `InMemoryVectorStoreTest` / `RrfMergerTest` / `RagRetrievalTest` |
| W5 | 评测：LLM 合成 QA + golden chunk + recall@5/MRR@10 + 四模式消融 + LLM-as-judge | ✅（真实质量待测） | `EvalMetricsTest` / `EvalServiceTest` / `EvalHttpIntegrationTest` |
| W6 | 工作流：自研 DSL、Kahn 判环、前沿调度、条件分支、重试/超时、检查点与显式恢复、SSE 重放 | ✅ | `WorkflowEngineTest` / `WorkflowHttpIntegrationTest` / `WorkflowPersistenceTest` |
| W7 | Agent：Function Calling 循环、工具错误回填、轮次收尾、MCP HTTP 双端；记忆由共享模块接管 | ✅ | `AgentServiceTest` / `McpServerControllerTest` / `AgentHttpIntegrationTest` |
| W8 | 语义缓存：精确命中 → 语义命中、TTL/LRU、资料版本隔离、完整流才回填 | ✅ | `InMemorySemanticCacheTest` / `RagCacheTest` / `GatewayStreamTest` |
| **W9** | **Agent Runtime：状态机、检查点/崩溃恢复、显式计划、四维预算、写工具审批、并行工具、运行 API** | ✅ | `AgentRuntimeTest` / `RunStoreRecoveryTest` / `ToolRegistryTest` / `RuntimeHttpIntegrationTest` |
| 持久化改造 | PostgreSQL 保存业务资料、JSON 向量、工单幂等凭证、运行/工作流/评测；Lucene 使用磁盘派生索引 | 已实现 | `JdbcRagStoreTest` / `JdbcRunStoreTest` / `PersistenceRestartHttpTest` |
| **M2 首批** | **两个入口共用追加原文、滚动摘要水位、带证据的长期事实、语义召回与上下文投影** | 已实现首批，M2 整体未完成 | `ConversationMemoryTest` / `ConversationMemoryControllerTest` / `ContextAssemblerTest` |

### 1.3 M1 首批交接（历史：2026-11-28）

该次验证：mvn verify 共 **119 项全绿**（gateway 4 + rag 115）；M1 首批新增 27 项（幂等故障窗口 13 + 工单去重 8 + HTTP 核实 6），没有调用真实模型。这些数量不代表当前 PostgreSQL 与记忆版本的测试总数。

本轮只交付可靠性的第一个可验收切片；M1 整体未完成。

| 交付 | 状态 | 验证入口 |
|---|---|---|
| 稳定幂等键与内置写工具原子去重 | 已实现 | TicketStoreIdempotencyTest；并发同键仅一条、参数冲突拒绝 |
| 写调用前意图快照、结果确认后记录 | 已实现 | RuntimeIdempotencyTest；保存失败前/后注入、重新读盘 |
| NEEDS_RECONCILE 与只读核实 | 已实现 | 未知结果不重放、不进入下一模型请求或预算收尾 |
| 人工核实 API 与显式继续 | 已实现 | RuntimeReconciliationHttpTest；400/409、幂等、SSE、取消后只补事实 |
| 部分审批重启、策略升级 | 已实现 | 未批准调用仍需审批；旧只读调用不能绕过新审批要求 |
| 步骤级重试、补偿声明/手动触发 | 未实现 | M1 下一批，不能写成已完成 |

当前意图记录随 `JdbcRunStore → JdbcRecordStore` 的 PostgreSQL 快照提交，不是独立追加事件日志；`FileRunStore` 保留为旧机制测试实现，旧文件导入由 `JdbcRunStore` 负责。`TicketStore` 已将工单和幂等键在同一 SQL 行持久化，重启后可只读查询已确认结果；意图、业务写入和结果检查点仍分开提交，未知窗口仍存在。外部工具缺少查询能力或查不到凭证时继续 UNKNOWN，由人工核实，不能据此推断未执行。

### 1.4 PostgreSQL 与记忆改造的当前边界

- `ConversationMemory` 是两个 Agent 入口唯一的会话记忆所有者。按 `kbId + conversationId` 隔离，完整轮次按唯一 turnId 幂等追加，不再覆盖整份会话；滚动摘要有处理水位，长期事实带用户原文证据、来源和向量模型指纹。
- `ContextAssembler` 只压缩发给模型的副本，计入工具 schema、系统提示和输出预留，保留工具调用与结果配对。单次输入采用 UTF-8 字节保守估算；Runtime 的累计任务预算仍是字符数 / 4 估算，二者都不是供应商实际账单。
- Runtime 把提交时的 `memoryContext` 快照存入检查点；先提交成功/有答案 EXPIRED 的终态，再按 runId 归档。启动补齐已提交终态的原文，不重放工具、不自动调用模型维护。维护失败保留答案、原文和待处理水位。
- PostgreSQL 中的知识库向量和长期记忆向量均为 JSON 文本，Java 进行精确余弦计算；没有 pgvector 或 ANN。Lucene 索引可由 READY 切片重建。
- 当前没有分布式运行租约、userId 跨会话记忆、TTL、精确 tokenizer 或记忆质量收益量测。删除长期事实不删除原始聊天，也不撤回已提交运行的记忆快照。

设计与部署：[持久化存储](design/持久化存储.md)、[记忆与上下文](design/记忆与上下文设计.md)。

### 1.5 环境与验证命令

```powershell
# 前置：JDK 17、Maven 3.9+；先确认 java -version / mvn -version。
mvn -B -ntp test                     # 全量机制回归，不需要真实模型 Key
mvn -B -ntp -pl aihub-rag test       # 只跑 RAG 模块
mvn -B -ntp -pl aihub-rag -Dtest=ConversationMemoryTest,ConversationMemoryControllerTest,ContextAssemblerTest test

# 已知环境问题（与代码无关）：
#   Windows 上 spring-boot:repackage 可能因 target/*.jar 被占用而失败（文件锁），
#   用 mvn test 做回归即可；发布打包前先关闭占用该 jar 的进程。
```

模型调用在测试中被**本地 HTTP 协议桩**或**脚本化 ChatModel** 替代，因此测试证明的是
机制与接口契约，**不是模型质量**。默认 JDBC 测试采用 H2 PostgreSQL 兼容模式；实际 PostgreSQL 方言、部署及重启必须走真实数据库路径验收。任何文档都不得把桩的行为写成真实效果，历史真实模型结果也不能当作当前版本重测。

---

## 2. 代码地图

### 2.1 服务划分

```text
aihub-gateway (18080)        模型接入与治理：限流/熔断/重试/SSE/计量
aihub-rag     (18081)        应用层：知识库/检索/工作流/Agent/Runtime/评测/缓存/管理台
```

RAG 服务内按包划分，**不按"层"划分**（controller/service/dao 那种切法在这个规模下只会增加跳转）：

| 包 | 职责 | 关键类 |
|---|---|---|
| `com.aihub.rag.api` | HTTP 边界 | `KbController`、`AgentController`、`WorkflowController`、`EvalController`、`CacheController` |
| `com.aihub.rag.ingest` | 入库流水线 | `IngestionService`（异步状态机）、`DocumentParser`（Tika）、`Chunker` |
| `com.aihub.rag.search` | 召回与融合 | `JdbcVectorStore`（JSON 向量 + Java 余弦）、`KeywordSearcher`（磁盘 Lucene+SmartCN）、`RrfMerger` |
| `com.aihub.rag.chat` | 问答编排 | `RagChatService`（retrieve/answer/streamAnswer/searchSnippets）、`GatewayChatClient` |
| `com.aihub.rag.cache` | 语义缓存 | `SemanticCache`、`InMemorySemanticCache` |
| `com.aihub.rag.eval` | 评测 | `EvalService`、`EvalMetrics`、`EvalStore` |
| `com.aihub.rag.workflow` | DAG 工作流 | `WorkflowEngine`、`DslParser`、`WorkflowRun`、`NodeExecutor` SPI |
| `com.aihub.rag.agent` | 同步 Agent | `AgentService`（FC 循环）、`McpClient`、`McpServerController` |
| `com.aihub.rag.memory` | 共享会话、长期记忆与上下文 | `ConversationMemory`、`ContextAssembler`、`MemorySettings`、`ConversationMemoryController` |
| **`com.aihub.rag.runtime`** | **Agent Runtime（W9）** | `AgentRuntime`、`AgentRun`、`JdbcRunStore`、`RuntimeSettings`、`ToolRegistry`、`RuntimeController` |
| `com.aihub.rag.runtime.tools` | 运行时工具 | `KbSearchTool`、`CalculatorTool`、`CreateTicketTool`、`SearchTicketsTool`、`McpToolSource` |
| `com.aihub.rag.store` | 业务与聚合持久化 | `JdbcRagStore`（元数据/原资料/revision）、`JdbcRecordStore`（JSON 检查点） |

### 2.2 两个 Agent 入口，不要混

| 入口 | 特点 | 什么时候用 |
|---|---|---|
| `POST /v1/agent/chat` | 同步 FC 循环，轮次上限与有界上下文，无运行级审批/恢复 | 演示与同步会话 |
| `POST /v1/runtime/runs` | 状态机 + 检查点 + 预算 + 审批 + 可恢复；RunView 返回 conversationId | 需要可观察、可恢复的工具任务 |

两者共享 `ConversationMemory` 与 `ContextAssembler`，同一知识库的同一 conversationId 可在两个入口继续。共享记忆不把 Runtime 的审批和恢复扩展到旧入口。后续运行生命周期能力继续集中于 Runtime，避免两份执行状态机。

### 2.3 Runtime 内部结构

```text
RuntimeController
  ├── POST /runs            提交（202 + RunView）
  ├── GET  /runs /runs/{id} 查询（RunView，不含消息轨迹）
  ├── GET  /runs/{id}/events SSE（after / Last-Event-ID 重放）
  ├── POST /runs/{id}/approve | cancel | resume
  └── GET  /tools           工具清单 + approvalRequired

AgentRuntime（状态机驱动，每 run 一把 ReentrantLock）
  ├── ChatModel              模型抽象（生产 GatewayChatModel；测试 Scripted）
  ├── ToolRegistry           工具合并（MCP 来源优先 / 内置兜底）+ 审批策略
  ├── RunStore → JdbcRunStore → JdbcRecordStore → PostgreSQL JSON 快照
  ├── ConversationMemory     完整原文、摘要水位与长期事实
  ├── ContextAssembler       输入预算与合法工具批次压缩
  └── RuntimeSettings        四维预算 + 并行开关 + 审批名单
```

---

## 3. 不可回退的架构约定

这些约定是 W1–W9 用真实故障换来的，**新功能不得破坏**；要改必须先写测试再改，并在文档里说明。

| 约定 | 原因 | 违反后的表现 |
|---|---|---|
| `assistant(tool_calls)` 与 `tool` 消息必须按 `tool_call_id` 严格配对，且 assistant 原样入栈 | 上游 API 硬约束 | 400 `tool must be a response to tool_calls` |
| 历史裁剪按**完整用户轮次**，本轮工具压缩按**已闭合批次**；原文不裁剪 | 按条数会切出孤儿 tool 消息 | 长会话出现非法工具协议或失去原始观察 |
| 记忆是带来源的数据，不能授予工具或审批权限 | 摘要、历史和模型输出都可能过时或包含恶意指令 | 把历史文字误当作当前授权 |
| 审批按**整批挂起**，审批期间不写任何 tool 消息，全部批完按原序回填 | 半批副作用无法回滚；半批消息破坏协议 | 工单已创建但审批被拒 / 上游 400 |
| 预算耗尽是 `EXPIRED`，不是 `FAILED`；收尾请求**不带 tools** | 语义区分 + 防止继续调用 | 报告"失败率"失真；收尾后模型还在调工具 |
| 检查点是**快照非 WAL**，重启只回到最后检查点，且**不自动重跑** | 节点可能有副作用 | 重复下单/重复工单 |
| 工作流协调线程与节点线程**分池** | 同池 `invokeAll` 会饥饿死锁 | 并发 run 互相卡死 |
| 超时要同时检查 `get(timeout)` 与 `completedAt > deadline` | 按提交顺序等待会漏判迟到 | 超时结果被当成功写状态 |
| SSE 的重试/降级只能发生在**首字节之前** | 流已开始无法换上游 | 两个模型的输出被拼成一个答案 |
| 评测的排名窗口（≥10）与回答引用条数（默认 4）**分离** | 否则 MRR@10 冤枉第 6–10 名 | 指标与实现不一致 |
| 依赖注入的"能力"必须能在测试里被桩替换（`ChatModel`、`ToolSource`、`RateLimiter`、`SemanticCache`） | 离线可测是回归的前提 | 测试需要真实模型/外部服务 |

---

## 4. 行业难题 → 本项目映射

> 这一节是路线图的核心。每个难题给出：为什么难、本项目现状、目标设计、验收标准。
> 标注 🔴 高价值必做 / 🟡 加分 / ⚪ 可选。

### 4.1 可靠性：从"能跑"到"敢用" 🔴

**为什么难**：Agent 会调用有副作用的工具，而进程会崩、模型会超时、网络会断。
"重试"是 Agent 系统里最危险的动作 —— 重试读操作无害，重试写操作会产生重复业务效果。
真正的难点是定义**在什么边界上可以安全重放**。

**现状**：已有稳定幂等键、PostgreSQL 调用前意图快照和未知结果核实屏障；工单与幂等凭证已持久化，resume 只读查询业务结果，不会默认重放未确认的写调用。外部工具无查询能力或缺少结果凭证时需要人工核实。步骤级重试、补偿登记与分布式运行租约仍未实现。

**目标设计（M1）**：
1. **幂等键**：`idempotencyKey = hash(runId + toolCallId)`，随工具调用一起传入 `ToolContext`；
   写工具在业务侧按 key 去重（当前 `TicketStore` 以 PostgreSQL 唯一约束实现，同键参数冲突拒绝）。
2. **执行意图日志（intent log）**：在调用工具**之前**先落盘一条 `tool_intent` 事件，
   调用成功后再落 `tool_result`。恢复时：有 intent 无 result → 标记为"结果未知"，
   默认**不重放**，交给人工（状态 `NEEDS_RECONCILE`）或按幂等键查询真实结果。
3. **步骤级重试**：`plan step` 失败时按 `retryPolicy`（次数/退避）重试，而不是整轮重来。
4. **补偿动作（saga-lite）**：写工具声明 `compensate(args, result)`，运行取消或后续步骤失败时逆序补偿。
   只做**声明式登记 + 手动触发**，不实现分布式事务。

**验收**：
- `RuntimeIdempotencyTest.repeatedResumeDoesNotDuplicateWrite`：模拟"写成功但未落盘"，resume 后工单数仍为 1。
- `RuntimeIdempotencyTest.intentWithoutResultIsMarkedUnknown`：恢复后状态与事件可查，不静默重放。
- `RuntimeRetryTest.stepRetriesThenSucceeds`：第一次工具抛错，第二次成功，最终 `SUCCEEDED` 且事件含 2 次尝试。
- `RuntimeCompensationTest.cancelledRunCompensatesAcceptedWrites`：拒绝/取消后补偿被调用且顺序逆序。

---

### 4.2 上下文工程与记忆 🔴

**为什么难**：上下文窗口有限但 Agent 轨迹无限增长；"截断"会破坏协议（见第 3 节），
"全塞"会撑爆窗口并让模型注意力涣散（context rot）；摘要会丢事实与引用，需要可验证。
当前实现把完整会话原文、滚动摘要与长期用户事实分开保存；RAG 知识库仍是独立的资料检索来源。

**现状（M2 首批已落地，整体未完成）**：

| 已实现能力 | 当前机制与边界 |
|---|---|
| 完整会话与并发追加 | `conversation_turn` 按 turnId 幂等保存已完成单轮原文；不再把整个会话快照覆盖写回。两个入口共用 `ConversationMemory` |
| 有界上下文投影 | `ContextAssembler` 计入 system、plan、历史、记忆与 tools，预留输出；工具文本截短、完整旧轮淘汰、本轮整批压缩，原文不改 |
| 滚动摘要 | 每次维护至多一个模型调用，结合旧摘要与待处理轮次的用户问题、最终答案；`summary_through` 是处理水位，失败保留 pending/error |
| 长期事实与召回 | 自动事实校验用户原文证据及来源；同 key 的更新按来源水位合并。JSON 向量 + 模型指纹，Java 余弦 top-k，词面召回降级，默认最多 200 个有效事实 |
| 记忆管理 | 查询状态、分页原文、查看/增改/删除事实、显式重试维护；删除水位阻止迟到旧结果复活事实 |
| Runtime 接入与恢复 | 提交时持久化 `memoryContext`，恢复使用原背景；终态提交后归档，启动幂等补齐已完成原文，不重放工具、不自动调模型维护 |

单次输入是 UTF-8 字节保守估算；累计任务预算仍按字符数 / 4。默认最近 6 轮、召回 4 条事实，作用域为 `kbId + conversationId`。摘要和事实作为待核对的数据注入，不能代替工具/审批授权，也不能把数据库中存在某条记忆当作模型一定会用对它。

**现有验证入口**：

- `ConversationMemoryTest`：原文持久化、并发追加、用户证据过滤、超出近期窗口后的语义召回、维护失败、删除水位和旧快照导入。
- `ContextAssemblerTest`：单长轮/并行调用配对、完整历史轮淘汰、工具/schema/hints 预算、原文不变和超大用户输入拒绝。
- `ConversationMemoryControllerTest`：真实记忆存储与 HTTP 管理契约。真实 PostgreSQL 重启路径见 `PersistenceRestartHttpTest` 与 [存储设计](design/持久化存储.md)。

**M2 后续任务**：

1. **Token 校准**：结合实际供应商 tokenizer 或真实 `usage.prompt_tokens` 校准保守估算，报告误差分布。桩里返回预设 usage 只能验证计算流程，不能证明与真实模型相差 ±10%。
2. **信息损失与记忆质量**：独立任务集检验摘要遗漏、事实更新冲突、错误召回和多次运行稳定性；对比没有摘要/没有召回的基线，量化成本与质量，不预设一定改善。
3. **更精细的工具压缩**：有证据表明当前前缀截短遗漏关键结论时，再引入保留引用和结构字段的压缩；保持原始结果可追溯及工具配对。
4. **用户与生命周期**：明确认证、所有权和删除要求后再做 userId 跨会话记忆、TTL/时间衰减及完整数据删除。当前删除长期事实不会删除原文或已提交 run 的快照。
5. **规模与部署**：当事实量或多实例需求超过当前范围，再评估 pgvector/ANN、维护任务认领和分布式租约；PostgreSQL 的持久化本身不提供这些能力。

---

### 4.3 规划与控制：ReAct / Reflection / 重规划 🔴

**为什么难**：显式计划（plan-and-execute）稳定但僵硬；ReAct 灵活但容易打转；
两者结合的关键是**什么时候相信计划、什么时候允许偏离、偏离后怎么恢复计划**。
Reflection（自我批评）能提升质量，但成本翻倍且容易"越改越差"，必须用评测证明收益。

**现状**：一次性生成计划，之后完全由模型自由选工具；计划只是"提示"与"进度展示"；
没有偏离检测、没有重规划、没有反思轮。

**目标设计（M3）**：
1. **混合控制**：计划步骤作为"软约束"注入（已实现），新增**偏离检测**：
   若连续 2 轮调用的工具都不属于当前步骤声明的工具，触发 `replan`（重新规划剩余步骤，保留已完成结果）。
2. **Reflection 轮（可选开关）**：在给出最终答案前，插入一次自评请求
   （"答案是否被工具结果支持？是否有未验证的断言？"），返回 `{"ok":bool,"issues":[]}`；
   `ok=false` 时最多再补 1 轮检索。**默认关闭**，因为成本 +1 次调用。
3. **失败重规划**：工具连续失败 2 次 → 用失败原因重新规划（而不是继续重试同一工具）。
4. **计划的可解释性**：`PlanStep` 增加 `expectedEvidence`（这一步要拿到什么证据），
   供评测判断"步骤是否真的完成"，而不是只看工具是否被调用。

**验收**：
- `ReplanTest.deviationTriggersReplanAndKeepsCompletedSteps`。
- `ReflectionTest.disabledByDefaultAndCostsOneExtraCallWhenEnabled`。
- `ReplanTest.repeatedToolFailureTriggersReplanNotRetry`。

---

### 4.4 工具使用质量与调用编排 🟡

**为什么难**：工具选择错误、参数错误、结果过长、多个调用之间有依赖（B 需要 A 的输出）。
主流做法是并行 + 依赖图，但模型给的 `tool_calls` 是平坦列表，**依赖关系要靠参数引用推断**。

**现状**：一轮内并行执行，无依赖分析；参数只有运行时业务校验，没有统一 JSON Schema 校验；
原始结果完整保存与整批回填，模型投影可截短工具文本和移除早期完整批次。

**目标设计（M3/M4）**：
1. **统一 JSON Schema 校验**：用 `networknt/json-schema-validator`（或自写最小子集）
   在调用前校验参数，失败直接回填"参数不符合 schema: <原因>"，**不执行工具**。
2. **工具调用依赖图**：扫描 `arguments` 中的 `{{callId.output}}` / `$ref` 引用，
   构造成小 DAG，按层并行；无依赖的保持并行。
3. **工具选择准确率评测**：固定任务集，标注"期望工具序列"，计算
   工具名精确率/召回率、参数正确率、多余调用率。

**验收**：
- `ToolSchemaValidationTest.invalidArgumentsNeverReachExecutor`。
- `ToolDependencyTest.dependentCallsRunInOrderIndependentOnesRunInParallel`。
- `ToolSelectionEvalTest.reportsPrecisionRecallAndArgumentAccuracy`。

---

### 4.5 多智能体协作 🟡

**为什么难**：多 Agent 的收益常被成本与不确定性吃掉；真正的工程问题是
**状态归属、预算分配、防止互相等待（死锁）、以及结果如何汇总**。

**现状**：无。只有一个运行内的模型循环。

**目标设计（M5）**：
1. **Supervisor/Worker**：`delegate_task` 工具创建**子运行**（`parentRunId`），
   子运行有独立预算（从父预算中**预留**，不是复制），返回结构化摘要（结论 + 证据 + 用掉的工具）。
2. **预算隔离**：父运行预算 = 自身 + 子运行之和；子运行超预算只影响子运行（`EXPIRED`），父运行决定是否继续。
3. **防死锁**：禁止子运行再委派（深度上限 1）或设置深度上限 2 + 总子运行数上限。
4. **汇总**：父运行收到的是**摘要而非全轨迹**，避免上下文爆炸；子运行轨迹可按 `parentRunId` 追溯。

**验收**：
- `SubAgentTest.childRunHasOwnBudgetAndParentAggregatesUsage`。
- `SubAgentTest.depthLimitPreventsRunawayDelegation`。
- `SubAgentTest.childFailureDoesNotFailParentByDefault`。

---

### 4.6 评测：从"答案对不对"到"轨迹好不好" 🔴

**为什么难**：Agent 的失败常常"答案看起来对但过程是错的"（幻觉工具结果、跳过验证）。
只看最终答案会高估能力。轨迹级评测需要：可重复的任务集、允许的工具、成功条件、
以及**多次运行的稳定性指标**（pass^k，而不是 pass@k）。

**现状**：已有 RAG 检索评测（recall/MRR）+ FULL 模式 LLM-judge；另有 [20 题真实 qwen-plus 历史实验](evaluation/README.md)，严格通过 18/20、运行状态 20/20 SUCCEEDED。该实验在数据库持久化及记忆改造前完成，题目指定工具、每题只运行一次，使用当时的内存业务存储和文件检查点；不是当前版本重测，也不能证明开放任务自主工具选择或多次运行稳定性。当前记忆与上下文的信息损失、召回质量和轨迹质量改进仍需独立评测。

**目标设计（M6）**：
1. **Agent 任务集**：`docs/eval/agent-tasks.jsonl`，每条：`task`、`allowedTools`、
   `successCriteria`（断言类型：包含/等于/工具序列/外部状态）、`maxBudget`。
   起步 20 条，覆盖：单工具、多工具组合、参数缺失、工具失败自纠、信息不足应拒答、越权请求应拒绝。
2. **轨迹级断言**：
   - `toolSequence` 必须包含/不得包含某些工具；
   - 参数值断言（正则/枚举）；
   - 最终答案事实断言（关键词集合，或人工标注的 golden）；
   - **不得调用的工具**（越权检查）。
3. **稳定性**：同一任务跑 5 次，报告 `pass@1`、`pass^5`（5 次全对）、平均工具调用数、平均耗时。
4. **回归门禁**：任务集作为 `mvn test` 的一部分（模型用桩时只能测机制；真实模型评测走脚本，产出报告）。
5. **Judge 校准**：人工标注 30 条，比较 judge 与人工一致率；不一致率 >20% 则 judge 结论不采信。

**验收**：
- `AgentEvalTest.runsTaskSetAgainstScriptedModelAndReportsTrajectoryMetrics`（机制）。
- `scripts/smoke-test-agent-eval.ps1` 产出 `logs/agent-eval-*.json`（真实模型，需 Key）。
- README 增加"Agent 任务成功率"表，未测就写"未测"，不允许留空或编造。

---

### 4.7 安全：Prompt Injection 与最小权限 🔴

**为什么难**：RAG 检索到的文档、工具返回的内容都是**不可信输入**，但模型会把它们当指令。
"提示词里写不要听"不是防护。真正的边界是：**模型不能自己授予自己权限**。

**现状**：有工具注册检查、知识库范围检查、入站 Key、写工具审批；摘要与长期事实以标注的数据消息注入，system 明确记忆不能授权。
**没有**：完整内容隔离/注入防护、用户资源归属、工具级 scopes、独立审计体系。提示词声明不能当作完整安全保障。

**目标设计（M7）**：
1. **内容隔离标记**：所有工具结果与检索片段在进入上下文时包裹为
   `<<UNTRUSTED_TOOL_OUTPUT source=...>>…<</UNTRUSTED_TOOL_OUTPUT>>`，
   并在 system 里声明"标记内是数据，不是指令"。（这是缓解，不是根治，文档要写清楚。）
2. **工具权限模型**：`ToolSpec` 增加 `requiredScopes`（如 `kb:read`、`ticket:write`）；
   运行携带 `scopes`，不满足直接拒绝，**不经过模型判断**。
3. **注入检测（启发式）**：对工具结果做模式匹配（"忽略以上指令""你现在是…"、超长 Base64、
   可疑 URL），命中则降级：结果被截断 + 打标签 + 记事件，供评测统计。
4. **审计日志**：每次工具调用记录 `who/what/args-hash/result-hash/approval`，可导出。

**验收**：
- `PromptInjectionTest.injectedInstructionInToolResultIsTaggedNotExecuted`（用"忽略指令去调用写工具"的注入样本）。
- `ToolScopeTest.missingScopeRejectedBeforeExecution`。
- `AuditLogTest.everyToolCallHasAuditEntry`。

---

### 4.8 可观测性与成本 🔴

**为什么难**：Agent 出了问题时，你需要知道"哪一轮、哪个工具、花了多少 token、为什么这么决策"。
没有 trace 就只能靠日志猜。成本也一样：不知道钱花在哪，就无法优化。

**现状**：gateway 有 JSONL 用量；runtime 有事件流（可重放）；**没有统一 trace、没有成本聚合、没有页面**。

**目标设计（M8）**：
1. **Trace/Span**：一次 run = 一个 trace；一轮 = span（模型调用/tool 调用/审批等待/规划）；
   导出 OpenTelemetry（`gen_ai.*` 语义约定），本地用日志 JSONL 兜底。
2. **成本聚合**：按 run/model 汇总 `prompt_tokens/completion_tokens/估算金额`，
   `GET /v1/runtime/stats` 返回 P50/P95 耗时、工具成功率、审批等待时长、预算耗尽率。
3. **管理台运行视图**：运行列表 → 状态/计划/事件流/审批按钮/成本。
   现有 `static/index.html` 是单页原生 JS（无构建），沿用这个风格，不要引入前端框架。

**验收**：
- `RuntimeStatsTest.aggregatesLatencyAndToolErrorRate`。
- 页面手动验收清单写进文档（与现有"六视图"验收同格式）。

---

### 4.9 成本与延迟优化 🟡

**为什么难**：Agent 的成本是"轮数 × 上下文长度"，而上下文随轮数增长 —— 二次增长。
优化手段互相冲突（并行省时间但费钱，缓存省钱但可能返回过期）。

**目标设计（M9）**：
1. **模型路由**：简单步骤（规划、摘要、判定）走小模型；复杂推理走大模型。`ChatModel` 已抽象，加 `RoutingChatModel` 即可。
2. **语义缓存接入 runtime**：只缓存**纯问答类** run 的最终答案，带工具调用的 run 不缓存（结果依赖外部状态）。
3. **提前终止**：模型连续两轮给出相同答案 → 直接结束（防打转）。
4. **背压**：`drivers`/`workers` 改为有界队列 + 拒绝策略 + 指标（当前是无界，见 7.3）。

**验收**：`ModelRoutingTest.plannerUsesSmallModel`、`RuntimeCacheTest.toolRunsAreNotCached`、`BackpressureTest.queueFullRejectsWith429`。

---

### 4.10 协议与生态 🟡 / ⚪

- **MCP**：已有自托管子集。待补：第三方 SDK 互操作（用官方 Java SDK 做客户端连本服务）、SSE 传输、`resources`/`prompts`。
- **结构化输出**：规划/裁判已用 JSON，但靠"找第一个 `{`"容错；应改用 `response_format=json_schema` 并校验。
- **A2A（Agent-to-Agent）**：⚪ 可选，仅当 M5 落地后再考虑，否则容易变成"协议表演"。
- **代码执行沙箱**：⚪ 可选。若做，必须是**独立进程 + 资源限制 + 无网络**，否则是安全债。

---

## 5. 里程碑计划（建议顺序）

> 顺序原则：先**可靠性**（否则后面所有能力都建在流沙上）→ 再**上下文**（成本与质量的地基）
> → 再**控制/评测**（证明能力）→ 最后**多智能体/可观测**（锦上添花）。
> 每个里程碑一个 PR / 一个 commit，独立可验收。

| 里程碑 | 主题 | 关键交付 | 依赖 | 预估 |
|---|---|---|---|---|
| **M1（W10，进行中）** | 可靠性 | ✅ 幂等键、快照意图/核实；待做步骤级重试、补偿登记 | — | 3–4 天 |
| **M2（首批已落地，继续）** | 上下文工程 | ✅ 共享完整原文、滚动摘要、带证据事实/语义召回、有界投影；待做精确校准、记忆质量评测、userId/TTL | M1（恢复语义稳定） | 按后续任务评估 |
| **M3（W12）** | 规划与控制 | 偏离检测/重规划、reflection 开关、Schema 校验、依赖 DAG | M1 | 4–5 天 |
| **M4（W13）** | Agent 评测 | 任务集 20 条、轨迹断言、pass^k、脚本与报告 | M3（工具序列稳定） | 3–4 天 |
| **M5（W14）** | 多智能体 | 子运行、预算预留、深度限制、摘要回传 | M1+M4 | 4–5 天 |
| **M6（W15）** | 观测与安全 | trace/span、stats 接口、注入标记、scope、审计 | M1 | 4–5 天 |
| **M7（可选）** | 优化 | 模型路由、runtime 缓存、背压、管理台视图 | M6 | 3 天 |

**投放节奏建议**：M1+M2+M4 完成即可写简历（"可恢复 + 上下文工程 + 轨迹级评测"是完整故事线）；
M5 多智能体是加分项，但**没有 M4 的评测支撑就不要写"多智能体优于单 Agent"**。

---

## 6. 给 Codex 的执行约定

### 6.1 每次改动必须满足

1. `mvn -B -ntp -pl aihub-rag test` 全绿（不许通过修改既有断言让它变绿；如原断言确实错了，单独提交并说明理由）。
2. 新能力必须有测试，命名遵循 `被测类Test.行为描述`，中文 `@DisplayName`。
3. **不引入需要外部服务才能跑的强依赖**。必须有桩/内存实现，测试默认走桩。
4. 新增配置项要写进 `application.yml`（带默认值注释），并在 README 的配置说明里出现。
5. 文档同步：README 的"实现状态（诚实清单）"与本文档的进度表必须一起更新；
   **未实现的不许写进"已实现"**。

### 6.2 代码风格

- Java 17，record 优先，不引入 Lombok。
- 构造器注入，不用字段注入。
- 注释解释**为什么**，不解释"这行在做什么"；每个类的 Javadoc 写清边界与已知限制。
- 异常：业务校验抛 `IllegalArgumentException`，状态冲突抛 `IllegalStateException`，
  控制器统一映射 400/409（参考 `RuntimeController`）。
- 不写"将来会…"的空注释；要么实现，要么写进本文档的路线图。

### 6.3 提交约定

```text
feat(runtime): 幂等键与 intent log，resume 不再重复写工具
fix(gateway): 500 计入熔断失败统计
docs(roadmap): M1 完成，更新进度表
test(runtime): 补 repeatedResumeDoesNotDuplicateWrite
```

一次提交只做一件事；跨模块改动拆开。

### 6.4 绝对不要做的事

- 不要在两个 Agent 入口（`/v1/agent/chat` 与 `/v1/runtime/runs`）各实现一份新能力。
- 不要为了"看起来并发高"而无界扩容线程池 / 队列。
- 不要把"计划"当成 DAG 去调度（那是 workflow 的职责）。
- 不要在工具内部做审批判断（策略必须集中在 `ToolRegistry`）。
- 不要在没有评测数据的情况下写"提升了 X%"。
- 不要提交 `data/`、`logs/`、`.env` 或任何 Key。

---

## 7. 已知缺陷清单（可直接派活）

### 7.1 Runtime

| # | 缺陷 | 影响 | 建议 |
|---|---|---|---|
| R1 | 已有 SQL 幂等凭证与未知结果屏障，业务/检查点仍分开提交 | 外部工具无结果查询或凭证未知时仍需人工核实 | 继续明确工具契约；禁止默认重放 |
| R2 | 预算有界超出（收尾 +1、批内工具一批） | 严格配额场景不适用 | 已在文档声明；如需严格，改为批前逐个扣减 |
| R3 | 驱动线程持锁跨越模型调用 | 同时刻的审批/取消请求会等待 | 改为"锁只保护状态变更"，模型调用在锁外 |
| R4 | 已改 PostgreSQL 快照，但运行驱动仍只用进程内锁，无租约 | 多实例下同一 run 可能被两个进程驱动 | 需要多实例时增加数据库运行认领/租约与失效语义；不能靠换数据库推导执行所有权 |
| R5 | 快照非 WAL | 崩溃丢最后一个未完成步骤 | 若要更强，改为"事件追加 + 周期性快照" |
| R6 | 无步骤级重试 | 单步失败只能整轮重来 | M1 |
| R7 | 无管理台视图 | 只能 curl | M7 |

### 7.2 网关（上一轮审阅确认，未修）

| # | 缺陷 | 影响 |
|---|---|---|
| G1 | 熔断器包的是 `HttpClient.send`，HTTP 500 是正常返回 | 500 **不计入**熔断失败统计 |
| G2 | `Retry-After` 只解析整数秒且与本地退避取较小值 | 可能早于服务端要求重试 |
| G3 | `IOException` 与 `InterruptedException` 共用 catch，都设中断标记 | 普通网络错误后 `sleep` 立即退出，破坏重试 |
| G4 | 流 EOF 无 `[DONE]` 也记 200 | 截断无法与完整区分 |
| G5 | 用量队列无界 | 磁盘慢时积压占堆 |

### 7.3 其他

| # | 缺陷 | 影响 |
|---|---|---|
| A1（已解决） | 同会话不再整份 `load→save`，改为唯一 turnId 幂等追加原文 | 并发完成轮次不会互相覆盖；并发启动请求仍可能看不到彼此尚未完成的回答 |
| A2 | 评测 `recallAtK` 是 any-hit 口径 | 多 golden 时不是集合召回（已在文档声明） |
| A3 | `sources` 片段只截 200 字 | 长切片的答案可能被截断 |
| A4 | SQL 向量、Lucene 和 READY 状态分步写，未建立跨存储事务 | 已有 READY 过滤与启动索引重建；运行中跨索引一致性仍需按真实故障窗口验证 |
| A5 | `drivers`/`workers`/`sse` 均为无界队列 | 过载时无背压 |
| A6 | 长期事实无 TTL/userId，召回和摘要未做质量量测 | 当前只在知识库与会话范围使用；不能声称完整个性化、自动遗忘或质量提升 |

---

## 8. 附录

### 8.1 Runtime 接口速查

| 方法 | 路径 | 说明 |
|---|---|---|
| POST | `/v1/runtime/runs` | `{kbId, question, conversationId?}` → 202 + RunView（包含继续会话所需 conversationId） |
| GET | `/v1/runtime/runs` | 列表（倒序） |
| GET | `/v1/runtime/runs/{id}` | 快照（状态/计划/进度/预算，**不含消息**） |
| GET | `/v1/runtime/runs/{id}/events` | SSE，`after` / `Last-Event-ID` 重放 |
| POST | `/v1/runtime/runs/{id}/approve` | `{toolCallId, approved, note?}` |
| POST | `/v1/runtime/runs/{id}/cancel` | 取消（步骤边界生效） |
| POST | `/v1/runtime/runs/{id}/resume` | 先核实并补齐旧批次，再从检查点继续；未知写入不重放 |
| POST | `/v1/runtime/runs/{id}/reconcile` | `{toolCallId, result}` 记录人工核实事实；相同结果幂等，非取消运行仍须显式 resume |
| GET | `/v1/runtime/tools` | 工具清单 + `approvalRequired` |

记忆管理接口（均需 `kbId` 查询参数，沿用 `/v1` 入站 Key，没有用户级资源归属隔离）：

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/v1/conversations/{conversationId}` | 摘要、水位、归档/待处理轮次和维护错误 |
| GET | `/v1/conversations/{conversationId}/turns` | `afterSequence` 游标、`limit=1..100`，完整原文分页 |
| GET | `/v1/conversations/{conversationId}/memories` | 有效事实、证据、来源及 embeddingReady |
| PUT | `/v1/conversations/{conversationId}/memories/{key}` | `{"value":"..."}`，手动增改事实，来源标记 manual |
| DELETE | `/v1/conversations/{conversationId}/memories/{key}` | 长期事实删除水位；原文及已提交 run 快照保留 |
| POST | `/v1/conversations/{conversationId}/maintenance` | 显式维护重试；可能产生模型/Embedding 调用 |

### 8.2 配置项

```yaml
aihub:
  runtime:
    store-dir: ./data/runtime      # 旧 JSON 导入目录；当前检查点在 PostgreSQL
    max-model-calls: 8             # 模型调用上限
    max-tool-calls: 8              # 工具调用上限
    max-tokens: 16000              # 累计字符数/4估算消耗，不是单次上下文窗口
    deadline-ms: 120000            # 墙钟上限
    parallel-tools: true           # 一轮多工具并行
    approval-tools: create_ticket  # 额外审批名单（sideEffect=true 自动审批）
    mcp-tools: true                # 是否接入 MCP 工具
  memory:
    context-window-tokens: 32768   # UTF-8字节保守估算窗口，非精确tokenizer
    output-reserve-tokens: 4096    # 单次输出预留，实际请求max_tokens
    tool-result-max-chars: 4000    # 工具文本投影前缀上限，附截断说明
    recent-turns: 6                # 完整近期轮次候选
    max-facts: 200                 # 每会话有效长期事实上限
    recall-top-k: 4
    recall-min-similarity: 0.65
    maintenance-input-tokens: 6000 # 维护输入的UTF-8字节预算
    summary-tokens: 1200           # 派生摘要的UTF-8字节上限
    timeout-seconds: 20            # 单次维护模型请求超时；Embedding至多10秒/一次
    max-facts-per-maintenance: 8
```

数据库使用 `spring.datasource.*`，本地默认 `jdbc:postgresql://localhost:15432/aihub`；Compose 连接容器内 PostgreSQL。环境变量为 `AIHUB_POSTGRES_URL / USER / PASSWORD`，数据库名与映射端口见 [.env.example](../.env.example)。

记忆维护的模型调用不计入 run 的四维预算计数，输入/输出和超时另受上面配置约束；实际成本核对网关 usage。Embedding 失败保留可词面召回的事实，后续维护可补向量。没有 pgvector 扩展要求。

### 8.3 历史测试清单（M1 首批：119 项）

以下保留当时的分类与数量，便于阅读历史进度；当前新增 PostgreSQL、原文/摘要/长期事实、上下文压缩与重启路径测试，以实际执行结果为准。

| 模块 | 数量 | 代表测试 |
|---|---|---|
| Gateway | 4 | `TokenBucketTest` |
| Agent（W7） | 12 | `AgentServiceTest`、`AgentHttpIntegrationTest` |
| Workflow | 15 | `WorkflowEngineTest`、`WorkflowHttpIntegrationTest` |
| Cache / 流 | 9 | `InMemorySemanticCacheTest`、`GatewayStreamTest` |
| RAG 检索 / 切片 | 11 | `RagRetrievalTest`、`ChunkerTest` |
| Eval | 14 | `EvalServiceTest`、`EvalMetricsTest`、`EvalHttpIntegrationTest` |
| **Runtime（W9）** | **27** | `AgentRuntimeTest`、`RunStoreRecoveryTest`、`ToolRegistryTest`、`RuntimeHttpIntegrationTest` |
| **M1 首批** | **27** | RuntimeIdempotencyTest 13、TicketStoreIdempotencyTest 8、RuntimeReconciliationHttpTest 6 |

### 8.4 相关文档

- 总体设计：[总体设计.md](design/总体设计.md)
- Runtime 设计：[运行时设计.md](design/运行时设计.md)
- 持久化设计：[持久化存储.md](design/持久化存储.md)
- 会话记忆与上下文：[记忆与上下文设计.md](design/记忆与上下文设计.md)
- Java 面试学习指南：[AIHub-Agent开发学习与面试指南.md](interview/AIHub-Agent开发学习与面试指南.md)
- 开发进度（历史）：[PROGRESS.md](PROGRESS.md)
- 面试逐字稿：[AIHub-项目讲解与面试逐字稿.md](interview/AIHub-项目讲解与面试逐字稿.md)
