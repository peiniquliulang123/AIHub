# AIHub 项目讲解与面试逐字稿

> **当前版本提示**：本文的 `6bb7f7c` 实现与 `b17c405` 实验是持久化改造前的基线。当前业务数据和运行检查点使用 PostgreSQL，工单幂等凭证可跨重启查询，工作流支持 INTERRUPTED 恢复，两个 Agent 入口共享会话记忆。最新机制与阅读路线见[Agent 学习指南](AIHub-Agent开发学习与面试指南.md)、[持久化说明](../design/持久化存储.md)和[记忆设计](../design/记忆与上下文设计.md)；下文历史性能数字不代表新版本测量。

> 更新日期：2026-11-29；业务源码基线：6bb7f7c（W9 Runtime + M1 可靠性首批）。
> 适用方向：高性能后端、Agent 工程。两版简历共用项目事实，按不同主线组织讲述。
> 验证依据：本轮新增可选量化实验后，mvn verify 共 119 项通过、双服务打包成功；受控调度与缓存及真实 Qwen 样本见第 5、7、11、13.7 节和 docs/evaluation。

## 阅读导航

1. [两版简历与逐条讲解索引](#resume)
2. [两种岗位的开场逐字稿](#opening)
3. [架构、请求路径与代码导航](#architecture)
4. [工具消息与 W7 兼容入口](#agent)
5. [并发调度与超时隔离：后端版第 1 条](#workflow)
6. [检索评测：Agent 版第 4 条](#retrieval)
7. [缓存与调用开销：后端版第 3 条](#cache)
8. [流式代理与流量治理：后端版第 4 条](#gateway)
9. [综合追问与架构取舍](#cross)
10. [两条连续模拟面试路线](#mock)
11. [测试证据、边界与练习顺序](#evidence)：[数据来源面试回答](#data-origin)
12. [参考资料](#references)
13. [Runtime 与 M1 共同主线](#runtime)：[执行控制](#runtime-control) · [工具协议](#runtime-tools) · [写入可靠性](#runtime-reliability) · [真实评测](#runtime-evaluation)

### 先统一讲述口径

这是一份个人开源项目讲稿。第一人称用于说明方案与取舍，应按自己真实完成和理解的工作表述贡献。测试里的故障注入不能改写成生产事故，模拟模型响应也不能改写成真实模型成功率。

| 已实现且可据源码讲解 | 对应边界 |
|---|---|
| W9 Runtime：运行状态机、显式计划、四维估算预算、审批、并行工具、文件检查点、事件重放 | 计划是软提示；预算在执行边界检查，非严格费用硬上限；无跨实例接管 |
| M1 首批：稳定幂等键、调用前意图、确认结果、NEEDS_RECONCILE、只读及人工核实 | 意图仍随文件快照保存，非独立 WAL；内置工单幂等凭证在内存；无跨系统 exactly-once |
| W7 兼容入口：Function Calling、完整用户轮次裁剪、MCP HTTP | 十四条软窗口只属于 ConversationStore；Runtime 没有复用这套裁剪，也没有摘要与长期记忆 |
| W6 工作流：DAG 前沿调度、分支、重试、超时、进程内恢复 | 批次屏障推进；运行记录在内存；与 Runtime 文件恢复不同 |
| RAG：向量 / BM25 / RRF / Rerank、引用与四模式评测 | 内存暴力向量扫描；已有真实小样本流程结果，但尚无有区分度的质量收益证据 |
| 缓存：精确优先、语义匹配、TTL / LRU、revision 隔离 | 数字保护为启发式，版本检查非事务快照，已有固定重复负载对照，尚无真实语义误命中率或生产性能收益数据 |
| 网关：SSE、路由、令牌桶、异步用量记录及治理分支 | G1—G5 缺口仍见第 8.5 节；没有代表性高并发吞吐结论 |
| 119 项单元、HTTP / MockMvc 接口测试通过 | 本地协议桩和脚本模型用于验证机制，不替代真实 Agent 任务评测 |

仓库中的运维资料、静态巡检和内存工单是演示输入与写工具落点，不是实习或企业部署经历。电商售后只是讨论过的选题，未实现。项目对外定位为通用 Java AI 应用平台与 Agent 运行时。

<a id="resume"></a>
## 1. 两版简历与逐条讲解索引

### 1.1 投递正文与讲稿分开维护

- [高性能后端版简历](AIHub-简历-高性能后端版.md)：按并发调度、写入恢复、缓存、流式代理的顺序。
- [Agent 工程版简历](AIHub-简历-Agent工程版.md)：按运行控制、工具协议、审批恢复、检索评测的顺序。

两份简历各四条 STAR，使用同一个项目名称与仓库。正文以这两个文件为准，本讲稿负责展开技术细节与追问，避免再维护第三份内容不同的“推荐简历”。技术栈与关键词要针对实际 JD 调整，有源码依据才保留。[Harvard 简历写作建议](https://careerservices.fas.harvard.edu/resources/create-a-strong-resume/)

### 1.2 八条简历描述分别怎样讲

| 编号与简历条目 | S / T：遇到的问题与需要保证的行为 | A：关键机制 | R：证据与讲稿入口 |
|---|---|---|---|
| B1 并发调度与超时隔离 | 协调任务等待同池子任务；取消后任务仍可能返回 | 协调 / worker 分池、deadline、completedAt、集中提交 | WorkflowEngineTest 的饥饿、迟到输出、恢复用例；[第 5 节](#workflow) |
| B2 检查点与写入恢复 | 写入已生效、结果快照尚未提交；无法判断能否重放 | SHA-256 幂等键、INTENT / RESULT、只读核实、人工补录 | 重新读盘的故障窗口测试与 HTTP 核实；[第 13.4 节](#runtime-reliability) |
| B3 缓存复用正确性 | 重复调用与资料更新、相似问题错用、半句缓存相互冲突 | 精确优先、Scope、TTL / LRU、数字锚点、完整流回填 | 调用次数、版本变化、流中断的回归；[第 7 节](#cache) |
| B4 流式代理与流量治理 | 不同模型接入、长连接转发和写盘耦合 | Spring MVC / SseEmitter、HttpClient、按键分桶、后台 JSONL | 内存桶测试、已有链路验收；不推导 QPS；[第 8 节](#gateway) |
| A1 状态机与执行预算 | 方法循环没有持久状态，任务无法中途观察、审批和恢复 | AgentRun、软计划、四维检查、检查点、SSE、无工具收尾 | W9 状态机 / 预算 / 文件恢复测试；[第 13.2 节](#runtime-control) |
| A2 工具协议与并行执行 | 多工具完成乱序、失败反馈或半批结果破坏关联 | assistant 原样保存、MCP 适配、并行计算、原序回填 | 并行与配对测试、MCP HTTP 接口测试；[第 13.3 节](#runtime-tools)，W7 原理补充见[第 4 节](#agent) |
| A3 审批与未知结果恢复 | 写工具不能自行授权，未知效果不能当成确定失败再试 | 注册表审批、意图先保存、未知屏障、reconcile | M1 新增 27 项，包括部分审批和取消核实；[第 13.4 节](#runtime-reliability) |
| A4 检索与评测可信性 | 精排可能回退；引用数量、排名评价和答案来源容易混淆 | 四模式、查询向量复用、双窗口、实际生效统计 | Eval / Retrieval 回归及真实小样本复验；[第 6 节](#retrieval) |

### 1.3 关键词与证据

| 方向 | 可使用的关键词 | 实现依据 |
|---|---|---|
| Java 并发 | JUC、ExecutorService、Future、ConcurrentHashMap、DAG、超时隔离 | WorkflowEngine、AgentRuntime；不能扩大成无界并发能力 |
| 可靠性 | 状态机、Checkpoint、幂等、INTENT / RESULT、Reconciliation、故障注入 | AgentRun、FileRunStore、ToolExecution、ToolContext、RuntimeIdempotencyTest |
| Agent | LLM、Function Calling / Tool Calling、MCP、JSON-RPC 2.0、人工审批、并行工具 | AgentRuntime、ToolRegistry、McpToolSource；MCP 为当前自托管子集 |
| 检索与评测 | RAG、Embedding、Hybrid Search、BM25、RRF、Rerank、Recall@5、MRR@10、消融 | RagChatService、Lucene、EvalService；当前 Recall 是 any-hit 口径 |
| 缓存与网关 | Semantic Cache、TTL、LRU、SSE、OpenAI 兼容协议、令牌桶、异步记录 | InMemorySemanticCache、OpenAiProxyService、JsonlUsageRecorder |
| 工程交付 | JUnit 5、Mockito、HTTP / MockMvc 集成测试、Maven、Docker Compose、GitHub Actions | 对应测试、POM、Compose、CI 配置 |

Redis Lua / Lettuce 已有可选限流实现，但默认部署和既有测试没有验证多实例共享配额。MySQL、Kafka、Milvus、Elasticsearch、ClickHouse、Kubernetes、Spring AI、LangGraph、虚拟线程、多 Agent、跨实例接管目前不作为已落地技术栈。Lucene 不等于已经接入 Elasticsearch，CI 用 JDK 21 也不代表执行器用了虚拟线程。

“高性能后端”是投递方向。现阶段用并发机制、调用开销和正确性证据说明能力，真实 QPS、P95 与资源收益需要代表性压测后才能填写。两版都不使用未测的提升百分比。

<a id="opening"></a>
## 2. 两种岗位的开场逐字稿

### 2.1 后端版：约 30 秒

> AIHub 是我做的 Java AI 应用平台。后端侧我重点处理四个问题：协调与节点共池的线程饥饿、超时任务迟到结果、写入成功但检查点丢失，以及重复问答的模型调用开销。我实现了分池调度、集中提交、文件检查点与未知写入核实、精确优先缓存，还有 SSE 聊天代理。已有 119 项机制与接口测试；受控 4×25ms 独立节点、并发 1 时，P95 从 120.5ms 降至 33.6ms，真实模型和生产容量另测。

### 2.2 后端版：约 2 分钟

> 这个项目服务于知识检索和 Agent 任务，但我在后端版里重点讲执行系统。
>
> 第一个难题是工作流的线程饥饿。协调任务提交子任务以后还要等待，如果共用固定池，协调线程占满资源后，子任务就无法执行。我拆分协调与 worker 线程池，按 DAG 就绪前沿推进，并把结果提交留在协调线程。超时除了 Future.get 的等待期限，还检查计算实际完成时间，避免一个晚等待、早已超时的 Future 被误判成功。
>
> 第二个是恢复。只有快照还不够，因为工具可能已经写入业务记录，但结果没保存。我给调用生成稳定幂等键，调用前先保存意图；重启后存在意图但没有结果，就暂停核实，只查询业务凭证，不默认再次写入。查不到时由人工确认，并保留明确状态和事件。
>
> 第三个是调用开销。缓存先做归一化精确匹配，命中后跳过向量化和生成；语义缓存按资料版本与模型隔离，配合 TTL / LRU 和完整流回填，减少错误复用。
>
> 网关使用 Spring MVC 的 SseEmitter 和 JDK HttpClient，提供统一协议、令牌桶和后台用量记录。当前结果来自针对这些故障模式的测试，没有把简单并发用例说成生产吞吐。我最有把握展开的是超时结果提交和写入未知窗口。

### 2.3 Agent 版：约 30 秒

> AIHub 是一个 Java Agent 应用平台与运行时。我把任务从同步工具循环建模为可查询、可审批、可恢复的运行对象，实现软计划、四维估算预算和事件重放；多工具并行但按原序回填。写调用先记录意图，结果未知就暂停核实。RAG 提供带引用的检索工具和四模式评测。119 项测试验证机制；新增真实 Qwen 的 20 题指定工具样本，严格通过 18 题，平均模型调用 3.10 次，失败轨迹保留。

### 2.4 Agent 版：约 2 分钟

> 我希望研究的，是模型提出工具调用以后，应用怎样可靠地完成任务。模型负责选择工具和参数，执行器负责协议、授权、预算与状态，不能让模型自己决定是否获得写权限。
>
> 我最初有同步 Function Calling 入口，能演示工具发现和消息配对。后续把长期执行状态放进 AgentRun，通过规划、执行、等待审批、中断和终态驱动。计划是给模型的软提示，没有被当成 DAG 强制调度。四维预算检查模型次数、工具次数、估算 Token 和总时长，耗尽后去掉工具定义进行收尾。
>
> 工具通过统一接口接入，本地工具与 MCP 来源可以合并。一轮内可以并行执行，但结果按模型原调用顺序回填，保持调用 ID 配对；需要审批时先整批挂起，未完成批次不能交给下一次模型请求。
>
> 我重点补了写入可靠性。稳定键由执行器生成，业务工具按键去重；意图必须先保存，结果未确认时进入 NEEDS_RECONCILE。恢复只查询或记录人工核查结果，不把未知写入当成失败重做。部分审批、策略变严和取消后核实都有测试。
>
> 检索方面，我使用向量与 BM25、RRF 和精排，并关注四模式实验与实际执行路径对应。整体有 119 项自动化测试，其中 M1 新增 27 项。它们说明机制符合断言；另外固定 20 题经真实 Qwen 运行，严格通过 18/20，平均 3.10 次模型调用。两道写入题在成功创建后仍调用不存在的 wait_for_approval，已保留为失败。题目指定了工具，尚不能证明开放任务自主选工具能力。

### 2.5 约 5 分钟：两版共同的完整讲述

> AIHub 的定位是面向 Java 开发者的轻量 AI 应用平台。整体有两个服务：gateway 负责聊天模型的协议接入和治理，rag 服务承载知识库、Agent Runtime、工作流、评测与管理台。Embedding 和 Rerank 当前直连模型服务，不经过聊天网关。
>
> 我先把资料接入做成异步链路：Tika 解析、按字符切片、保留 Markdown 标题路径、批量向量化，再顺序写向量与 Lucene。当前是内存索引，没有跨存储的原子发布，也不是严格 Token 切片。
>
> 检索有向量和 BM25 两路。我用 RRF 按名次融合，减少分数量纲问题，再尝试精排；精排失败会回到融合排序。回答携带来源，但来源存在不能直接证明回答中的每个断言都被支持，所以检索、生成和引用质量需要分别验证。
>
> Agent 的主线现在是 Runtime：提交返回运行 ID，用户通过状态和事件观察过程。规划先生成结构化步骤，之后每轮由模型选择工具，步骤只提供提示与进度展示。四维预算是边界检查和估算，不是严格账单上限，长时间调用也不会被它立即打断。
>
> 工具适配层把 Function Calling 定义映射到本地或 MCP 工具。并行线程只执行调用，由驱动线程保存结果和提交消息，按原调用顺序回填。存在审批要求时，先整批挂起；逐个批准的工具可以先执行，但消息仍要等整批结果完整才提交。后续拒绝不回滚已批准的副作用。
>
> 持久化采用每个运行一份 JSON 快照。M1 解决的关键问题是“业务写入与结果保存不能成为同一事务”。我在工具调用前保存意图和稳定幂等键，业务工具负责按键去重；若重启后只看到意图，就不能猜测是否执行成功。执行器只查凭证，查不到就等人工核实。已取消的运行也可以补录外部事实，但保持取消终态，不重新执行。
>
> 工作流是另一条控制路径，执行显式 DSL，支持判环、变量检查、并行、条件和重试。协调与计算分池解决等待资源循环；deadline 包含 worker 排队，并检查 completedAt 后才提交结果。工作流恢复仍只在内存中，不能与 Runtime 文件恢复混为一谈。
>
> 为比较检索方案，我保留四模式消融，区分评测前十名和生成引用条数，复用已经评分的检索结果生成答案，并披露精排生效情况。已有真实小样本四模式结果相同，说明目前没有足够证据宣称混合或精排带来质量提升。
>
> 缓存精确命中先于向量化，语义匹配按知识库、资料版本和生成模型隔离；TTL、LRU、数字锚点和完整流回填分别约束不同风险。版本读取不是事务快照，仍可能发生并发变更；真实误命中与延迟收益也要单独测。
>
> 当前 119 项测试覆盖执行协议、并发和崩溃窗口等机制，Docker Compose 可运行两个服务。Runtime 快照可在数据目录保留时跨进程恢复，但知识库与工单业务记录仍在内存，也没有多实例租约。我会根据岗位，优先展开并发调度，或者审批与未知结果恢复。

### 2.6 为什么做、自研价值与贡献

**面试官：为什么做这个项目？**

> 我想把模型接入后应用仍要解决的问题研究清楚：工具结果如何关联，超时输出何时可提交，写入未知时怎样恢复，实验到底评价了哪条路径。我用熟悉的 Java 实现这些机制，提供能够运行和复查的代码与测试。

**追问：为什么不直接用成熟框架？**

> 实际交付时，我会先比较框架的协议、恢复能力和维护成本。个人项目中，我聚焦自研运行控制、调度与评测，HTTP、解析、搜索和熔断使用现有库。引入官方 SDK 或成熟引擎后，已有任务和故障测试仍可用于验证替换是否保留语义，自研本身不证明方案效果更好。

**追问：你最有把握的贡献是什么？**

> 我会选自己能够画出调用链、解释代码并复现反例的两三个问题。后端方向可以讲线程饥饿和迟到结果，Agent 方向可以讲未知写入和部分审批。使用过 AI 编码工具时如实说明，现场展示自己对代码和验收的掌握，不预设不存在的生产规模或开发时长。

<a id="architecture"></a>
## 3. 架构、请求路径与代码导航

### 3.1 一张图讲清职责

~~~text
同源管理台 / HTTP 客户端
          |
          v
aihub-rag（Spring MVC）
  ├─ 入库：Tika -> 切片 -> Embedding -> 内存向量 / Lucene
  ├─ RAG：精确 / 语义缓存 -> 双路召回 -> RRF -> Rerank -> 引用 / 生成
  ├─ Runtime：运行对象 -> 软计划 -> 模型选择工具
  │    ├─ ToolRegistry -> 本地工具 / MCP 来源 -> 工具并行执行
  │    ├─ 审批 -> 意图快照 -> 结果确认 -> 原序回填
  │    ├─ UNKNOWN -> 只读核实 / 人工 reconcile -> 显式 resume
  │    └─ FileRunStore：messages / plan / budget / intents / events
  ├─ W7 兼容 Agent：同步循环 + ConversationStore 轮次裁剪
  ├─ Workflow：DSL -> 协调池 -> 节点池 -> 状态 / 内存事件
  └─ Eval：QA -> 四模式检索 -> 排序指标 / 可选 FULL 裁判
          |
     聊天生成 / Function Calling
          v
aihub-gateway：鉴权 -> 路由 / 令牌桶 -> SSE / JSON -> 后台用量记录
          |
          v
    OpenAI 兼容模型服务
~~~

### 3.2 谁拥有状态，谁决定下一步

| 路径 | 控制者与状态 | 恢复和并发边界 |
|---|---|---|
| Runtime | AgentRuntime 驱动；模型选择工具；AgentRun + 文件快照拥有运行事实 | 单 run 锁串行驱动；文件目录保留时可重启恢复；未知写入先核实 |
| Workflow | 用户提交图，WorkflowEngine 按依赖调度；WorkflowRun 拥有节点状态 | 协调 / worker 分池；内存运行与事件；仅进程内恢复 |
| W7 Agent | AgentService 同步循环；ConversationStore 保存会话 | 软窗口裁剪；同会话 load-execute-save 未串行化；不持久化 |
| 业务工单 | TicketStore 拥有记录和业务幂等映射 | 当前内存；与运行快照不是同一个事务，也不跟随快照自动恢复 |

> 网关集中维护聊天协议和供应商配置；rag 内仍按能力分包。两个服务不自动构成高可用，多实例时还要处理索引、会话、运行认领和授权。新增恢复能力集中在 Runtime，没有在两个 Agent 入口重复实现。

### 3.3 源码导航

| 讲述入口 | 关键文件 | 要找的方法或字段 |
|---|---|---|
| Runtime 控制与 API | [AgentRuntime](../../aihub-rag/src/main/java/com/aihub/rag/runtime/AgentRuntime.java)、[RuntimeController](../../aihub-rag/src/main/java/com/aihub/rag/runtime/RuntimeController.java) | submit、planning、acting、approve、resume、reconcile、step |
| 运行事实与检查点 | [AgentRun](../../aihub-rag/src/main/java/com/aihub/rag/runtime/AgentRun.java)、[FileRunStore](../../aihub-rag/src/main/java/com/aihub/rag/runtime/FileRunStore.java) | toolExecutions、pendingApprovals、pendingResults、save、findUnfinished |
| 写调用与核实 | [ToolExecution](../../aihub-rag/src/main/java/com/aihub/rag/runtime/ToolExecution.java)、[ToolContext](../../aihub-rag/src/main/java/com/aihub/rag/runtime/ToolContext.java)、[TicketStore](../../aihub-rag/src/main/java/com/aihub/rag/runtime/tools/TicketStore.java) | INTENT / RESULT / UNKNOWN、forCall、create、findByIdempotencyKey |
| 工具适配 | [ToolRegistry](../../aihub-rag/src/main/java/com/aihub/rag/runtime/ToolRegistry.java)、[McpToolSource](../../aihub-rag/src/main/java/com/aihub/rag/runtime/tools/McpToolSource.java) | resolve、needsApproval、execute、recoverResult |
| W7 对照入口 | [AgentService](../../aihub-rag/src/main/java/com/aihub/rag/agent/AgentService.java)、[历史 ConversationStore](https://github.com/peiniquliulang123/AIHub/blob/6bb7f7c/aihub-rag/src/main/java/com/aihub/rag/agent/ConversationStore.java) | chat、executeTool、load、save、trim |
| MCP 子集 | [McpClient](../../aihub-rag/src/main/java/com/aihub/rag/agent/McpClient.java)、[McpServerController](../../aihub-rag/src/main/java/com/aihub/rag/agent/McpServerController.java) | listTools、rpc、callTool、handle、toolsCall |
| RAG / 缓存 | [RagChatService](../../aihub-rag/src/main/java/com/aihub/rag/chat/RagChatService.java)、[InMemorySemanticCache](../../aihub-rag/src/main/java/com/aihub/rag/cache/InMemorySemanticCache.java) | prepare、retrieve、answer、streamAnswer、remember |
| 入库 / 检索 | [IngestionService](../../aihub-rag/src/main/java/com/aihub/rag/ingest/IngestionService.java)、[KeywordSearcher](../../aihub-rag/src/main/java/com/aihub/rag/search/KeywordSearcher.java)、[RrfMerger](../../aihub-rag/src/main/java/com/aihub/rag/search/RrfMerger.java) | ingest、replaceDoc、search、merge |
| 工作流 | [DslParser](../../aihub-rag/src/main/java/com/aihub/rag/workflow/DslParser.java)、[WorkflowEngine](../../aihub-rag/src/main/java/com/aihub/rag/workflow/WorkflowEngine.java) | parse、validate、execute、submit、complete、resume |
| 评测 | [EvalService](../../aihub-rag/src/main/java/com/aihub/rag/eval/EvalService.java)、[EvalMetrics](../../aihub-rag/src/main/java/com/aihub/rag/eval/EvalMetrics.java) | runEval、recallAtK、mrr、rerankAppliedCount |
| 网关 | [OpenAiProxyService](../../aihub-gateway/src/main/java/com/aihub/gateway/service/OpenAiProxyService.java) | blockingChat、streamPipeline、pumpLines、resolveChain |

先记入口、事实的所有者、状态提交位置和反例测试，再深入实现。类注释中的目标能力与当前测试能证明的结果应分开。


<a id="agent"></a>
## 4. 工具消息与上下文协议：W7 兼容入口及 Runtime 对照

本章代码与“当前”默认指 /v1/agent/chat 的 W7 同步入口。投 Agent 工程版时，先讲第 13 节 Runtime，再用本章解释通用的消息配对原理。十四条软窗口、每轮顺序执行和旧 listener 事件时点不能套到 Runtime：新入口有并行工具、文件检查点和四维估算预算，但尚未接入 ConversationStore 的裁剪。

### 4.1 STAR 拆解与讲述主线

| STAR | 需要讲清的内容 |
|---|---|
| S：场景 | Agent 需要把模型返回的工具调用转换为真实执行，再把结果交给下一轮模型；历史消息会随着执行增长，工具也可能失败。 |
| T：任务 | 保持调用与结果配对，防止记忆裁剪破坏协议；让工具失败可反馈，同时限制工具循环，保留可检查的执行轨迹。 |
| A：行动 | 实现 Function Calling 循环、MCP 工具适配、完整用户轮次裁剪、注册工具检查、工具错误回填和轮次耗尽后的无工具收尾。 |
| R：结果 | 离线测试检查了实际下一轮请求中的 `tool_call_id` 和工具内容，验证了长轮次裁剪、未注册工具阻断、错误回填与收尾答案入记忆；HTTP 集成覆盖本应用 MCP 调用、追问和 SSE 事件。 |

这里的结果是**执行机制和接口链路得到验证**，不能换成“真实模型能够稳定自纠错”或“任务成功率达到某个百分比”。当前没有这样的质量数据。

### 4.2 两分钟口述逐字稿

> Agent 这部分，我重点处理的是多轮工具执行中的消息一致性和失败边界。
>
> 一次调用模型以后，模型可能直接回答，也可能返回 `tool_calls`。如果返回工具调用，我先把整条 assistant 消息保留，再逐个解析工具名称和参数，调用真实工具，最后把每个结果作为 `role=tool` 消息追加进去。结果上的 `tool_call_id` 必须指向对应调用，这样下一轮模型才能知道某条结果属于哪次操作。
>
> 这里有一个容易忽略的问题：历史记录不能简单保留最后若干条消息。这样可能留下工具结果，却裁掉对应的 assistant 工具调用。我把窗口裁剪的边界调整为完整用户轮次，同时保留最初的 system 消息，让一个用户请求下的工具调用和结果一起保留或淘汰。
>
> 工具执行失败时，我会把错误转成工具结果回填，让模型知道这次执行没有成功，而不是把异常吞掉当成空结果。工具是否注册、是否访问当前知识库，由代码检查；模型负责根据结果继续选择下一步。
>
> 为限制无限调用，执行循环有最大轮数，默认是五轮。耗尽后再发起一次不带 tools 的收尾请求，并把实际答案写入记忆。不过这只是受控结束调用路径，不保证最后一次模型请求一定成功，也不是严格的 Token 或总时长预算。
>
> 验证上，我既检查最终回答，也抓取下一轮发给模型的消息，确认调用 ID 和结果内容正确；HTTP 集成再验证真实 MCP 接口、会话追问和事件输出。真实模型的工具选择正确率，是下一阶段需要补充的评测。

### 4.3 源码导航与真实调用路径

| 代码入口 | 职责 |
|---|---|
| [`AgentController.chat`](../../aihub-rag/src/main/java/com/aihub/rag/api/AgentController.java#L51) | 校验请求，选择普通 JSON 返回或 SSE 事件返回。 |
| [`AgentService.chat`](../../aihub-rag/src/main/java/com/aihub/rag/agent/AgentService.java#L63) | 多轮调用的控制者，拥有下一轮决策、消息追加和结束逻辑。 |
| [`ConversationStore.load/save/trim` 历史源码](https://github.com/peiniquliulang123/AIHub/blob/6bb7f7c/aihub-rag/src/main/java/com/aihub/rag/agent/ConversationStore.java#L27) | 内存会话与知识库绑定，构造历史记录，按完整用户轮次裁剪。 |
| [`McpClient.listTools/callTool`](../../aihub-rag/src/main/java/com/aihub/rag/agent/McpClient.java#L63) | 发现工具、转换 Schema、通过 JSON-RPC HTTP 执行工具。 |
| [`McpServerController.handle/toolsCall`](../../aihub-rag/src/main/java/com/aihub/rag/agent/McpServerController.java#L55) | 自托管 MCP 方法分发，提供 `kb_search`。 |
| [`GatewayChatClient.blocking`](../../aihub-rag/src/main/java/com/aihub/rag/chat/GatewayChatClient.java#L40) | 发送对话生成请求到模型网关。Agent 当前每轮使用阻塞式、非流式模型请求。 |

一次请求的真实顺序如下：

```text
POST /v1/agent/chat
  → 请求和知识库存在性校验
  → load(conversationId, kbId, question)，追加 user 消息
  → 组装内置工具 + MCP 发现的工具定义
  → 网关聊天请求：messages + tools + tool_choice=auto，stream=false
     ├─ 有 tool_calls
     │   → 保存 assistant 原始消息
     │   → 顺序执行本轮各工具
     │   → 记录工具轨迹，回填匹配 ID 的 tool 消息
     │   → 下一轮模型请求
     └─ 无 tool_calls
         → 读取 content，追加 assistant 答案
         → save 会话，返回 answer + trace
  → 如果工具循环耗尽：再请求一次无 tools 的收尾答案
```

当前没有调用工作流引擎来驱动这个循环。`AgentService` 控制动态工具选择的轮次；工作流引擎执行显式 DSL，两者是不同入口。不要把 DAG 节点状态说成 Agent 循环的持久化执行状态。

### 4.4 为什么必须先存 assistant，再追加 tool

以下为 [`AgentService`](../../aihub-rag/src/main/java/com/aihub/rag/agent/AgentService.java#L85) 的源码节选，中间的真实执行逻辑省略：

```java
Map<String, Object> assistantMsg = objectMapper.convertValue(message, Map.class);
messages.add(assistantMsg);
// 按本轮 toolCalls 逐个执行，得到 result
Map<String, Object> toolMsg = new LinkedHashMap<>();
toolMsg.put("role", "tool");
toolMsg.put("tool_call_id", tc.path("id").asText());
toolMsg.put("content", result);
messages.add(toolMsg);
```

工具结果不是一条普通聊天消息。模型可能在一次 assistant 响应中提出多个调用，工具名称相同也不代表调用相同，调用 ID 才是这次请求的关联键。保留 assistant 消息，才能保留每个工具的名称、参数和 ID；回填 `role=tool`，才能明确内容来自工具执行。

例如以下为**消息结构示例**，不是模型实测记录：

```json
[
  {"role":"user","content":"查资料并统计知识库文档"},
  {"role":"assistant","tool_calls":[
    {"id":"c1","type":"function","function":{"name":"kb_search","arguments":"{\"query\":\"使用方法\"}"}},
    {"id":"c2","type":"function","function":{"name":"count_kb_documents","arguments":"{}"}}
  ]},
  {"role":"tool","tool_call_id":"c1","content":"检索片段……"},
  {"role":"tool","tool_call_id":"c2","content":"共 3 个文档……"}
]
```

当前工具按 `for` 循环**顺序执行**。没有实现本轮多工具并行、依赖分析或并发限额。`maxRounds` 也不等于工具调用次数上限：一轮可以返回多个工具调用。

### 4.5 窗口裁剪：保持协议完整，不承诺硬 Token 上限

[`ConversationStore.trim` 历史源码](https://github.com/peiniquliulang123/AIHub/blob/6bb7f7c/aihub-rag/src/main/java/com/aihub/rag/agent/ConversationStore.java#L54) 的算法是：

1. 消息数不超过 `WINDOW + 1` 时不裁剪。`WINDOW=14`，另外一条是 system。
2. 计算期望截断位置 `cutoff = messages.size() - WINDOW`。
3. 从历史中寻找第一条位置不小于 `cutoff` 的 user 消息；若后面没有这样的 user，保留扫描到的最后一个 user 起始的完整轮次。
4. 保留第零条 system，并保留选定 user 到末尾的全部消息。

取舍在于：完整性优先于精确条数。当前用户的一轮如果有很多工具交互，可能超过 14 条，保存时也可能保留这个完整长轮；下一轮载入时可整体淘汰过长旧轮。不能说“历史严格只有 14 条”，更不能说“上下文 Token 已有硬上限”。单个工具结果也没有按 Token 截断，`preview` 只限制轨迹中展示的 120 个字符，进入模型上下文的仍是完整工具结果。

内存只在请求开始和成功得到最终答案后执行 load/save，当前循环中间没有持续压缩。摘要记忆、长期向量记忆、Token 预算、中途检查点及跨重启恢复均未实现。

### 4.6 错误处理、收尾与访问边界

当前的三条执行边界在 [`AgentService`](../../aihub-rag/src/main/java/com/aihub/rag/agent/AgentService.java#L95)：

- **注册工具检查：** 解析参数为 Map 后，确认模型提出的名称属于本次实际提供的 tools。未注册名称不会进入 MCP 调用。
- **知识库范围检查：** 内置文档统计与 `kb_search` 只能访问当前知识库，缺省 ID 会使用当前知识库；会话也绑定知识库。其他外部 MCP 工具通过默认分支调用，不具备统一资源级权限策略。
- **工具失败反馈：** 参数解析和工具执行的异常变成字符串工具结果，模型仍可继续接收反馈。模型请求失败、监听器发送事件失败等不会被这里转换成工具错误，可能使整个请求失败。

工具 Schema 当前提供给模型，但服务端没有统一执行完整 JSON Schema 校验。自托管 `kb_search` 有 query/kbId 非空、topN 范围和知识库存在性检查，不能概括为所有工具都具备严格类型验证。

轮次耗尽时，执行器追加一条临时 system 收尾指令，再发一次没有 `tools` 的请求；拿到答案后移除这条临时指令，保存实际 assistant 答案。这样下一轮能承接答案，而不会把“已经到上限”错误地当成后续会话的永久约束。最后一次调用仍可能失败或返回空内容，当前注释中的“保证必有答案”不应原样作为面试承诺。

### 4.7 MCP 和 SSE 的实际范围

MCP 客户端在每次 `AgentService.chat` 的工具组装阶段重新执行 `initialize → notifications/initialized → tools/list`；不是只在新 conversation 创建时执行。发现失败时退回内置工具。`callTool` 检查 JSON-RPC 版本、数值请求 ID 是否匹配、协议 error 和工具 `isError`，仅拼接 `content` 中的文本部分。

源码固定声明 `2024-11-05` 协议版本，传输采用独立 POST 和 JSON 响应。客户端没有验证初始化协商返回的协议版本，也没有实现 MCP SSE 响应解析、会话管理、资源或提示词能力。可以讲“实现了自托管工具发现与调用的 MCP HTTP 子集”，不能讲“完整兼容所有 MCP 客户端与版本”。当前已有的是本应用客户端与服务端的集成证据，独立实现的互操作测试需要补充。

凭证由 `aihub.rag.agent.mcp-api-key` 单独配置，客户端不会自动拿模型网关密钥访问任意 MCP URL。RAG 入站拦截器保护 `/v1/**` 和 `/mcp`；这属于服务访问控制，尚不是多租户资源授权。工具描述、检索内容与结果都可能是不可信文本；注册检查能约束可执行工具名称，不能防住全部 Prompt Injection。

Agent 的 `stream=true` 也有明确范围：模型每轮依然是 `stream=false`。listener 在工具**执行结束后**触发，Controller 连续发送 `tool_call` 和 `tool_result` 两个事件，二者携带同一个完成记录；最终发送整段 `answer` 和 `[DONE]`。它提供执行事件流，尚未做到调用开始即时事件，也不是最终答案的逐 Token 流。`TraceStep` 展示工具名、参数 JSON、结果摘要和耗时，不是模型内部推理链。

### 4.8 测试证据：真正断言了什么

| 测试文件与方法 | 证明范围 |
|---|---|
| [`AgentServiceTest.kbSearchUsesMcpAndFeedsItsResultBackWithMatchingCallId`](../../aihub-rag/src/test/java/com/aihub/rag/agent/AgentServiceTest.java#L44) | 确认调用 MCP，并检查下一轮模型请求实际携带匹配 ID 的工具结果。 |
| `toolFailureBecomesAResultForModelSelfCorrection` | 人工指定模型响应下，工具失败被回填，执行器能进入下一次模型调用；不证明真实模型能自主修复。 |
| `roundLimitSavesFinalAnswerAndDoesNotPersistTheOneOffStopInstruction` | 最后请求移除 tools，答案入记忆，临时收尾指令不残留。 |
| `inventedToolsCannotReachMcp` | 未注册名称不会被发送给 MCP。 |
| [`ConversationStoreTest` 历史测试](https://github.com/peiniquliulang123/AIHub/blob/6bb7f7c/aihub-rag/src/test/java/com/aihub/rag/agent/ConversationStoreTest.java) 的三个用例 | 完整轮次裁剪、超长旧轮整体淘汰、会话不可换知识库。 |
| [`AgentHttpIntegrationTest.fullAgentPathCallsMcpAndBuiltinsKeepsMemoryAndStreamsEvents`](../../aihub-rag/src/test/java/com/aihub/rag/agent/AgentHttpIntegrationTest.java#L151) | 本地模型协议桩下，实际 HTTP 入库、MCP 调用、内置工具、追问和 SSE 契约可协同工作。 |
| `mcpRequiresAuthenticationAndProtocolErrorsStayJsonRpc` 与 [`McpServerControllerTest`](../../aihub-rag/src/test/java/com/aihub/rag/agent/McpServerControllerTest.java) | 入站凭证检查与 JSON-RPC 错误的 ID、错误码、通知响应契约。 |

### 4.9 追问链 A：你做的是 Agent，还是普通聊天封装？

**第一层：面试官——具体哪段代码体现 Agent？**

参考回答：

> 是 `AgentService.chat` 的工具执行循环。模型每轮可以决定给出答案，或者返回工具名称和参数；执行器执行后，把观察结果交回下一轮。实际下一步由模型结合结果选择，代码负责注册检查、消息关联和结束边界。一次带固定检索上下文的生成请求更接近 RAG 问答，这两个入口在项目里有区分。

**第二层：面试官——为什么又有工作流引擎，两者是否重复？**

> 工作流的依赖与分支来自用户提交的 DSL，调度器按已声明规则推进；Agent 的工具序列由模型在运行时选择。我没有让两个引擎同时控制同一个请求。当前 Agent 不靠 DAG 执行；将来若让它调用一个工作流，也应该把整个工作流封装为一个边界清楚的工具，由各自执行器拥有内部状态。

**第三层：面试官——为什么自写，而不用现成框架？**

> 个人项目的目标之一是把协议、记忆与异常路径理解清楚，所以先实现了小而明确的循环。代价是参数验证、取消、预算、持久化和协议兼容性需要自己承担。实际交付时我会比较框架或官方 SDK 的能力，保留我的任务评测，再决定替换；不会把自写本身当作效果更好的证据。

### 4.10 追问链 B：消息窗口为什么不能直接截最后 N 条？

**第一层：面试官——能举一个协议错误的例子吗？**

> 假设 assistant 同时请求 c1、c2，随后有两条 tool 结果。截断位置恰好落在 assistant 之后，就会留下找不到原调用的结果。把结果改成 user 文本虽然能拼进提示词，却丢了结构语义。我从 user 边界裁剪，让一个请求中的调用和观察一起保留或淘汰。

**第二层：面试官——窗口 14 条能控制上下文开销吗？**

> 只能粗略控制历史消息数量，而且还是软限制。一个完整轮次可能超过这个数，单条工具结果也可能很长。当前实现优先保留协议完整性，没有 tokenizer 和硬预算。若要限制成本，我会先给工具结果设置内容预算，再按完整轮次做 Token 预算裁剪；摘要也是后续方案，需要验证事实和引用是否丢失。

**第三层：面试官——不裁断长轮次，会不会越过模型窗口？**

> 会有这个风险。当前循环中途不压缩，而每轮上下文会增加，因此不能承诺不会超窗。可以增加总上下文检查，超限时受控结束或对已完成工具结果生成有来源的摘要。但不能随意删掉半组工具消息，也不能只增加最大轮次。这个问题应通过长结果、长轮次的真实模型评测验证。

### 4.11 追问链 C：工具失败后为什么交给模型处理？

**第一层：面试官——为什么不直接重试三次？**

> 不同失败语义不同。网络抖动可以适合执行器做有限重试，参数错误需要调整参数，资源不存在可能需要追问用户。当前把工具错误回填，让模型看到失败事实，但没有给工具实现统一自动重试。模型可能重试或解释失败，真实效果需要评测；不能认为回填以后一定会自纠错。

**第二层：面试官——会不会反复调用一个失败工具？**

> 会，所以当前有轮次上限，耗尽后进行一次无工具收尾。它限制的是模型决策轮数，不是总工具次数、总耗时或费用。要进一步控制，可加入同参数重复调用检测、总截止时间和预算，但这些都还没有实现。直接把轮数限制描述成成本预算是不准确的。

**第三层：面试官——收尾模型也失败怎么办？**

> 现在会向上抛异常；已执行工具的中间过程没有持久化检查点。当前机制只能保证代码不再提供工具定义，不能保证模型服务成功或答案有用。更完整的执行接口应返回明确失败状态和已完成轨迹，并区分“未完成”与“成功但内容为空”。这是后续需要完善的结果契约。

### 4.12 追问链 D：怎样证明你真的接入了 MCP？

**第一层：面试官——`kb_search` 是不是直接调用本地方法？**

> Agent 侧把缺省知识库 ID 补齐后调用 `McpClient.callTool`，经 HTTP 发送 `tools/call`，服务端再调用 RAG 检索。集成测试监测了服务端收到的 JSON-RPC 请求，确认这条边界确实经过 HTTP。客户端还执行初始化、通知和工具发现，再把 inputSchema 映射成模型的 function parameters。

**第二层：面试官——协议兼容性验证到什么程度？**

> 目前是自写客户端与自托管服务端之间的工具子集，使用 JSON POST 和固定声明版本。没有全面的外部互操作证据，也不解析 MCP SSE 响应。下一步需要选独立客户端或官方 SDK 做兼容验证，不能仅凭两端自测就声称完整协议支持。

**第三层：面试官——外部 MCP 地址会收到你的模型 Key 吗？**

> 不会自动收到。MCP 客户端只使用为该端点单独配置的 mcp-api-key；网关 Key 留在网关调用链路。两者在本地部署可以由用户配置成相同值，但代码不能默认把某个入站或模型凭证转发给任意外部地址。外部工具本身的授权范围还需要其服务端保证。

### 4.13 追问链 E：线程安全、会话隔离和参数验证

**第一层：面试官——用了 ConcurrentHashMap，同一个会话能并发聊天吗？**

> Map 的单次读写安全，不代表 load、执行、save 整条流程原子。两个请求同时读取同一历史，各自产生结果，最后保存的请求可能覆盖前一个。因此当前应视为同会话顺序使用。若支持并发，应给单会话设置串行执行或基于版本检测写入冲突，同时定义用户消息顺序。

**第二层：面试官——跨知识库检查等于多租户安全吗？**

> 不等于。当前绑定能阻止某个已存在会话切到其他知识库，也限制两个已知工具访问当前知识库；但没有用户身份与知识库所有权的完整授权模型。独立 MCP 端点接受合法凭证后按 kbId 检索，也不能靠 Agent 的提示词代替资源授权。多用户使用时需要在工具服务端补身份与资源检查。

**第三层：面试官——模型遵循 Schema 就足够了吗？**

> Schema 帮助模型生成参数，不应被当成服务端验证。当前执行器只做 JSON 解析、注册工具检查和特定工具业务校验，没有统一完整 Schema 校验，也没有每个外部工具的资源级策略。对写操作还需要可信确认、业务校验和幂等保护，不能由模型自己声明已确认。

### 4.14 追问链 F：流式、可观测性与真实质量

**第一层：面试官——SSE 是否让 Agent 答案逐 Token 输出？**

> 现在没有。Agent 的模型请求都是阻塞式，工具完成后发送轨迹事件，最后整段答案返回。当前 `tool_call` 名称也可能让人误会：它与 tool_result 都在工具完成后连续发送。真正的开始事件、逐 Token 最终回答和请求取消，需要分别改执行器通知时点和模型客户端。

**第二层：面试官——浏览器断开，后台会停止吗？**

> 不能这样承诺。事件发送失败可能中断当前路径，但当前没有统一 cancellation token，也没有把连接关闭与每个上游请求、工具任务的取消绑定。SSE 线程池是八个平台线程，队列也不是有界准入设计，所以目前不把它写成已经验证的高并发运行时。

**第三层：面试官——测试通过是否说明 Agent 好用？**

> 说明被覆盖的协议和执行机制符合断言，不能说明真实模型的工具选择和最终回答质量。离线桩把模型行为固定下来，便于验证 ID、参数和状态；真实评测则要给任务、允许的工具与明确成功条件，重复运行并观察轨迹及最终结果，统计任务成功率、工具参数正确率、耗时和调用用量。两类验证缺一不可。


<a id="workflow"></a>
## 5. 并发调度与超时隔离：后端版第 1 条

### 5.1 STAR 与可以证明的结果

| 部分 | 具体内容 |
|---|---|
| S：场景 | 一次工作流包含并行节点、条件分支和汇聚；多个工作流又会同时运行。协调逻辑需要等待节点完成，节点还可能超时或失败。 |
| T：任务 | 保证就绪节点能够推进，条件分支不会误跑；超时后不接受迟到输出，失败恢复时复用已经成功的节点。 |
| A：行动 | 协调任务与节点任务分池；按入边状态寻找就绪前沿；节点返回计算结果，由协调线程提交输出、状态和事件；按提交时间设置截止时间，并检查真实完成时间；恢复保留成功节点。 |
| R：结果 | 并发运行、分支汇聚、超时任务忽略中断、失败恢复与 HTTP 事件重放的回归用例通过。证据支持这些机制，尚无生产吞吐或跨重启恢复结论。 |

源码入口：[WorkflowEngine](../../aihub-rag/src/main/java/com/aihub/rag/workflow/WorkflowEngine.java)、[DslParser](../../aihub-rag/src/main/java/com/aihub/rag/workflow/DslParser.java)、[WorkflowController](../../aihub-rag/src/main/java/com/aihub/rag/api/WorkflowController.java)。

### 5.2 约两分钟逐字稿

> 工作流模块中，我重点处理了调度能否推进，以及失败后状态是否正确的问题。
>
> 先说调度。如果让协调任务和节点任务共用一个固定线程池，协调任务占满线程后再等待节点任务，就会发生线程饥饿：节点虽然进了队列，却没有线程执行。因此我把协调线程和工作线程分开。每轮先找出依赖已经解决的节点，形成一个就绪前沿，再并发提交这一批节点。
>
> 条件分支也有一个细节：没有选中的出边应该失活，但不能直接把目标节点标成跳过，因为这个节点可能还有另一条活跃入边。我在边上计算状态，汇聚节点等所有入边解决、并且至少一条成功后再执行。
>
> 对超时，我没有把 Future.cancel 当成任务已经停止。节点只返回计算结果，输出和节点状态由协调线程提交；同时记录每次尝试的截止时间与真实完成时间，超时的输出不再提交。这样即便任务忽略中断，迟到返回值也不会覆盖引擎的节点结果。
>
> 恢复时保留成功节点，其他节点重新等待调度，已经成功的条件节点也保留选择结果。当前恢复依赖进程内存，外部副作用仍需要业务幂等。我用并发饥饿、迟到输出、分支恢复和 HTTP 集成用例验证了这些语义。

### 5.3 从提交到结束：真实调用路径

1. `POST /v1/workflow/run` 接收 `dsl + inputs`；`WorkflowController.run` 先调用 `DslParser.parse`，`WorkflowEngine.start` 再校验一次。当前存在重复校验，但引擎直接被调用时仍有自己的入口保护。
2. `start` 创建 `WorkflowRun`，复制输入并初始化各节点状态为 `PENDING`；把输入 query 放入内部上下文，记录 `run_started`，提交给协调线程池，HTTP 返回 `202 + runId`。
3. `execute` 构建入边表和节点索引；先传播 `SKIPPED`，再扫描 `PENDING` 节点，生成就绪前沿。
4. `submit` 增加节点尝试次数、记录 `RUNNING` 与 `node_started`，设置 deadline，提交节点计算到 worker 池。
5. 协调线程按前沿提交顺序调用 `complete`，处理成功、失败、超时和重试。当前是**批次屏障调度**：本轮前沿全部处理完，才寻找下一轮前沿。
6. 如果存在最终失败节点，本次 run 结束为 `FAILED`；全部节点为 `SUCCEEDED` 或 `SKIPPED` 时结束为 `SUCCEEDED`。
7. `GET /runs/{id}` 返回公开快照；`GET /runs/{id}/events` 从内存事件记录中重放执行事件。

#### DSL 为什么要先做静态校验

`DslParser.parse/validate` 检查节点 ID、已注册类型、唯一 start、边引用、重复边、可达性、重试范围、条件节点出边及变量的祖先关系，并用 Kahn 算法判环。Kahn 的核心是不断移除入度为零的节点，最后仍有节点未被处理，说明存在环或被环阻塞的部分。返回的“涉及节点”不应理解为精确枚举了环上的全部且仅有节点。

Kahn 部分是 `O(V + E)`；整个校验器还有逐节点祖先遍历，不能把整个 `validate` 都宣称为线性复杂度。静态校验也无法证明运行时一定有值，例如某个合法祖先被条件跳过后没有输出。

`NodeExecutor` 是项目内的扩展接口，Spring 注入 `List<NodeExecutor>`，引擎按 `type` 建立映射。它属于接口加策略注册形式的 SPI，当前没有使用 JDK `ServiceLoader`。`condition` 由引擎特别处理；`fail` 执行器只在 `test` profile 注册。

变量解析支持 `{{nodeId}}` 和 `{{nodeId.output}}`。`{{nodeId.field}}` 只有上下文对象本身为 Map 才读取字段，**不会自动把 JSON 字符串反序列化成对象**；普通节点输出目前是字符串。缺值会替换为空串，这有利于演示分支汇聚，也可能掩盖必要字段缺失。

### 5.4 核心实现与设计理由

#### A. 分池解决的是资源依赖，不是简单增加线程数

`WorkflowEngine` 当前有两个 `newFixedThreadPool(4)`：一个运行协调逻辑，一个计算节点。

假设同池只有四个线程，四个 run 都在协调代码里调用 `Future.get`。它们的子任务排在同一个池的队列中，四个线程都在等子任务，子任务又在等线程，就形成了饥饿死锁。拆池消除这条等待环，但不会消除模型供应商、网络连接或数据库等下游资源瓶颈。

固定池默认使用无界等待队列；当前没有全局准入、队列容量及拒绝策略，所以这项改造不能被写成“已经支持海量并发”。

#### B. 就绪条件为什么同时判断 resolved 和 active

以下为 [WorkflowEngine.execute](../../aihub-rag/src/main/java/com/aihub/rag/workflow/WorkflowEngine.java#L122) 源码节选：

```java
boolean resolved = sources.stream().allMatch(s -> {
    NodeRunStatus status = edgeStatus(run, byId.get(s), node.id());
    return status == NodeRunStatus.SUCCEEDED || status == NodeRunStatus.SKIPPED;
});
boolean active = sources.isEmpty() || sources.stream().anyMatch(s ->
        edgeStatus(run, byId.get(s), node.id()) == NodeRunStatus.SUCCEEDED);
if (resolved && active) {
    frontier.add(node);
}
```

`resolved` 表示所有入边都已经确定；`active` 表示至少有一条有效路径触发当前节点。全部入边被跳过时，节点也应被跳过，不能当成成功路径继续运行。

例如 `condition → A / B → join`：A 被选中并成功，B 被跳过，join 仍可执行。`edgeStatus` 让未选中的条件出边显示为 `SKIPPED`；`propagateSkips` 反复传播全部入边失活的节点，直到没有变化。如果 B 另有 `start → B` 的成功入边，B 仍然可以运行，不能只因条件没有选择 B 就把整个 B 跳过。

这一规则不要求所有前驱都成功，所以不能简单用“前驱成功数量等于入度”替代；但任何前驱失败也不会被当作正常解决状态。当前流程会在本轮处理完后因失败结束。

#### C. 超时同时看等待时限和真实完成时间

以下为 [WorkflowEngine.submit](../../aihub-rag/src/main/java/com/aihub/rag/workflow/WorkflowEngine.java#L169) 与 `complete` 的源码节选：

```java
long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(node.timeoutMs());
Future<Computation> future = workers.submit(() -> {
    String output = "condition".equals(node.type()) ? evalCondition(node, run.context())
            : executorsByType.get(node.type()).execute(node, run.context());
    return new Computation(output, System.nanoTime());
});
```

```java
Computation result = attempt.future().get(
        Math.max(1, attempt.deadline() - System.nanoTime()), TimeUnit.NANOSECONDS);
if (result.completedAt() > attempt.deadline()) {
    throw new TimeoutException();
}
```

deadline 在提交 worker 前建立，因此包含 worker 队列等待和节点执行时间；不包含 run 在协调队列中、尚未进入节点 `submit` 前的等待。当前没有统一的 run 总截止时间。

为什么 `get` 之外还检查 `completedAt`？假设先等待 A，B 已完成，随后 `get(B)` 会立即返回；但 B 可能早已超过自己的期限。用真实完成时间比较，才能判断 B 是否按时完成。`System.nanoTime` 用于 JVM 内相对时间测量，`Instant` 用于人可读事件记录；当前 nanoTime deadline 不能作为跨进程持久化恢复的时间戳。

成功时由协调线程依次写 `output → context → SUCCEEDED → node_finished`。超时则 `cancel(true)` 并标记失败；即使旧计算最终返回，协调线程也不会再从旧 Future 提交结果。测试特意构造忽略中断的节点验证这一点。

**隔离边界需要说准确：** `NodeExecutor.execute` 实际接收可变 `context`，测试 fail 节点还会写内部标记。因此集中提交保护的是引擎管理的输出与状态；它并未强制禁止插件直接写上下文，也不能撤销已发出的 HTTP 请求或数据库写入。若后续开放不受控插件，需要收窄执行器输入、约束可写状态；有副作用的节点需要在业务边界实现幂等。

#### D. 失败恢复与可见性

[WorkflowEngine.resume](../../aihub-rag/src/main/java/com/aihub/rag/workflow/WorkflowEngine.java#L73) 在 `synchronized(run)` 中拒绝正在运行的记录；已成功的 run 原样返回；其他情况下只保留 `SUCCEEDED` 节点，把其余节点重置为 `PENDING`，清除对应输出和错误，再次调度。成功的 condition 输出保存了选择的目标，因此恢复后可以重新计算哪些边应失活。

`attempt` 记录累计尝试次数；`max_attempts` 约束一次节点处理中的尝试次数，人工发起 resume 后还可能继续尝试。不能把它解释成整个 run 生命周期不可突破的调用总预算。

`finish` 先写结束时间、错误和终态事件，最后写 volatile `status`。`WorkflowRun.snapshot` 先读 status，再读节点快照，使读到终态的调用者能看到此前发布的最终结果。运行中的多个字段并不是同一事务的原子快照；`ConcurrentHashMap` 与 volatile 也不提供整张图的一致性事务。

#### E. SSE 重放的具体语义

[WorkflowRun.event/eventsAfter](../../aihub-rag/src/main/java/com/aihub/rag/workflow/WorkflowRun.java#L67) 用同步方法访问内存事件列表，sequence 从 1 递增。控制器选择 `max(after, Last-Event-ID)`，只返回 sequence 更大的事件，每条 SSE 附带 id 与事件名。run 进入终态并发完剩余事件后发送 `[DONE]`。

当前事件推送采用四个线程轮询，间隔 50ms，连接超时 300000ms；事件列表、运行记录与游标都没有外部持久化。重连可在同一服务进程里续读，但重启后记录消失；也没有消费端业务副作用的 exactly-once 保证。大量运行与订阅还会受到队列、内存记录未淘汰等因素影响。

### 5.5 对应测试与证明范围

机制测试见 [WorkflowEngineTest](../../aihub-rag/src/test/java/com/aihub/rag/workflow/WorkflowEngineTest.java)，接口测试见 [WorkflowHttpIntegrationTest](../../aihub-rag/src/test/java/com/aihub/rag/workflow/WorkflowHttpIntegrationTest.java)。

| 测试名 | 证明的行为 |
|---|---|
| `manyConcurrentRunsCannotStarveNodeWorkers` | 12 个简单 run 的并发回归能够完成；不能据此报告生产 QPS。 |
| `parallelDiamondJoinsBothBranches` | 菱形依赖的汇聚等待两个分支。 |
| `activeIncomingEdgeCanStillReachSharedBranchTarget` | 一个条件出边失活，不会误伤还有其他成功入边的目标。 |
| `timedOutAttemptCannotCommitLateOutput` | 节点忽略中断后返回，节点输出和对应上下文结果仍不被回填。 |
| `completedSiblingStillFailsWhenItFinishedAfterItsOwnDeadline` | 晚等待的 Future 即使已完成，超过自身期限也被判为失败。 |
| `resumePreservesConditionDecisionAndSkipsUnchosenDescendants` | 恢复保留条件选择，未选路径不误跑。 |
| `retrievalLlmConditionJoinAndEventReplayCrossHttpBoundary` | HTTP 入库、检索、LLM 节点、条件汇聚与事件重放可衔接；模型为本地协议桩。 |
| `failedRunResumesThroughHttpWithoutRepeatingSuccessfulNodes` | HTTP 恢复保留成功节点的执行次数。 |

#### 已有量化对照：为什么只在低并发下写延迟收益

本机 M2 / JDK 17 下，用同一引擎执行 4 个各等待 25ms 的独立节点，比较串行链与并行扇出汇聚。每个配置测量 48 次、预热 12 次，交替运行 3 轮。

| 并发 run | 串行 P95（ms） | 并行 P95（ms） | 测量正确数（两组合计） |
|---:|---:|---:|---:|
| 1 | 120.53 | 33.62 | 288 / 288 |
| 4 | 117.13 | 142.90 | 288 / 288 |
| 12 | 350.26 | 363.16 | 288 / 288 |

并发 1 时 P95 下降 72.1%；并发 4、12 时 worker 资源趋于饱和，吞吐接近，尾延迟未改善。三轮合计 864 个测量 run 均通过终态和输出校验，预热排除。不能将低并发的关键路径缩短写成线程池历史修复提升、真实模型提速或全负载收益。

**面试官：为什么并发更高反而不快？**

> 单 run 的四个独立等待能并行，所以低负载时关键路径缩短；但引擎只有四个 worker，多个 run 共享后，可并行资源没有增加，工作量仍然存在。图形调度、批次屏障和等待顺序还影响尾延迟。实验说明了收益条件和饱和边界，我不会只挑并发 1 的结果推导整体容量。

源码与全部样本见 [量化实验](../evaluation/README.md)。两组使用同一实现，改变的是依赖图，不是回退生产线程池实现做历史对照。

### 5.6 模拟面试：逐层追问与参考回答

#### 追问链一：为什么需要自己的编排引擎

**第一层：你为什么没有直接把检索和模型调用写在一个方法里？**

> 单一路径直接调用最简单，我的普通 RAG 服务也是清楚的顺序流程。引擎模块研究的是另一类需求：流程由 DSL 描述，存在并行、条件与失败恢复。如果每种组合都写成独立业务方法，执行状态、重试和观察逻辑会重复。因此我抽出了节点执行器接口与一个调度入口。它的价值需要由这类流程需求支撑，只有固定两步时不必使用引擎。

**第二层：为什么不直接引入成熟工作流引擎？**

> 这个个人项目的目标之一是把调度和失败语义实现清楚，因此当前采用范围有限的内存引擎。它不承担成熟系统的持久化调度、多实例接管和运维能力。如果业务已经要求长时间运行、跨重启恢复或复杂人工审批，我会优先比较成熟引擎与自研维护成本。现在的实现可以作为参考实现，不能因为有 DSL 就宣称替代成熟产品。

**第三层：Agent 和工作流谁决定下一步？**

> 两者各有一条清楚的控制路径。工作流由预定义图和条件边决定下一步；Agent 则在工具白名单与轮次限制内由模型选择工具。当前没有让两套调度器共同控制同一次执行。若以后把 Agent 作为工作流节点，图只负责这个节点的生命周期，节点内部工具决策由 Agent 负责，避免两个地方反复重解释同一任务状态。

#### 追问链二：线程饥饿与调度效率

**第一层：请画出同一个线程池为什么会卡住。**

> 假设池大小四，四个协调任务同时占住线程，每个任务又提交节点 Future 并阻塞等待。节点排在同一个池的队列，没有空闲线程执行；协调任务则等这些节点结束才释放线程。这是资源依赖形成的饥饿死锁，未必表现为两个 synchronized 锁互相持有。分开协调池和节点池后，等待的协调任务不会耗尽节点运行资源。

**第二层：把线程池扩大到一百个不就好了？**

> 扩容只是推迟触发条件，协调任务继续增长仍能占满线程。更可靠的改动是消除这条资源循环依赖。扩容还增加线程、上下文切换和下游并发压力。当前分池解决这个特定问题，但仍应对 run 提交和节点排队加容量控制，不能把无界队列当成过载处理。

**第三层：你这是完全异步、节点一完成就触发下游吗？**

> 当前不是。每轮提交一个就绪前沿，再按提交顺序处理这一批 Future，处理完后进入下一轮。它有批次屏障：快分支的下游可能等待同轮慢分支。这个实现容易解释和维护，适合当前小图。若测出关键路径延迟受此影响，可以用完成队列加依赖计数，在一个调度所有者内按完成事件推进；需要重新验证失败、超时和条件边语义。

#### 追问链三：超时与取消

**第一层：Future.get(timeout) 已经限制等待，为什么还记录 completedAt？**

> 因为当前按提交顺序等 Future。A 等得很久，B 虽然早已结束，但可能是在自己的 deadline 后结束。随后 get(B) 会立刻返回，单看等待是否超时会把它误判为成功。我用提交前的 deadline 和计算完成时的 completedAt 比较，判断该次尝试是否在自身期限内完成。

**第二层：cancel(true) 是否保证模型请求被终止？**

> 不保证。它发出中断请求，是否停止取决于执行器、HTTP 客户端和上游服务的行为。我保证的是旧 Future 的返回值不再由引擎提交。请求已经送到模型服务后，上游仍可能继续生成并产生费用；后续应配合 HTTP 请求超时、连接关闭与供应商支持的取消机制，不能把本地取消写成远端操作回滚。

**第三层：旧任务直接改共享 Map，集中提交还能保护吗？**

> 不能覆盖这种情况。当前 SPI 接受可变 context，集中提交约束的是引擎自己的 output/status 提交路径。现有正常节点主要读取上下文并返回字符串，但接口并没有强制只读。如果开放插件，我会给执行器只读输入快照，让它返回显式结果，再由引擎提交；外部副作用则必须由对应业务能力保证幂等。这个限制在当前文档中明确说明。

#### 追问链四：分支与汇聚

**第一层：为什么不要求所有前驱都成功才能运行 join？**

> 条件分支通常只走一条。没有选中的分支应当是 SKIPPED，而不是失败；如果要求所有前驱成功，join 会永远等不到未选分支。当前要求全部入边已解决，且至少一条成功。全部入边失活时，节点继续传播 SKIPPED；存在失败时，本次 run 会结束失败。

**第二层：为什么条件没选中 B，不能直接把 B 标记为 SKIPPED？**

> 因为 B 可能还有其他活跃来源。比如 condition 不选 B，但 start 还有一条边直达 B。未选中的是某条出边，而不是 B 的全部触发资格。我在 edgeStatus 中虚拟计算条件出边状态，再根据 B 的所有入边决定它是否运行。对应的共享目标测试覆盖了这个情况。

**第三层：变量来自祖先，通过校验后一定有值吗？**

> 祖先校验只保证引用没有越过依赖方向，不保证该祖先在本次条件路径里一定执行。被跳过的节点可能没有输出，VariableResolver 当前会替换为空串。如果某字段是业务必填，执行器需要显式验证并报错；更严格的 DSL 还可以区分可选引用与必填引用，避免把“缺数据”悄悄变成空字符串。

#### 追问链五：重试、恢复与幂等

**第一层：恢复为什么不整条重跑？**

> 已成功的节点结果仍在同一个 WorkflowRun 中，整条重跑会浪费模型调用，也可能重复业务效果。因此恢复保留 SUCCEEDED，清除其他节点输出并重置 PENDING。成功 condition 的选择结果保留，未选路径会再次被判断为失活。当前的复用前提是同一个进程、同一份 DSL 和输入，没有运行中切换定义。

**第二层：这是不是 exactly-once？**

> 不是。节点可能已经在外部完成操作，但本地尚未记成功就发生故障，重试会再次执行。纯计算、只读查询比较容易接受；创建工单、扣库存等写操作必须由业务工具使用稳定请求身份、唯一约束或事务保证幂等。工作流引擎可以传递执行身份，但它不应代替业务系统决定重复写入的语义。

**第三层：进程重启后怎么恢复？**

> 当前不能，run、context、节点输出和事件都在内存。要跨重启恢复，需要持久化 DSL 版本、输入、节点状态和可复用输出，并设计状态提交与任务认领机制。多实例还需要防止同一 run 被重复接管。它是后续设计，不能只把 ConcurrentHashMap 换成数据库就说完成了分布式恢复。

#### 追问链六：SSE 与一致性

**第一层：SSE 断开后会丢运行事件吗？**

> 在服务进程还存活且 run 记录未丢失的条件下，可以根据 Last-Event-ID 重读。事件先记录在内存列表，再由订阅连接发送；每条带递增 sequence。客户端提交已处理的游标，服务端只发更大的事件。它保证本次进程内有可重读记录，不等于端到端无重复或跨重启可靠消息。

**第二层：为什么 finish 最后才写 volatile status？**

> 我希望查询者看到终态时，节点输出、错误和终态事件已经写好。因此先完成这些写入，最后发布 status；snapshot 先读 status，再读取节点数据，利用 volatile 的发布关系。运行中快照仍可能跨越几个更新瞬间，不能解释成数据库事务快照。若需要精确一致的中间态，要增加版本化快照或在同一同步边界内构造结果。

**第三层：ConcurrentHashMap 已经线程安全，为什么还要 synchronized？**

> ConcurrentHashMap 保护单个容器操作，不会自动保护“检查运行状态—重置节点—重新提交”这样的组合操作，也不会保护 ArrayList 事件记录。resume 用 synchronized(run) 防止两个恢复请求同时越过状态检查；事件写入和读取用同步方法保护列表。锁、volatile 和容器各自解决不同边界的问题。

#### 追问链七：测试证据与下一步

**第一层：你怎么证明不是刚好没有复现死锁？**

> 我构造多个同时提交的短流程，让并发 run 数超过协调线程数，并在限定时间内检查全部终态和输出；同时代码结构上确认节点运行资源与等待它的协调资源分离。测试支持这个具体等待模式被覆盖，不能证明所有插件、下游依赖或更大规模都无死锁。若引入新的嵌套提交，还要重新分析资源依赖图。

**第二层：你最有代表性的超时测试是什么？**

> 一个执行器明确忽略中断，超时以后仍继续计算并返回。我等待它实际返回，再检查节点输出为空、上下文没有该节点结果、run 保持失败。这样排除了“线程刚好响应中断，所以没迟到”的简单情况。另一个测试让后等待的同批节点在自己期限后完成，验证 completedAt 的检查确实必要。

**第三层：如果流量上来，最先改什么？**

> 我先测协调等待、worker 排队、节点耗时和下游容量，决定瓶颈。已有的明显边界是固定池无界队列、run 与事件没有淘汰、SSE 轮询线程有限，以及批次屏障增加关键路径等待。先做有界准入和观测，再根据结果选择即时调度、持久化 worker 或成熟引擎。当前没有数据支持直接拆成复杂分布式调度系统。


<a id="retrieval"></a>
## 6. 检索评测可信性：Agent 版第 4 条

### 6.1 这一点在证明什么

这条简历的核心是：既实现混合检索，也处理“实验结果到底在评价哪条执行路径”的问题。检索排得好、回答有依据、评测可信是三个相关但不同的目标。当前已经具备检索和评测机制，真实模型质量及收益仍待补齐。

| STAR | 可以使用的事实 |
|---|---|
| S：场景 | 同一知识库同时有专有名词匹配和自然语言查询；检索后可能发生精排失败回退，回答引用数量与评测排名窗口也不同。 |
| T：任务 | 打通混合检索，同时让排序指标、生成答案和实际精排状态能够对应起来。 |
| A：行动 | 实现双路召回与 RRF；将 `sources`、`rankedChunkIds`、`rerankApplied` 分开返回；同一问题跨模式复用查询向量；生成答案复用已经评分的检索结果，评测绕过答案缓存。 |
| R：结果 | 回归测试验证第十名仍进入评测、引用仍受独立上限控制、精排回退可被报告识别、BM25_ONLY 不调用向量服务。没有据此报告真实正确率提升。 |

### 6.2 约两分钟逐字稿

> 我在 RAG 部分重点处理的是检索结果与评测结果的一致性。检索链路由向量召回、Lucene BM25、RRF 融合和可选精排组成。BM25 帮助匹配专有名词，向量帮助处理自然语言表达，RRF 用排名融合，避免直接相加不同量纲的分数。
>
> 做评测时，有几个很容易被忽略的问题。第一个是回答只需要少量引用，但 MRR@10 要看到前十名。如果在生成引用之前就把排序截断，指标就会错误地把第六到第十名当作没有召回。因此我把返回给回答模型的 sources 和评测用 rankedChunkIds 分开。
>
> 第二个是 FULL 模式配置了精排，不代表这一次实际执行成功。精排失败会回退到 RRF，所以检索结果显式返回 rerankApplied，报告累计实际生效次数。否则可能拿一条已经降级的链路解释成精排收益。
>
> 第三个是答案与检索评分必须同源。评测先拿到 RetrievalOutput，再直接用这个结果生成答案，避免重新检索一次，也绕过问答缓存。同一问题跨模式只计算一次查询向量，减少调用和变量差异。
>
> 当前离线测试证明这些执行和统计口径成立。真实模型实验还需要固定语料、人工核对的 QA 和原始报告。我不会用协议桩中的正确率声称系统的真实效果，也不会预设 FULL 一定比单路好。

### 6.3 从文档入库到答案的真实调用链

入库入口交给 `IngestionService` 的两个工作线程异步处理：`UPLOADED → PARSING → CHUNKING → EMBEDDING → INDEXING → READY`，任一步异常记为 `FAILED` 并保留错误。文件使用 Tika 解析，纯文本走相同的后续链路。`Chunker` 识别 Markdown 标题路径，按字符长度切片，默认目标长度 600、重叠配置 60；它不是 token 级切分器，也没有完整父子块回填。重叠仅在同一段文本被滑动窗口分割时产生，不能笼统声称任意相邻片段都有 60 字重叠。

向量客户端按默认 10 条分批请求，按返回的 `index` 恢复输入顺序；对 429/5xx 有有限重试。它直接请求 DashScope，和对话生成经过网关的路线不同。完成切片后，程序依次写元数据、向量、Lucene 索引，最后标记 READY。这里**没有跨三类存储的事务或原子发布**，不能把“按 docId 替换”解释为整个入库过程强一致。

问答链路如下，`prepare` 的缓存分支见下一章：

```text
RagChatService.answer(kbId, question)
  → prepare：精确缓存 / 计算向量 / 语义缓存
  → retrieve(kbId, question, FULL, precomputedVector)
      → InMemoryVectorStore.search：余弦全量扫描
      → KeywordSearcher.search：SmartCN 分词 + OR 查询 + Lucene BM25
      → RrfMerger.merge：按名次融合
      → RerankClient.rerank：成功采用精排，失败保留融合排序
      → RetrievalOutput(sources, rankedChunkIds, rerankApplied)
  → answer(question, retrieval)
      → 带编号资料的 system 消息 + 用户问题
      → GatewayChatClient → 模型网关 → 对话模型
  → remember：版本未变化时尝试缓存
```

源码入口：[RagChatService.retrieve](../../aihub-rag/src/main/java/com/aihub/rag/chat/RagChatService.java#L161)、[IngestionService.ingest](../../aihub-rag/src/main/java/com/aihub/rag/ingest/IngestionService.java#L79)、[Chunker](../../aihub-rag/src/main/java/com/aihub/rag/ingest/Chunker.java)、[EmbeddingClient](../../aihub-rag/src/main/java/com/aihub/rag/embed/EmbeddingClient.java)、[KeywordSearcher](../../aihub-rag/src/main/java/com/aihub/rag/search/KeywordSearcher.java)。

### 6.4 算法、返回结构与评测口径

向量检索当前使用余弦相似度：

```text
cos(q, d) = dot(q, d) / (norm(q) × norm(d))
```

`InMemoryVectorStore` 对当前知识库所有向量扫描，再全量排序。N 个向量、D 维时，计算约为 O(ND)，排序 O(N log N)，额外构建候选列表约 O(N)。它没有 HNSW 或其他 ANN 索引，不能把源码注释里的“毫秒级”当成已经测得的性能结论。

RRF 公式是：

```text
RRF(d) = Σ_i 1 / (k + rank_i(d)), k 默认为 60，排名从 1 开始
```

未进入某路候选的文档不贡献该路分数。两个榜单都命中的文档会累加贡献。`RrfMerger.Merged` 还保留 `vectorRank`、`keywordRank`，便于解释来源。RRF 减少了分数量纲问题，但丢弃了原始分数的间隔信息；k=60 是当前配置，未被本项目实验验证为最优。

下面为源码节选，体现两个返回窗口的分离：

```java
int rankingSize = Math.max(10, Math.max(rag.rerankTopN(), rag.finalTopN()));
// ... 执行融合与可选精排 ...
List<Source> sources = buildSources(finalRanking, mergedMap, rerankApplied);
List<String> rankedChunkIds = finalRanking.stream().map(ScoredId::id)
        .limit(Math.max(rag.finalTopN(), 10))
        .toList();
return new RetrievalOutput(sources, rankedChunkIds, rerankApplied);
```

默认 `finalTopN=4` 控制给模型的资料条数；至少十条的排名窗口服务 MRR@10。`Source` 中的文本目前截到前 200 个字符，并带文档名、标题路径和编号。编号映射提供了引用条件，**并未机械验证模型的每句话都受资料支持**。PDF 页码、完整父子上下文和引用忠实度评分尚未实现。MCP 的 `searchSnippets(topN)` 最终仍受 `sources` 条数约束，即请求 topN 大于 4 时，默认配置下也不会返回更多已构建来源。

评测的四种模式：

| 模式 | 向量 | BM25 | RRF | 精排 |
|---|---|---|---|---|
| FULL | 是 | 是 | 是 | 尝试，可能回退 |
| NO_RERANK | 是 | 是 | 是 | 否 |
| VECTOR_ONLY | 是 | 否 | 否 | 否 |
| BM25_ONLY | 否 | 是 | 否 | 否 |

`EvalMetrics.recallAtK` 当前是“前 k 位命中任一 golden 则为 1，否则为 0”，总体对问题求平均。单个 golden 时可理解为命中率；多个 golden 时，它**不是** `命中的相关文档数 / 全部相关文档数` 这种集合 Recall，更接近 any-hit@k。面试应主动交代命名与实现口径。[EvalMetrics](../../aihub-rag/src/main/java/com/aihub/rag/eval/EvalMetrics.java)

```text
Hit@5(q) = 1，若前 5 名至少出现一个 golden；否则为 0
RR@10(q) = 1 / r，r 为前 10 名首个 golden 的排名；未出现为 0
MRR@10 = 所有问题 RR@10 的平均值
```

例如 golden 排第二，Hit@5=1、RR@10=0.5；排第八，Hit@5=0、RR@10=0.125。如果只保留四条回答来源，第二个例子就会错误丢掉排名信息。

### 6.5 评测为什么和普通问答走不同入口

[EvalService.runEval](../../aihub-rag/src/main/java/com/aihub/rag/eval/EvalService.java#L161) 对一个问题先生成一次查询向量，再传给各模式；只有 BM25_ONLY 时完全不请求向量服务。当前有三个需要向量的模式，因此能避免其各自重复向量化，不能泛称四模式都必须调用 embedding。

核心路径的等价伪代码如下，省略异步存储与异常处理：

```java
for (EvalCase tc : dataset.cases()) {
    float[] query = needsVector(modes) ? embed(tc.question()) : null;
    for (Mode mode : modes) {
        RetrievalOutput out = retrieve(kbId, tc.question(), mode, query);
        accumulateHitAndMrr(out.rankedChunkIds(), tc.goldenChunkIds());
        accumulateRerankApplied(out.rerankApplied());
        if (judge && mode == FULL) {
            RagAnswer answer = answer(tc.question(), out); // 复用本次检索，不进缓存
            accumulateJudge(tc, answer);
        }
    }
}
```

注意 `answer(question, RetrievalOutput)` 与 `answer(kbId, question)` 是不同重载。后者包含缓存及再次检索，评测刻意调用前者。否则排名来自 A 次检索、答案来自 B 次检索或历史缓存，无法解释同一次实验。

只在 FULL 且 `judge=true` 时计算答案正确率，其余情况返回 `null` 表示未测，不是 0%。裁判必须返回含布尔字段 `correct` 的 JSON，非法格式使本次运行 FAILED，不能把格式失败算作“答案错误”，也不能扫描字符串中的 true 当评分成功。当前裁判仍是模型，且 QA、标准答案和裁判可能使用相同配置模型，存在相关性和自我偏好。

数据集从 READY 文档中至少 60 字的切片生成，每条保存来源 chunk/doc ID，默认归为 fact。实际有效用例数可能小于目标数。它容易偏向单片可回答、与原文措辞相近的问题，也不能穷尽等价来源。补齐真实评测时，应人工核对相关片段集合、增加无答案与跨片问题，将调参集与最终测试集分开，并固定语料和模型配置。当前评测在运行中没有冻结整个知识库快照，入库并发发生时也可能影响可比性。

#### 已有真实小样本的观察

[PROGRESS.md 的 Windows 主机复验记录](../PROGRESS.md)记载：3 份文档、12 个切片、10 条问题，四模式 Recall@5 均为 1.0、MRR@10 均为 0.95；FULL 精排生效 10/10、答案裁判分数 1.0。它说明真实链路跑通，但这批问题没有区分四种检索方案。本次文档更新没有重新调用模型，也没有独立复核原始 logs；不能把这组结果扩写成精排收益、泛化正确率或 Agent 任务成功率。

### 6.6 测试证据对照

| 测试位置与方法 | 验证内容 | 不能推出的结论 |
|---|---|---|
| `RagRetrievalTest.fullReranksBeyondFifthWhileKeepingFourSources` | 12 条候选参与精排、排名保留到第十名，sources 保持四条 | 真实精排优于融合 |
| `failedRerankKeepsTenRrfRanksAndReportsFallback` | 回退时保留融合排名，生效标记为 false | 精排故障下效果不下降 |
| `bm25OnlyUsesNoVectorInfrastructure` | 单路 BM25 不触碰 embedding、向量和精排 | BM25 对所有领域都有足够召回 |
| `EvalServiceTest.judgeReusesScoredRetrievalAndCountsActualReranking` | 回答使用同一个 RetrievalOutput，统计实际生效 | 真实模型答案正确率为 100% |
| `disabledJudgeIsUnmeasuredAndModesAreDeduplicated` | 未测为 null，模式去重，每问题只向量化一次 | 实际 API 账单降低固定比例 |
| `invalidJudgeOutputFailsInsteadOfInventingAccuracy` | 裁判格式非法时报告失败 | 裁判本身无偏差 |
| `EvalHttpIntegrationTest.sampleCorpusGeneratesDatasetAndFourModeReportOverHttp` | 实际入库、索引与 HTTP 评测契约连通，模型端点为本地桩 | 小样例或桩分数代表真实质量 |

测试文件：[RagRetrievalTest](../../aihub-rag/src/test/java/com/aihub/rag/chat/RagRetrievalTest.java)、[EvalServiceTest](../../aihub-rag/src/test/java/com/aihub/rag/eval/EvalServiceTest.java)、[EvalHttpIntegrationTest](../../aihub-rag/src/test/java/com/aihub/rag/eval/EvalHttpIntegrationTest.java)。

### 6.7 面试官逐层追问与参考回答

**追问链一：为什么双路召回，为什么用 RRF？**

**第一层：向量检索已经理解语义了，为什么保留 BM25？**

> 我把它们看作两个召回信号。语义相近的表达适合向量，但产品型号、错误码等精确标识也需要词项信号。是否互补要在实际语料验证，所以我保留单路模式作为基线，而不预设混合一定更好。

**第二层：直接把两个分数相加不可以吗？**

> 当前 BM25 与余弦分数的尺度不同，直接相加会使某一路主导。我用 RRF 对名次加倒数贡献，不要求原分数归一化。代价是丢掉原分数间隔，k 和候选数量也影响融合。如果有足够标注，可以对比归一化加权或学习排序。

**第三层：为什么 k=60？怎么证明它合适？**

> 这是当前默认配置，控制头部名次的相对优势；k 越大，前几名贡献的差异越平滑。我尚未测出项目最优 k。正确做法是在固定调参集上比较配置，再用未参与调参的问题报告结果，同时保留查询类别，避免只看总均值。

**追问链二：检索指标可信吗？**

**第一层：你的 Recall@5 具体怎么算？**

> 代码是前五名出现任一 golden 就记 1，再按问题平均。单 golden 情况下就是命中率；多个 golden 时不是集合召回比例。为了避免误解，我会在报告说明 any-hit 口径；需要衡量多资料覆盖时，另外增加相关片段集合 Recall。

**第二层：为什么评测窗口和回答引用条数分开？**

> 一个服务生成上下文，一个服务排序评价。回答默认四条来源，不代表我只关心四个排名。MRR@10 必须保留前十名，否则相关片段排第八也会被算作没有出现。回归测试专门验证第十名保留而来源条数不增加。

**第三层：检索命中了，答案就正确了吗？**

> 不一定。当前 sources 只给每片前 200 字，命中的长切片可能把答案截在后面，模型也可能误读、遗漏或生成无依据内容。检索指标与答案指标必须分开。后续应对比上下文长度，并人工核验引用是否支持回答，不能用检索命中率代替答案正确率。

**追问链三：精排降级会不会污染实验？**

**第一层：FULL 配置精排，为什么还要统计生效次数？**

> FULL 表示尝试完整链路。模型没开通、超时或返回无效结果时，客户端会回退。只有 `rerankApplied=true` 的请求真正采用精排排序。报告中的生效次数小于用例数时，应说明混合了降级路径，不能把总体变化全部归因于精排。

**第二层：FULL 和 NO_RERANK 一样，是不是你的实现没用？**

> 我先检查生效记录和原始排名。如果 FULL 全部回退，相同结果符合设计；确实精排生效还相同，也可能是候选简单或模型保持原排序。如果 FULL 更差同样要报告，再分析候选、语料和参数，而不是修改数字让它领先。

**追问链四：如何保证回答与评测同源？**

**第一层：为什么不直接调用普通 answer(kbId, question)？**

> 普通问答会检查缓存并重新检索，可能拿到历史答案或不同排序。我先评分 `RetrievalOutput`，再把同一个对象传给生成重载，因此能指出答案具体使用了哪次检索的 sources。测试验证普通入口没有被调用。

**第二层：共享一次 embedding 会不会影响消融公平性？**

> 对同一个问题和同一向量模型，共享查询向量使输入一致，也减少重复调用。BM25_ONLY 本身不使用它。不过共享 embedding 不是完整实验隔离：知识库快照、候选参数、模型版本和并发写入仍要控制，当前还没有把全部因素冻结成实验快照。

**追问链五：LLM 生成与裁判能相信多少？**

**第一层：问题和标准答案都让模型生成，有没有数据偏差？**

> 有。单片生成的问题通常更贴近原文，也只知道一个来源，可能漏掉同样正确的其他片段。我把它当作评测集初稿，需要人工校对，补自然问题、无答案问题和跨片问题，不能只靠合成集得出广泛结论。

**第二层：为什么裁判格式错误要让整次运行失败？**

> 格式错误意味着没拿到有效评分，不等于系统答错。如果默认为 false，会把裁判可用性混进答案质量；如果找文本中的 true 又会误判。当前选择显式失败以防生成看似完整的分数。后续可以把评分失败单列、有限重试，但必须同时报告有效样本覆盖率。

**第三层：其他模式的答案正确率为什么是 null？**

> 当前只有 FULL 做生成和裁判，其他模式只评价排序。null 是未测。我可以用它们比较检索，但不能用当前报告证明精排带来了多少答案收益。要回答后者，需要让各模式用同一生成模型、同一题目生成并按统一标准评分。

**追问链六：当前架构在哪里会遇到规模与一致性问题？**

**第一层：向量数据量增大怎么办？**

> 先测当前全扫描和全排序的耗时、CPU 与内存，再决定是 topK 堆减少排序开销，还是需要 ANN。接口已有 VectorStore，但接入新实现仍需验证向量维度、距离语义和过滤规则。没有测量前，我不把换 Milvus 或 Elasticsearch 等同于性能提升。

**第二层：状态标了 READY 就不会有半成品吗？**

> 目前不能保证。READY 是最后一步的状态，但检索代码没有统一按 READY 过滤，而且元数据、向量、Lucene 是顺序发布。`replaceDocChunks` 内部也是多次 Map 操作，并非跨读者的原子快照。下一步可以按文档版本构建新数据，全部就绪后发布活动版本，再异步清理旧版；这是改进方案，尚未实现。

<a id="cache"></a>
## 7. 缓存与调用开销：后端版第 3 条

### 7.1 STAR 与两分钟逐字稿

| STAR | 可以使用的事实 |
|---|---|
| S | 重复提问会重复调用模型，相似问题又可能包含不同编号和数量；资料会更新，流式回答还可能中途失败。 |
| T | 在当前单机路径中实现有界答案复用，明确哪些答案可以复用、何时失效及什么结果允许写入。 |
| A | 精确命中先于 embedding，语义命中要求作用域和数字锚点一致；使用 TTL/LRU，并在完整流结束、资料版本未变时回填。 |
| R | 调用验证表明精确命中可跳过 embedding 与生成、资料变更后重新生成、异常流不写入；真实语义阈值和延迟收益尚未校准。 |

> 缓存部分我关注的是复用边界。只按问题向量相似度返回答案，会把“看起来像”误当成“可以使用同一个答案”。所以我分两级：先把问题做 Unicode、大小写和空白归一化，精确命中直接返回，不调用 embedding；未命中才向量化，再在同一知识库、同一资料版本和同一回答模型里找相似项。
>
> 对带编号和数值的问题，我另外提取数字锚点，只有集合一致才参与语义匹配。这是降低特定误命中的启发式保护，不能证明语义等价，例如肯定和否定表达仍可能很相似。
>
> 存储用带访问顺序的 LinkedHashMap，实现 TTL 和 LRU 上限，锁内只做内存操作，不调用模型。资料写入方推进 revision，缓存按版本隔离；生成完还会检查版本是否变化，避免把旧过程中生成的答案放进新版本范围。
>
> 流式路径先发送引用，再转发正文，只有模型流正常结束才回填答案，已经发出一半也不能当成完整结果缓存。测试是从用户路径检查调用次数和缓存内容，不只检查 Map 能否存取。
>
> 当前实现仍是单机内存缓存。revision 检查与返回、写入不是一个事务，不能声称强一致；也没有合并同一个热点问题的并发未命中请求。下一步需要根据错误命中、并发和成本数据决定是否做 single-flight、分区或共享缓存。

### 7.2 代码路径、结构与命中含义

关键实现：[SemanticCache](../../aihub-rag/src/main/java/com/aihub/rag/cache/SemanticCache.java)、[InMemorySemanticCache](../../aihub-rag/src/main/java/com/aihub/rag/cache/InMemorySemanticCache.java)、[RagChatService.prepare/remember](../../aihub-rag/src/main/java/com/aihub/rag/chat/RagChatService.java#L139)、[SemanticCacheProperties](../../aihub-rag/src/main/java/com/aihub/rag/cache/SemanticCacheProperties.java)。

```text
Scope = (kbId, revision, model)
Key   = (Scope, normalizedQuestion)
Entry = (vector, answer+sources, numericAnchors, expiresAt)

请求 → 读取Scope → 精确命中？→ 是：直接返回
                         ↓ 否
              embedding → 同Scope且同锚点的语义命中？→ 是：返回
                                                       ↓ 否
                         检索 → 生成 → 版本检查 → put
```

归一化是 `NFKC → Locale.ROOT 小写 → strip → 连续空白合并`。因此全角字符、大小写和多余空格能归为同一个键。它不删除所有标点，也不是通用问题改写。精确命中跳过 embedding、向量/BM25 检索、精排和生成；语义命中仍要一次 embedding，但跳过后续检索与生成。流式缓存命中会把完整缓存正文作为一个 delta 发送，不能称为模型重新逐 token 生成。

源码节选：

```java
private Prepared prepare(String kbId, String question) {
    if (!cache.enabled()) { return new Prepared(null, null, null); }
    var scope = new SemanticCache.Scope(kbId, store.revision(kbId),
            properties.effectiveGateway().model());
    var exact = cache.findExact(scope, question);
    if (exact.isPresent()) { return new Prepared(scope, null, exact.get()); }
    float[] vector = embeddingClient.embed(List.of(question))[0];
    return new Prepared(scope, vector, cache.findSimilar(scope, question, vector).orElse(null));
}
```

作用域阻止不同知识库、资料版本和回答模型之间复用，但不是租户鉴权。它没有包含 prompt 版本、embedding 模型版本、检索参数或用户权限；这些运行配置改变时，不能保证旧条目仍有相同含义。当前也没有将 Agent 的完整多轮对话答案放入这个缓存，不能把单轮问答键直接套到会话响应上。

数字锚点正则为 `[a-z]*\d+(?:[._-]\d+)*[a-z]*`，归一化后提取为集合。它能区分类似 `E203/E204`、附加 `30` 这样的数字差异，但集合不保留次数和语义角色。相同数字出现在不同对象上，或“需要/不需要”一类否定变化，仍可能误命中。默认余弦阈值 0.92 是待校准参数，不代表答案正确率 92%。

### 7.3 为什么使用 TTL、LRU 和同步锁

当前底层是 `new LinkedHashMap<>(16, 0.75f, true)`，第三个参数表示按访问顺序维护。精确命中的 `get` 会更新顺序；语义扫描先记下最佳 Key，扫描结束再 `get(best)`，避免遍历时改变访问顺序。

默认最多 1000 条、TTL 3600 秒。过期检查在查找、写入和统计时触发，是惰性清理；TTL 由写入时刻计算，访问不续期。超过容量时删除访问顺序最旧的条目。版本清理只删除同一知识库里更低 revision 的条目，旧请求不会主动把更高 revision 的条目清掉。

所有缓存操作使用 `synchronized`，因为访问顺序 Map 的读取也会修改结构，统计计数同样需要一致更新。网络调用发生在 `RagChatService`，不持有缓存锁。但语义扫描和过期扫描都在锁内；若 M 条缓存、D 维，最坏语义比较约 O(MD)，不能据此宣称可水平扩展或高并发。容量只约束条数，不是精确字节上限。

命中率为 `(exactHits + semanticHits) / (exactHits + semanticHits + misses)`。精确未命中不立即记 miss，语义也未命中才记一次，避免一个请求算两次。统计的是到达对应步骤的缓存行为；embedding 在语义查找之前就失败的请求，不一定进入这个分母。清空缓存保留累计计数，TTL/容量淘汰增加 `evictions`，版本清理不会统一算入淘汰次数。因此它不是任意时间段内所有请求的精确成功率。

### 7.4 资料版本与流式完成边界

资料 revision 由 `InMemoryRagStore` 的创建文档、写切片和状态变化等操作推进，缓存不是资料版本的所有者。其目的是让读者对变更后的作用域自然未命中。回填的源码节选：

```java
private void remember(Prepared prepared, String question, RagAnswer answer) {
    if (prepared.scope() != null
            && prepared.scope().revision() == store.revision(prepared.scope().kbId())) {
        cache.put(prepared.scope(), question, prepared.vector(), answer);
    }
}
```

这个检查减少生成期间版本变化导致的旧答案回填，但比较和 put 之间仍可能发生写入，缓存命中后返回前也可能更新。旧条目在旧 Scope 下通常不会被后续新版本请求命中，但正在执行的请求仍可能返回较旧答案。它不是跨元数据、索引与缓存的线性一致读，更不是多实例一致性协议。

流式路径把每个正文 delta 发给客户端并累积，`gatewayChatClient.streaming(...)` 正常返回后才调用 `remember`。若回调写客户端失败或客户端报告流不完整，控制流抛异常，不走回填。`GatewayChatClient` 遇到 EOF 但未收到 `[DONE]` 会抛异常；该规则依赖前一跳正确报告完成。当前网关在 EOF 无 DONE 时没有补发该标记，但会记录 200（详见第 8.5 节），因此客户端完成校验与网关成功计量并不等价。端到端完整性仍应通过真实代理链路验证。

即使缓存正常回填，如果随后向客户端发送最后的结束事件失败，条目也可能已经存在；这表示模型侧答案完整，不代表客户端一定收到了全部内容。阻塞式生成也可能返回 HTTP 成功但语义错误的完整答案，缓存不承担事实正确性的最终判断。

### 7.5 测试证据

| 测试方法 | 可证明的边界 |
|---|---|
| `InMemorySemanticCacheTest.normalizedExactHitAndSemanticHitHaveSeparateCounters` | 归一化命中、语义命中、一次 miss 的统计口径 |
| `scopeAndAlarmNumbersPreventIncorrectReuse` | 错误知识库、版本、模型和数字锚点的指定反例不会复用 |
| `ttlExpiresAndCapacityEvictsLeastRecentlyUsed` | 注入 Clock，验证过期边界和 LRU 访问顺序 |
| `disabledCacheAndInvalidVectorsDoNotStoreAnswers` | 无效向量、禁用缓存不产生相应条目 |
| `RagCacheTest.exactHitSkipsEmbeddingAndGenerationAndSemanticHitSkipsRetrieval` | 在问答路径验证模型与检索调用次数确实减少 |
| `documentChangeInvalidatesAnswerAndEvaluationAlwaysGenerates` | 资料变更后重新生成，评测重载仍执行生成 |
| `streamingReusesCompleteCachedAnswerWithoutCallingUpstream` | 缓存命中的 SSE 不请求上游流 |
| `interruptedStreamDoesNotPopulateCache` | 模拟已收到半句后异常，缓存仍为空 |
| `GatewayStreamTest.eofWithoutDoneCannotBeReportedAsSuccessfulAnswer` | 模型协议端点 EOF 无结束标记时，RAG 客户端报错 |

源码：[InMemorySemanticCacheTest](../../aihub-rag/src/test/java/com/aihub/rag/cache/InMemorySemanticCacheTest.java)、[RagCacheTest](../../aihub-rag/src/test/java/com/aihub/rag/chat/RagCacheTest.java)、[GatewayStreamTest](../../aihub-rag/src/test/java/com/aihub/rag/chat/GatewayStreamTest.java)。这些是机制与协议证据，不能代替真实语义错误命中率、延迟分布或资源压测。

#### 已有量化对照：调用减少与尾延迟分开讲

固定 20 个不同数字锚点问题，重复 5 遍组成 100 次请求，预设 80% 重复率。缓存开、关各测 3 轮，每轮从冷缓存开始；使用真实检索与缓存，向量化和生成分别是带 5ms / 15ms 等待的计数桩。

每轮关闭缓存时 Embedding、检索、生成各 100 次，开启后各 20 次，产生 80 次精确命中；三轮共 600 次测量请求，逐条核对完整答案与来源均一致。这个 80% 是固定负载下的调用减少，不能写成实际用户命中率或真实账单节省。

合并三轮，关闭/开启缓存的 P50 为 24.839 / 0.032ms，P95 为 27.090 / 26.921ms。由于仍有 20% 未命中，P95 继续落在慢路径，本实验不支持“尾延迟显著改善”。数字、完整样本和复现命令见 [量化实验](../evaluation/README.md)。

**面试官：为什么缓存 P50 变化很大，P95 几乎没变？**

> 大部分请求走精确命中，排序后的中位数落在快路径；但慢请求比例是 20%，第 95 百分位仍属于完整检索和生成路径。缓存平均开销与尾延迟是不同指标，所以简历优先写可直接核对的调用次数，不把 P50 推导成所有请求都更快。

### 7.6 面试官逐层追问与参考回答

**追问链一：为什么要先做精确缓存？**

**第一层：直接向量化再查相似度不是更统一吗？**

> 统一的代价是重复原问题也要付一次向量化调用。精确键先经过可解释的 Unicode 和空白归一化，再做 Map 查找，命中后整个检索与生成链路都可以跳过。当前查找前还会扫描过期条目，因此整个命中流程并非严格 O(1)。只有精确未命中才请求 embedding，测试检查的是外部调用次数确实变化。

**第二层：数字相同、向量也相似，为什么仍不能保证答案可复用？**

> 数字锚点只补了一类向量可能忽略的细节，不能处理所有否定、时间条件和关系变化，而且当前用的是集合。实际部署应收集相似但答案不同的负例，测错误复用率；对于条件敏感的问题，可以只启用精确缓存。阈值要由误命中成本决定，不能只追求命中率。

**追问链二：资料更新后旧答案怎么办？**

**第一层：为什么既要 revision 又要 TTL？**

> TTL 控制存活时间，不能在资料刚变化时立即失效。revision 把资料版本纳入查找范围，由资料写入者推进，更新后的请求访问新的 Scope。TTL 继续负责清理没有后续写入或长时间不用的条目，两个机制解决不同问题。

**第二层：生成过程中更新资料，你能保证用户看不到旧答案吗？**

> 不能做这个强承诺。当前回填前再读一次版本，只能阻止一部分旧结果缓存；读命中、返回和版本比较都不是一个事务。要更强一致，需要读取明确的资料快照并验证最终版本，或规定请求基于其开始时的版本。流式输出已经发出后更不能无代价撤回，必须先定义用户能接受的版本语义。

**第三层：为什么 Scope 没有用户 ID？**

> 当前是知识库作用域的演示服务，还没有完整用户权限模型。如果不同用户在同一知识库拥有不同可见内容，现有键不足以支持安全共享，必须把权限范围纳入检索和缓存边界。不能把 kbId 隔离说成已经实现租户鉴权。

**追问链三：同步锁会不会让缓存成为瓶颈？**

**第一层：读请求为什么也加 synchronized？**

> 底层访问顺序 LinkedHashMap 的 get 会更新链表，并非纯读；查找还会清理过期条目和修改计数。当前用一把锁使这个小规模实现容易推理，模型和网络在锁外。性能上确实要付出串行扫描代价。

**第二层：换 ConcurrentHashMap 就解决了吗？**

> 它只提供映射的并发操作，不自动提供 LRU、过期和一致的复合统计。我的第一步是测锁等待、候选数与扫描耗时，再决定是否按 Scope 分区、采用成熟缓存库或给语义候选建立索引。共享缓存还会引入向量版本、数据更新和权限语义，不能只换容器。

**第三层：热点问题同时未命中会怎样？**

> 当前可能同时触发多次 embedding、检索和生成，没有 single-flight。后续可按 Scope 与归一化问题合并进行中的计算；但必须处理超时、取消、失败传播和条目清理，避免一个卡住的 Future 让所有调用者长期等待。这是下一步方案，当前不能声称已防住缓存击穿。

**追问链四：流式答案应该何时入缓存？**

**第一层：收到第一段正文就存，后续不断覆盖可以吗？**

> 那样其他请求可能读到半句。当前在回调里只累积，流函数正常结束后一次回填。如果已发出几段但函数抛异常，不会执行 remember。测试专门制造半句后异常，验证容量仍为零。

**第二层：有 `[DONE]` 就代表事实正确吗？**

> 它只是前一跳的协议完成信号，不证明答案事实正确，也不证明用户已经收到。还要确认中间网关没有把异常结束伪装成完成。模型完整但答错的内容仍可能进入缓存，所以事实质量要通过检索、引用校验和评测另外约束。

**追问链五：缓存效果怎么报告才有意义？**

**第一层：命中率高就说明优化成功吗？**

> 还需要同时看错误复用率、答案质量、端到端延迟和模型调用量。重复同一道题很容易得到高命中率，但不能代表真实流量。现在测试已经证明特定命中路径跳过了调用，真实延迟与收益还没测，不能直接填一个百分比。

**第二层：你会怎样做一份可复现对照？**

> 固定题目、资料与配置，分开统计冷缓存、精确命中、语义命中和必须拒绝复用的负例。记录每类调用次数、延迟分布、错误命中及原始结果，另报告资料更新和并发情形。缓存收益与模型质量分开，不把桩模型的速度当作真实服务延迟。

**追问链六：怎样保证缓存不会变成长期状态垃圾？**

**第一层：有最大条数就一定内存有界吗？**

> 条目数有界，但每条答案和向量占用不同，并不是精确的字节预算。当前还有 TTL 惰性清理，常驻进程需要结合堆内存测量。它也不会持久化，重启全部丢失，我把它定位为可重建的加速层。

**第二层：模型或提示词升级后怎么处理？**

> 当前回答模型名在 Scope 内，换模型名会自然隔离；同名模型服务变更、prompt 或 embedding 版本变化则没有完整版本键。演示阶段应主动清理缓存。若要支持在线配置升级，应明确答案所依赖的配置版本，把必要版本加入 Scope，并验证兼容语义，而不是声称当前缓存能自动感知所有变化。

<a id="gateway"></a>
## 8. 流式代理与流量治理：后端版第 4 条

网关用于支撑四条主线，也适合作为 Java 面试扩展。下面区分设计目标和当前实际行为，避免复述注释后经不起源码追问。

### 8.1 一分钟讲述与源码路径

> gateway 提供 OpenAI 兼容聊天接口，普通请求返回 JSON，流式请求使用 Spring MVC 的 SseEmitter。入口先检查模型并按 apiKey 和 model 做令牌桶准入，再解析主供应商与备用链。可重试 HTTP 状态会进入有限退避；供应商不可用时尝试备用模型，同时改写目标模型名。成功建流后进入泵送过程，不再切换供应商。请求用量交给异步 JSONL 记录器，避免磁盘写入直接阻塞请求线程。
>
> 当前 SSE 仍使用平台线程，计量队列也没有容量上限。我会把它讲成已实现治理路径、仍有待完善故障语义的网关，不把它描述成已经压测验证的高并发系统。

| 文件 | 主要方法与要点 |
|---|---|
| [OpenAiProxyService](../../aihub-gateway/src/main/java/com/aihub/gateway/service/OpenAiProxyService.java) | admit、resolveChain、blockingChat、streamPipeline、pumpLines、backoff |
| [InMemoryTokenBucketRateLimiter](../../aihub-gateway/src/main/java/com/aihub/gateway/ratelimit/InMemoryTokenBucketRateLimiter.java) | check；可注入时钟；每桶同步补充与扣减 |
| [RateLimiterConfig](../../aihub-gateway/src/main/java/com/aihub/gateway/ratelimit/RateLimiterConfig.java) | 有 redis-url 时装配 Redis Lua，否则内存 |
| [RedisTokenBucketRateLimiter](../../aihub-gateway/src/main/java/com/aihub/gateway/ratelimit/RedisTokenBucketRateLimiter.java) | Lettuce EVAL；异常 fail-open |
| [token_bucket.lua](../../aihub-gateway/src/main/resources/lua/token_bucket.lua) | HMGET → 计算 → HSET / PEXPIRE |
| [ProviderCircuitBreakers](../../aihub-gateway/src/main/java/com/aihub/gateway/resilience/ProviderCircuitBreakers.java) | 按供应商注册；executeSupplier |
| [JsonlUsageRecorder](../../aihub-gateway/src/main/java/com/aihub/gateway/usage/JsonlUsageRecorder.java) | queue.offer、poll、drainTo、flushBatch |

### 8.2 令牌桶：限的是请求速率，不是同时执行数

内存桶键为 apiKey + model，容量等于 QPM，补充速率为 QPM / 60 个令牌每秒。每次请求消耗一个令牌。进入 synchronized(bucket) 后执行：

~~~text
elapsed = max(0, now - lastRefill)
tokens = min(capacity, tokens + elapsed × refillRate)
if tokens >= 1:
    tokens -= 1
    allow
else:
    retryAfter = ceil((1 - tokens) / refillRate)
    deny
~~~

以上是按源码整理的伪代码，省略单位换算与返回对象。ConcurrentHashMap 负责桶的并发定位，桶锁负责同一个桶的“读—补充—扣减”组合原子性。只用并发 Map 无法保证两个请求不会读到同一余额。

桶初始是满的，允许突发；不能把 QPM 解释为任意滑动一分钟内严格不超过该数。持续处理时间很长时，速率限制也不能限制同时在途请求。还需要并发准入、排队上限与上游容量约束。

Redis 版本把补充与扣减放进一个脚本，避免多实例的分步读写竞争。脚本原子执行同时会占用 Redis 服务执行时间，因此脚本应保持短小。[Redis Lua 文档](https://redis.io/docs/latest/develop/programmability/eval-intro/)

当前 Lua 使用应用传入的墙钟时间，多机时钟偏差仍可能影响补充；异常时放行优先保障可用性，却会失去配额保护。对于严格费用或供应商保护目标，应明确 fail-open 的代价，不能直接照搬为所有场景的正确选择。默认 Compose 没有 Redis 服务，现有三个令牌桶测试验证的是内存实现。

### 8.3 SSE、重试与计量的具体含义

当前流式链路是：后台平台线程阻塞读取上游 data 行，再通过 SseEmitter 写给下游。没有使用 WebFlux / Reactor，也没有实现虚拟线程执行器。普通 RAG 对话可转发增量正文；Agent 接口仍是工具事件和整段最终答案，两者不可混称。

“首字节前允许重试”是设计上的切换边界。源码实际上在上游返回 HTTP 200 后就进入 pumpLines，不再尝试备用链，即使还没向用户发出第一条内容也不会再降级。已经输出部分内容以后切换模型，会把不同生成过程拼成一次答案，因此当前选择直接结束或报错。

firstTokenMs 在第一条非 DONE 的 data 到达时记录，该条可能只是 role 或元信息，因此是“首个数据事件延迟”的近似值。上游若没有提供 usage，tokens 保持 null，不能当作零，也不能据此算准确计费。

计量器的批次上限为 64；poll 最多等待 3 秒取到第一条后，立即 drainTo 当前已有事件并写盘。源码没有“等满 64 条或积累三秒再 flush”的完整聚合窗口。写盘失败可丢批次，队列为无界 LinkedBlockingQueue，销毁时 shutdownNow 也不保证排空。它是尽力记录用量的实现，不是财务计费账本。

### 8.4 分层追问：速率、容量、并发

**第一层：为何选令牌桶而非固定窗口？**

> 我希望允许有限突发，同时按时间平滑恢复额度。固定窗口在窗口边界可能出现集中流量，令牌桶更符合这个目标。当前容量取一分钟额度，可能允许较大突发，这是一项配置取舍，不是上游 RPM 的严格等价实现。

**第二层：限流已有了，为什么还会耗尽线程？**

> 限流控制每秒进入多少请求，在途数量还由持续时间决定。稳定负载下可粗略用 L≈λW 理解：假设每秒接收 20 条、每条持续 20 秒，就可能同时有约 400 条请求。这是说明原理的假设，不是项目实测。长连接需要独立的并发上限、连接和内存预算。

**第三层：改虚拟线程是否足够？**

> 虚拟线程适合大量 I/O 等待，可以降低平台线程占用，但不能增加供应商配额，也不会加快 CPU 密集的向量扫描。还要显式限制访问下游的并发，并处理取消与排队。当前自建的几个 Executors 需要逐处评估，不能认为打开 Spring 配置就自动替换了所有执行器。[Oracle 虚拟线程文档](https://docs.oracle.com/en/java/javase/21/core/virtual-threads.html)

### 8.5 源码审阅确认的缺口：如何回答尖锐追问

以下是本次源码审阅定位到的当前行为，文档没有顺手修改代码，也没有新增运行实验证明其修复。

**追问一：返回 500 一定会被熔断器统计为失败吗？**

> 当前不一定。熔断器包装的是 HttpClient.send 的 Supplier，HTTP 500 仍然是正常返回的 HttpResponse；状态码判断在 Supplier 外面。当前没有配置结果失败判定，所以 500 可以进入 HTTP 重试分支，却不自动等于熔断失败。需要把结果分类纳入熔断统计，明确哪些供应商错误应计入，并补故障注入测试。读取已建立的 SSE 流时发生的失败，也不在 send 的统计范围里。

**追问二：你说尊重 Retry-After，实际做到了吗？**

> 当前 backoff 只解析整数秒，并把它与本地退避取较小值。因此服务要求等待更久时可能提前重试，而且不支持 HTTP-date。准确说法是已有退避和读取该头的分支，完整语义仍有缺陷。后续应解析两种格式，并结合请求总截止时间决定等待或结束，不能把等待截短后仍声称遵守。HTTP 规范定义了两种取值形式。[RFC 9110 Retry-After](https://www.rfc-editor.org/rfc/rfc9110.html#name-retry-after)

**追问三：网络 IOException 与 InterruptedException 为什么要分开处理？**

> 当前代码在两种异常的联合 catch 中都设置线程中断，这对普通网络错误不合适。随后 Thread.sleep 可能立刻因中断退出，破坏原本的网络重试路径。应只在真正的 InterruptedException 中恢复中断并结束当前请求；IOException 单独分类处理。这个缺陷也说明仅有上下文和令牌桶测试，不能证明网关故障治理全部正确。

**追问四：没有收到 DONE，为什么用量里还可能是 200？**

> pumpLines 在流正常 EOF 但没有 DONE 时，也会完成 emitter 并记录状态 200。它没有把完整流结束与截断明确区分。RAG 侧 GatewayChatClient 另有 DONE 校验，因此某些路径会拒绝缓存不完整结果，但网关自己的成功计量仍不充分。应统一完整结束契约、错误分类与计量记录，并测试真实代理链路。

**追问五：客户端断开是否立刻停止模型生成？**

> 当前不能保证。写 emitter 失败可能终止泵送并关闭本地读取流，但没有完整的取消传播和资源准入机制。Agent 的阻塞模型调用尤其不能靠前端关闭 SSE 就推导远端停止。Future.cancel(true) 也只是尝试取消，不保证执行器或远端服务中止。[JDK Future 文档](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/util/concurrent/Future.html)

### 8.6 为什么异步日志不等于可靠计费

**第一层：异步记录的收益是什么？**

> 把磁盘写入移出生成请求路径，可以减小磁盘慢和偶发错误对用户请求的直接影响。当前请求线程只向队列提交事件，后台线程写 JSONL。

**第二层：如果磁盘一直慢，队列会怎样？**

> 当前无界队列会累积，占用堆内存。下一步应选择有界容量，定义丢弃、背压或外部可靠队列的策略，并观察队列长度与丢弃计数。选择哪种策略取决于它只是观测日志，还是有不可丢失的计费义务。

**第三层：引入 Kafka 就可以准确计费吗？**

> 还不够。要定义请求身份、供应商实际用量、重复写入、缺失事件与对账规则。可靠传输只能解决部分问题，不能让缺失的上游 usage 自动变准确。当前项目没有这些计费契约，所以我只讲用量观测与异步记录。

<a id="cross"></a>
## 9. 综合追问与架构取舍

### 9.1 你怎样衡量 Agent 的效果

**第一层：单元测试通过，为什么还要真实模型评测？**

> 测试中的模型协议桩按设定返回工具调用，可以检查执行器有没有正确回填，但无法判断真实模型会不会选错工具、漏参或过早结束。我需要另外固定任务集，使用实际模型运行，核对最终答案、工具参数与环境结果。

**第二层：怎么设计一批有用的任务？**

> 从手动演示和真实失败里整理起步用例，分别覆盖单工具、多步组合、信息不完整、资料缺失、工具不可用和越界请求。每条先写清成功条件，再运行。保留一部分任务用于开发，另一部分冻结做最终比较，避免对着同一批题反复调优后把它当泛化效果。

**第三层：只用 LLM 裁判可以吗？**

> 工具名称、参数、是否调用未注册工具等可以由代码检查；答案是否有依据需要人工抽检与经过校准的模型裁判。应同时观察轨迹和最终结果。一个 Agent 说“已完成”不等于外部状态真的改变，这也是 Agent 评测需要区分 transcript 与 outcome 的原因。[Anthropic Agent 评测方法](https://www.anthropic.com/research/demystifying-evals-for-ai-agents)

当前 EvalService 评的是 RAG 检索和 FULL 模式答案，不是完整 Agent 任务成功率。面试中要明确这两个评测对象。

### 9.2 RAG、工具调用和幻觉

**第一层：为什么有 RAG 还要工具？**

> RAG 用于提供文档证据，工具还可以查询当前状态、统计记录或执行业务操作。Agent 可以根据用户问题决定先检索还是查询。当前 Runtime 有内置 create_ticket 写工具，审批后写入内存 TicketStore，并带幂等与核实流程；尚未接入真实外部工单、退货或退款系统。W7 兼容入口仍主要是只读和演示工具。

**第二层：有引用就能消除幻觉吗？**

> 不能。检索可能找错片段，生成也可能添加片段没有支持的结论。当前引用关系能帮助用户定位来源，但还需要核对编号有效性、证据是否支持对应断言，以及资料不足时能否正确拒答。提示词要求“不要编造”不是机械保证。

**第三层：Prompt Injection 怎么防？**

> 当前有工具名称检查、特定知识库范围检查和入站 Key，但没有覆盖全部注入场景。检索资料与工具输出应作为数据处理，不能自行提升权限。涉及写操作时，身份、资源授权和确认状态由可信后端检查。参数 Schema 只是其中一层，无法替代业务授权。

### 9.3 并发容器和内存状态

**第一层：用了 ConcurrentHashMap，还可能有什么一致性问题？**

> Map 保护单次操作，不保护 load-execute-save、多个索引顺序替换或版本检查再回填等组合流程。会话可能丢更新，资料读写可能看见不同阶段，缓存命中也不属于事务快照。必须针对每个事实的写入者和读取边界分析。

**第二层：统一加 synchronized 呢？**

> 单进程锁可以保护一段明确的共享状态，但不能让远端模型和多个存储自动成为事务，长时间持锁还会阻塞其他请求。这是优化方向。当前 Runtime 仍持有单 run 锁跨模型调用，取消依赖步骤边界；后续可收窄锁范围，远端调用在锁外，再用版本或状态检查提交。跨实例还需要共享状态和认领机制。

### 9.4 Spring、接口与扩展方式

**第一层：用了哪些设计模式？**

> 节点执行器是接口加按 type 注册的策略，VectorStore、SemanticCache、RateLimiter 把能力与实现分开；网关路由负责选择供应商。Spring 注入执行器集合，不等于用了 JDK ServiceLoader。我会先解释调用边界，再给模式命名，避免把每个类都说成一种模式。

**第二层：接口存在就能零成本换存储吗？**

> 不能。VectorStore 可以替换查询实现，但外部索引还有写入确认、删除、过滤和重试语义。元数据服务直接依赖 InMemoryRagStore，当前也没有一套完整 Repository 抽象。迁移时要先定义切片版本和可见性，再处理多存储一致性，不能只把 Map 换成 MySQL。

### 9.5 如果要支持更多用户

**第一层：首先要拆微服务吗？**

> 先看实际瓶颈。当前 Runtime 已有文件检查点和未知写入核实，但知识库仍在内存，业务工单幂等凭证也未持久化；资源有界与用户级授权仍需完善。先测这些边界，再观察查询、入库和模型调用的负载，决定是否拆独立 worker。

**第二层：共享缓存会不会泄露数据？**

> 未来有资源级权限时，缓存作用域必须覆盖授权可见性，不能只靠知识库 ID 和模型。当前还没有用户级权限模型，因此不能承诺多租户隔离。权限变化、Prompt 变化和模型更新也可能使旧答案失效，需要定义失效依据。

### 9.6 怎样做有说服力的性能实验

**第一层：你能提供多少 QPS？**

> 当前有本机受控调度实验，1/4/12 并发下共测量 864 个 run；4 个各延迟 25ms 的节点，在并发 1 时并行 P95 为 33.62ms，12 并发时约 35.53 run/s。后者只是这组 sleep 负载的完成速率，不是 HTTP 网关 QPS 或真实模型容量。硬件、完整对照和原始样本都已归档，生产代表性压测仍待补充。

**第二层：用模拟上游是否有意义？**

> 有，它能把供应商波动移开，定位线程、队列、连接和序列化开销。但得到的是本地代理容量。真实模型的生成速率、配额和成本要单独报告，不能把两个结果混成一个“模型吞吐提升”。

**第三层：会看哪些指标？**

> 请求接收与成功完成速率、在途连接、队列等待、P50/P95/P99、首内容延迟、总耗时、超时与取消、CPU、堆内存和线程数。缓存还要结合误命中率与冷启动看收益；检索需要同时报告召回损失，不能只比较延迟。

### 9.7 AI 辅助开发、开源与技术判断

**第一层：如果使用了 AI 编码工具，你具体掌握什么？**

> 我会如实说明辅助方式，并展示自己能独立完成的问题拆解、代码解释、反例构造与验收。比如现场画出线程饥饿的资源等待图，或者修改一个测试暴露不完整工具消息。这比背一串框架名更能说明掌握程度。

**第二层：目前最值得改进的一点是什么？**

> 对 Agent 岗位，我会在现有 20 题指定工具基线上，优先补开放任务及审批理解评测，在现有四维估算预算上完善上下文压缩与严格准入；M1 的步骤级重试和补偿也尚未实现。单实例 Runtime 文件恢复已完成，多实例租约仍是后续工作。网关则先处理已有错误分类、重试与流结束缺口，每项都配明确验收条件。

<a id="mock"></a>
## 10. 两条连续模拟面试路线与现场演示

下面按两版简历各练一条连续路线。可以先独立口述，再由同伴只读问题追问；展开原理时跳到对应章节，不必把所有关键词塞进一次回答。

### 10.1 高性能后端路线：从调度追到状态提交

**面试官：你这个 AI 项目和 Java 后端有什么关系？**

> 业务入口是模型和知识检索，但我负责解释的核心是执行系统：任务怎么调度，超时以后谁还能提交结果，外部写入和本地快照不一致时怎么恢复，以及缓存什么时候可以复用。我选择 Java 是因为已有并发和服务端基础，能用故障测试把这些问题具体化。现有 119 项测试验证机制，还没有代表性压测支持生产 QPS 承诺。

**面试官：B1 所说的线程饥饿怎么出现？加大线程池不就好了？**

> 假设固定池所有线程都在跑协调任务，每个协调任务向同池提交节点，然后阻塞等待。子任务即使已入队也没有空闲线程。扩大线程池只是推迟触发点。我把协调和节点计算分池，按依赖已完成的前沿提交节点，让等待者与被等待者不争用同一组执行线程。当前前沿内部仍有批次屏障；一个节点结束不会立即调度它的子节点。

**面试官：分池就能无限接任务吗？**

> 不能。它解决一种等待依赖，没有解决队列容量、准入与过载。固定线程池背后仍可能积压，下一步应先量测队列等待和内存，再加入有界队列、拒绝与用户级限额。当前简历只描述线程饥饿的机制修复，不描述高并发容量结论。

**面试官：调用 Future.cancel(true)，为什么还要隔离迟到结果？**

> 中断是协作信号，节点可能忽略它，或者远端请求已经完成写入。引擎让 worker 返回结果，由协调线程检查 deadline 和 completedAt 后再提交，避免超时结果重新污染运行输出。完成时间也要检查，因为轮到等待某个 Future 时，它可能已经在期限后结束，直接 get 会立即返回，单看等待是否超时会误判。测试使用忽略中断的节点，等它真正返回后再检查没有输出回填。

**面试官：节点直接修改 context 或写数据库怎么办？**

> 当前 NodeExecutor 仍拿到可变 context，所以集中提交保证的是引擎正常返回值路径，无法撤销插件直接修改或远端写入。开放插件前需要收紧输入为只读视图，外部副作用则需要业务幂等和恢复契约。这是 B1 和 B2 的分界，不能把取消 Future 解释成分布式回滚。

**面试官：那 B2 为什么不能简单重试失败工具？**

> 写入可能成功，只是响应或本地结果保存失败。执行器先保存稳定调用身份、参数和 INTENT，再调用工具；写结果不能确认时进入 NEEDS_RECONCILE。恢复只读查询原业务结果，查不到仍保持未知，由人工核实。确认后补齐旧批次，再允许模型继续。已确认结果直接复用，可安全的读取才允许重放。

**面试官：你的幂等是不是只存了一个字符串？机器重启还有用吗？**

> Runtime 把键和意图保存进文件，但去重还要业务系统配合。当前 TicketStore 在同一 JVM 内通过 ConcurrentHashMap.computeIfAbsent 按键去重、校验参数一致；它的凭证没有持久化，整个应用重启后无法凭空找回工单。所以当前保证未知写入不静默重放，不保证所有外部系统 exactly-once。若接数据库，业务效果、唯一键和结果需要在同一业务事务里提交。

**面试官：B3 的缓存为什么比普通 Map 复杂？**

> 这里复用的是模型答案，问题相似但数字不同可能代表完全不同的需求，资料更新也会让旧答案失效。我先做归一化精确匹配，命中跳过向量化与生成；语义匹配再按知识库、revision 和生成模型隔离，配合 TTL / LRU、数字锚点和完整流回填。调用次数测试能证明跳过行为，中断测试能证明半句答案不入缓存；不能据此推导真实误命中率或延迟提升。

**面试官：最后 B4，SseEmitter 是否意味着整个链路非阻塞、高吞吐？**

> 不意味着。SseEmitter 把响应输出交给异步处理，但 JDK HttpClient 的当前等待和上游读取仍会占用线程。项目实现了统一模型接入、令牌桶与后台用量记录；队列边界和网关故障分类还有缺口。我会测并发连接、线程与队列、首个有效内容延迟和 P95 后再谈容量。目前 firstTokenMs 记录的是首个 data 事件，也要在报告中说明。

### 10.2 Agent 工程路线：从模型循环追到未知写入

**面试官：A1 的 Runtime 比普通 Function Calling 多在哪里？**

> Function Calling 解决模型怎么提出工具调用，Runtime 解决任务的生命周期。一次运行有 runId、消息、计划、预算、审批、事件和检查点，提交后可以查询与恢复。模型选择工具，执行器决定工具是否可用、是否有权限、当前能否推进。这个边界让状态不只留在同步方法栈里。

**面试官：你的计划是 DAG 吗？模型不按计划做怎么办？**

> 不是。Runtime 计划是结构化软提示，执行时注入当前步骤，按工具名更新进度；不强制依赖，也没有自动重规划或证据化完成判定。工作流是另一套用户提交 DSL 的 DAG 引擎。两者不能因为都叫“编排”就混在一起。

**面试官：四维预算能保证绝不超额吗？上下文会自动压缩吗？**

> 不能保证硬配额。模型次数、工具次数、字符估算 Token 和时长在执行边界检查，规划、批次与收尾也会消耗资源；长调用不能被边界检查立即打断。Runtime 当前保留完整消息，没有摘要或长期记忆。旧 W7 的十四条软窗口不适用于这里。预算耗尽会移除工具进行一次受控收尾，模型请求失败时也不保证一定生成答案。

**面试官：A2 并行工具，结果乱序会不会传错？**

> 每个调用必须有非空且历史唯一的 ID。worker 只返回结果，driver 保存结果，再按原始 assistant 的调用列表构造 tool_call_id 对应消息；整批完整以后才请求下一轮模型。固定原序便于检查与恢复，核心约束是关联完整。一批工具之间没有自动依赖分析，B 需要 A 的输出时应分轮调用或用显式工作流。

**面试官：接入 MCP 就能获得标准授权、完整校验和幂等吗？**

> 不能。当前是固定协议版本的自托管 JSON-RPC HTTP 工具子集，完成发现与调用适配，没有完成独立客户端的完整互操作验证。审批由本地注册表与配置判断；Schema 也没有完整通用校验。Runtime 生成幂等键，但 MCP 适配没有自动向任意远端转发，外部写工具仍需明确实现自己的可靠性契约。

**面试官：A3 为什么一项写工具就要挂起整批？是不是全批准才执行？**

> 初次把整批挂起，是为了在出现审批要求时先不执行任何项，保持批次入口清晰。后续批准一项会立即执行，结果暂存在 pendingResults；所有项处理完再回填整批。因此它不是业务事务，后面拒绝不能撤销之前批准的写入。部分审批重启测试验证未批准项仍需审批、已完成项复用、最终回填顺序不变。

**面试官：进程退出时只有 INTENT，怎么确定工具没写过？**

> 确定不了，这正是 UNKNOWN 的意义。业务工具提供 recoverResult，只查询原结果；空值表示无法确认，不表示没执行。无法核实时运行暂停，人工核查后提交 result，同结果重复提交幂等，冲突覆盖返回 409。所有未知确认后仍需显式 resume。即使运行已取消，也允许补充事实，但保持取消终态，不启动模型。

**面试官：如果保存已经完成，只是 save 抛了异常呢？**

> 保存异常不能等同于未提交。驱动把 CheckpointFailure 单独处理，停止推进，不再用 FAILED 覆盖可能已经提交的结果。重建 FileRunStore 后以磁盘实际快照为准：已有 RESULT 就复用，否则按意图核实。测试分别注入保存前失败和原子替换后异常，并重新读盘验证。

**面试官：A4 怎么证明 Agent 回答得更好？四模式消融有结果吗？**

> 四模式评价的是 RAG 检索路径，并非端到端 Agent 成功率。已有真实小样本是三份文档、十二个片段、十个问题，四模式 Recall@5 都为 1、MRR@10 都为 0.95，说明当前样本没有区分度，不能宣称混合或精排提升质量。FULL 的裁判答案正确率与其他模式 null 也不能横比。119 项机制测试与真实模型质量是两类证据，本轮已另建并冻结 20 题，真实 Qwen 严格通过 18 题，调用、usage 和失败保留。题目指定工具，所以开放任务仍需另测。

### 10.3 两套三分钟演示

| 路线与时间 | 展示内容 | 要说明的边界 |
|---|---|---|
| 后端 0:00—0:30 | 两服务健康状态、职责与请求路径 | 双服务不代表高可用 |
| 后端 0:30—1:25 | 工作流并行、迟到输出测试及关键源码 | 明确这是可控机制测试，展示 completedAt 与集中提交 |
| 后端 1:25—2:10 | 缓存精确命中、资料版本变化和断流测试 | 观察外部调用计数，不把桩耗时当性能收益 |
| 后端 2:10—3:00 | 写后保存失败的故障用例与重新读盘 | 展示意图、未知、核实与不重放 |
| Agent 0:00—0:35 | 工具列表、提交 run 与状态查询 | 使用 Runtime API，兼容入口管理台不等于已有 Runtime 页面 |
| Agent 0:35—1:30 | 等待审批、逐项批准与事件 | 批次完整性与逐项执行不同；事件流非 Token 流 |
| Agent 1:30—2:30 | 未知写入故障用例、uncertainCalls、核实后显式恢复 | 人工补录是已核查事实；不能伪造真实外部成功 |
| Agent 2:30—3:00 | 原始 RAG 评测与测试汇总 | 标明真实模型小样本和本地桩的来源 |

Runtime 当前演示可用 HTTP 客户端。API 前缀为 `/v1/runtime`：`GET /tools`、`POST /runs`、`GET /runs/{id}`、`GET /runs/{id}/events?after=0`，以及 `POST /runs/{id}/approve`、`reconcile`、`resume`、`cancel`。准确请求字段与状态限制见 [RuntimeController](../../aihub-rag/src/main/java/com/aihub/rag/runtime/RuntimeController.java) 和 [RuntimeReconciliationHttpTest](../../aihub-rag/src/test/java/com/aihub/rag/runtime/RuntimeReconciliationHttpTest.java)。提交需要存在的 kbId；不要直接复制测试夹具 ID 当真实数据。

没有真实模型 Key 时，展示标明“脚本模型 / 本地 HTTP 桩”的测试与录制材料。不要为了演示在主服务临时注入故障；使用已有隔离用例复现保存窗口。启动、配置和认证按 [README](../../README.md) 操作。

### 10.4 现场读代码顺序

后端路线：`WorkflowEngine.execute/submit/complete` → 迟到输出反例 → `InMemorySemanticCache` 与 `RagChatService.prepare/remember` → `AgentRuntime.prepareIntent/acceptOutcome/restoreBatch` → 网关限流与异步记录。

Agent 路线：`AgentRuntime.submit/step/planning/acting` → `ToolRegistry/McpToolSource` → `executeBatch/materializeBatch` → `approve/restoreBatch/reconcile` → M1 故障测试 → `EvalService/EvalMetrics`。

每次只先打开简历对应的一条控制路径，指出谁持有事实、谁提交状态、哪里会失败，再展示能抓住错误实现的断言。W7 的 `AgentService/ConversationStore` 作为协议与历史兼容补充，不再作为当前 Runtime 的源码入口。

<a id="evidence"></a>
## 11. 验证证据、已知限制与练习顺序

### 11.1 119 项测试的范围

M1 实现后已执行 `mvn verify`，gateway 4 项、rag 115 项，失败、错误与跳过均为 0，两个服务打包成功。随后加强故障用例断言并完成对应 13 项定向回归；本轮新增三类可选实验，业务源码未修改；新增实验后再次执行 mvn verify，119 项通过且双服务打包成功。可选实验独立于这 119 项，真实任务得分不等于 JUnit 通过数。

| 类别 | 数量 | 主要断言 |
|---|---:|---|
| Gateway 上下文 / 令牌桶 | 4 | 容器上下文、突发与补充、模型分桶、关闭限流 |
| W7 Agent 服务 / 记忆 / MCP 服务 / HTTP | 12 | 消息关联、错误反馈、收尾、裁剪、JSON-RPC、实际 HTTP 路径 |
| Workflow 机制 / HTTP | 15 | 并行、分支、超时、重试、进程内恢复、事件、入口校验 |
| Cache / RAG 缓存 / 流结束 | 9 | 隔离、TTL / LRU、重复调用跳过、版本失效、中断不回填 |
| RAG 排名 / 切片 / 向量 / RRF | 11 | 排名窗口、精排降级、BM25 独立路径、切片与排序 |
| Eval 机制 / 指标 / HTTP | 14 | 模式、裁判、数据集状态、排名指标、完整报告 |
| W9 Runtime 状态 / 存储 / 注册表 / 计算器 / HTTP | 27 | 状态与预算、文件重载、审批取消、工具解析和运行接口 |
| M1 幂等 / 工单去重 / HTTP 核实 | 27 | 保存前后故障、未知不重放、部分审批、参数冲突、核实幂等和取消语义 |
| 合计 | 119 | 机制与接口契约，非生产容量或真实模型质量 |

可在仓库根目录执行：

~~~sh
mvn -B -ntp verify
~~~

环境要求、Windows 文件锁等问题见 [交接文档](../ROADMAP.md)。M1 的 27 项逐类证据见第 13.6 节测试清单。测试数量只是回归范围的辅助说明；面试重点应是故障位置、观察量与错误实现为何无法通过。

### 11.2 机制、性能与质量证据分开回答

| 证据 | 当前有的结果 | 能支持什么 |
|---|---|---|
| 脚本模型 / 本地 HTTP 桩 + 真实文件故障测试 | 119 项自动化通过，M1 27 项 | 在给定输入和故障点下，协议、状态、幂等与恢复符合断言 |
| 真实模型 RAG 历史小样本 | PROGRESS 记录三文档、十二片段、十问题；四模式 Recall@5=1、MRR@10=0.95；FULL 裁判正确率 1 | 链路曾完成真实调用；样本无区分度，不能说明方案收益或泛化 |
| 本机受控调度 / 缓存 | 864 个 workflow run；600 次缓存请求；完整原始样本归档 | 支持明确负载下的 P95 和调用次数对照，不等于真实模型、HTTP QPS 或生产容量 |
| 真实 Qwen 指定工具样本 | 20 题一次运行，18/20 严格通过，平均 3.10 次模型调用，2 次未知工具名 | 支持该固定任务集的观察，不代表自主选工具、RAG / MCP 质量或生产成功率 |
| 生产代表性性能 | 尚未建立基线 | 暂不填写线上 QPS、费用下降或可用率 |

RAG 历史小样本来源见 [PROGRESS](../PROGRESS.md)，本次未重跑 RAG 真实评测；Runtime 新增 20 题真实 Qwen 实验，见 [量化实验](../evaluation/README.md)。RAG 脚本见 [smoke-test-eval.ps1](../../scripts/smoke-test-eval.ps1)，它会启动 / 清理测试服务并调用模型。[smoke-test-agent.ps1](../../scripts/smoke-test-agent.ps1) 验证兼容入口链路，不是 Runtime 任务成功率评测器。

### 11.3 容易讲过头的地方

| 容易夸大的说法 | 准确口径 |
|---|---|
| “Agent 都严格控制在十四条上下文” | W7 是完整用户轮次的软窗口；Runtime 保存完整消息，未做摘要压缩 |
| “规划强制执行，四维预算绝不超额” | 计划是软提示，预算按边界检查且 Token 估算；收尾也可能失败 |
| “工具输出是逐 Token 生成” | 两种 Agent 模型调用均非流式；SSE 是事件和最终整段答案 |
| “MCP 已完整互操作、自动提供幂等授权” | 自托管 HTTP 子集；审批由应用控制，远端幂等键未自动转发 |
| “审批通过或拒绝能回滚整批” | 单项批准可以先执行；整批只控制消息完整，未提供补偿 |
| “恢复一律重试，查不到就是没执行” | 未知写入只读核实；空值仍未知；已确认结果复用，安全读取可重放 |
| “业务工单与 Runtime 一起持久化” | 只有运行快照落文件；TicketStore 及知识库仍在内存 |
| “所有断点恢复都跨重启” | Runtime 在目录保留时可恢复；Workflow 是进程内恢复；W7 会话不持久化 |
| “Compose 重建后快照自然保留” | 当前未挂载 Runtime 数据卷；容器重建需另行保留或挂载目录 |
| “文件 intent 就是 WAL、外部 exactly-once” | 全量快照替换，无独立 WAL / fsync / 多实例租约；副作用依赖业务契约 |
| “SSE 已具备可靠消息系统的投递保证” | 事件随 run 快照保存并可按序重放，无独立持久消息日志 |
| “完整 Schema 校验与多租户隔离” | 目前只有特定参数与知识库范围检查，无完整用户资源授权 |
| “500 必然熔断、Retry-After 完全遵守” | 已知统计和等待缺陷见第 8.5 节，当前简历不将这些分支写成已验收成果 |
| “限流和后台日志队列都已严格有界” | 内存限流及异步记录已实现，队列与共享配额尚需独立验收 |
| “超时停止所有业务副作用” | 引擎隔离迟到返回值；插件直接修改和远端副作用不在撤销保证内 |
| “索引发布和缓存有强一致事务” | 当前多存储顺序更新与版本隔离，无统一事务快照 |
| “四模式都有可比答案正确率” | 只有 FULL 可选 judge，其他为 null；Recall@5 当前为 any-hit |
| “测试数证明真实模型质量与高并发” | 证明覆盖的机制，容量和质量要另行测量 |

### 11.4 投递前的阅读与练习顺序

1. 先选一份简历，练第 2 章对应的三十秒与两分钟介绍，讲清问题、机制和结果。
2. 后端优先读第 5、13.4、7、8 章；Agent 优先读第 13.2—13.4、6 章；回到第 1 章检查每条 STAR 是否都能找到源码。
3. 每条至少亲自读懂一个反例测试：指出改错哪一行会破坏什么断言，避免只背类名。
4. 按第 10 章连续追问，回答用“结论—机制—证据—边界”组织；再读第 9、11 章练习设计取舍。
5. 复习部署、配置和数据保留方式，明确现场使用真模型还是桩，准备可独立重现的演示。

没实现的能力，先明确“当前没有做”，再给出需要保证的状态、失败边界与验收方法。后续设计不能写成已落地成果；测试故障也不能包装为公司线上事故。

<a id="data-origin"></a>
### 11.5 面试官问“这些数据从哪里来”：逐字稿与分层追问

**主问题：你简历上的量化数据是哪里来的？**

> 这些数据来自仓库里可复现的本机实验，报告记录了硬件、JDK、负载、预热方式和原始样本，简历里的数字都能对应到具体配置。
>
> 主要分三组：工作流用受控延迟节点比较串行和并行图形；缓存比较固定重复负载下的实际调用计数；Agent 则通过真实 qwen-plus 执行事先固定的二十道题。它们分别说明特定负载下的调度、复用和任务执行表现，没有被外推成生产性能或真实用户成功率。

#### 追问链一：工作流 P95 从 120.5ms 降到 33.6ms，怎么测的？

> 测试机器是 Apple M2、八个逻辑 CPU、16 GiB 内存，JDK 17。使用真实 WorkflowEngine，每个 run 包含四个彼此独立的节点，每个固定等待 25ms，再做结果汇聚。
>
> 对照组把四个节点串行连接，实验组采用并行扇出汇聚。两组是同一个引擎、相同的计算内容，改变的是依赖图形。分别测一个、四个、十二个并发 run；每个配置每轮预热十二次、测量四十八次，交替执行三轮，所以每组有一百四十四个测量样本。
>
> 简历里的 P95 来自并发为一的配置。计时从提交之前到观察终态并核对输出，包含验证、排队、节点执行及观察开销。全部六种配置共有八百六十四个测量 run，都通过了输出校验。

**第二层：P95 怎么算？是不是挑了最好的一轮？**

> 三轮的测量样本合并排序，预热不计入，采用最近秩：取第 ceil(0.95×N) 个样本。每组 N 为一百四十四，对应第一百三十七个。报告保留三轮和逐 run 数据，没有挑最好的一轮，也没有把三轮 P95 再求平均。

**第三层：并发越高，收益也越大吗？这能证明线程池修复提速吗？**

> 实测没有。并发到四和十二时，四个 worker 趋于饱和，两组吞吐接近，并行图的 P95 反而更高。因此简历保留了独立节点、并发为一的条件。
>
> 这组实验比较同一引擎的两种图形，说明低负载下独立节点并行可以缩短关键路径。线程池分离解决等待资源循环，是另一个由并发回归验证的问题；不能把图形对照写成历史代码修复的性能提升，也不能直接换算为 HTTP QPS 或真实模型吞吐。

#### 追问链二：缓存调用减少 80%，是不是人为构造的？

> 重复率确实是预设条件：二十个不同问题，每个重复五遍，共一百次请求，其中八十次是重复请求。
>
> 正式测量前，缓存关闭和开启两种模式各单独预热一百次，排除于统计。正式测量各做三轮，每轮使用新缓存和计数器，从冷缓存开始。使用真实 RagChatService、检索和缓存，Embedding 与生成是带固定等待的确定性计数桩。每轮关闭缓存时，这两类调用各一百次，开启后各二十次；同时逐条比较完整答案和来源，保持一致。
>
> 因此这个数字表示固定重复负载下，实际执行路径确实跳过了调用。它不是实际用户命中率，也没有用来推导真实费用节省或生产延迟。

**第二层：重复率都定成 80% 了，这个实验还有什么价值？**

> 重复率是输入条件，是否跳过调用是被测行为。例如实现如果先做 Embedding 再查精确缓存，重复问题仍然会产生向量化调用；如果命中后继续生成，也不会得到相应的调用减少。计数器和完整答案比较能验证缓存接入真实问答路径后的行为，而不只是验证 Map 能读写。

**第三层：为什么不直接写缓存让 P95 大幅下降？**

> 合并三轮后，关闭和开启缓存的 P95 分别约为 27.090ms 和 26.921ms，几乎没有变化。因为仍有百分之二十的请求走未命中路径，第九十五百分位仍落在慢路径。命中让 P50 变化很大，但这个实验不支持尾延迟显著改善，所以简历优先使用调用计数。

#### 追问链三：Agent 的 18/20 是怎么判断的？

> 调用模型前固定了二十道题：八道计算、四道查询、四道批准写入、四道拒绝写入。通过真实 qwen-plus 和项目网关执行，每题独立业务存储，只运行一次。审批决定由固定外部策略提供，代替人工点击，不由模型自己授权。
>
> 判定同时检查工具调用、参数、实际业务记录和最终答案中的指定数值、ID 或拒绝说明。最终严格通过十八题，总共六十二次模型调用，平均每题 3.10 次，包含规划调用。脚本没有在失败后重跑到通过，也没有根据模型输出修改金标。

**第二层：两道失败是什么？不是二十个 run 都 SUCCEEDED 了吗？**

> 两道写入题实际已经获得批准并创建成功，模型随后却调用了不存在的 wait_for_approval。引擎将未注册错误回填，最终运行状态虽然是 SUCCEEDED，但预设标准要求不能出现未知工具，因此仍然判失败并保留完整轨迹。只看终态就会得到二十题全部成功，掩盖模型对审批过程的误解。

**第三层：这个 90% 能代表实际 Agent 效果吗？参数零错误又怎么算？**

> 只能代表这组固定样本。题目明确指定工具，规模只有二十题，单模型各运行一次，答案用规则判定，所以不能证明开放任务的自主工具选择或泛化效果。
>
> 参数错误率只统计已注册工具调用，本次为零除以二十；另有两次未知工具名，在全部二十二次提出的调用中单列。不能把参数零错误改写成工具调用零错误。模型用量另读响应里的 usage，不用运行时的字符估算代替真实 Token。

#### 收尾：面试官要看原始数据，怎么回答？

> 可以。仓库里有实验入口、固定任务、逐次样本和汇总报告，可以沿相同配置复跑。工作流和缓存用本地受控依赖，真实 Agent 实验需要配置模型 Key；报告会把两类结果分开。

| 证据 | 实验入口 | 原始记录 |
|---|---|---|
| 工作流 | [WorkflowBenchmark](../../aihub-rag/src/test/java/com/aihub/rag/workflow/WorkflowBenchmark.java) | [逐 run 与汇总](../evaluation/runs/2026-11-29-local/workflow.json) |
| 缓存 | [RagCacheBenchmark](../../aihub-rag/src/test/java/com/aihub/rag/chat/RagCacheBenchmark.java) | [逐请求、调用增量及汇总](../evaluation/runs/2026-11-29-local/cache.json) |
| Agent | [RuntimeQualityEval](../../aihub-rag/src/test/java/com/aihub/rag/runtime/RuntimeQualityEval.java) · [固定任务与标准](../evaluation/agent-tasks.json) | [逐题输入输出、失败与 usage](../evaluation/runs/2026-11-29-agent/agent.json) |

环境、完整对照与复现命令见 [量化实验报告](../evaluation/README.md)，统一运行入口是 [run-resume-benchmarks.py](../../scripts/run-resume-benchmarks.py)。面试前按实际参与程度表述，亲手复跑并理解对照对象、统计分母和失败标准。


<a id="references"></a>
## 12. 参考资料

源码是本项目实现事实的依据；以下资料用于校对通用原理和协议，不代表本项目已实现对应产品的全部能力。

- [JDK Future：取消、等待与内存可见性](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/util/concurrent/Future.html)
- [Oracle 虚拟线程：适用负载与并发控制](https://docs.oracle.com/en/java/javase/21/core/virtual-threads.html)
- [Redis Lua：脚本执行与原子性](https://redis.io/docs/latest/develop/programmability/eval-intro/)
- [Elastic RRF：按名次融合](https://www.elastic.co/docs/reference/elasticsearch/rest-apis/reciprocal-rank-fusion)
- [MCP 2025-03-26 传输规范](https://modelcontextprotocol.io/specification/2025-03-26/basic/transports)
- [MCP Java SDK：现代与历史协议实现](https://java.sdk.modelcontextprotocol.io/v2.2.0/)
- [RFC 9110：Retry-After](https://www.rfc-editor.org/rfc/rfc9110.html#name-retry-after)
- [Anthropic：Agent 评测方法](https://www.anthropic.com/research/demystifying-evals-for-ai-agents)
- [Harvard：简历写作与 JD 关键词](https://careerservices.fas.harvard.edu/resources/create-a-strong-resume/)

MCP 标准会演进；项目硬编码版本与当前规范不是同一件事。阅读协议时先固定目标版本，再检查客户端和服务端的互操作行为。

<a id="runtime"></a>
## 13. Agent Runtime 与写入可靠性：两版简历的共同主线

> 本章按 2026-11-29、提交 `6bb7f7c` 核对。只描述已经存在的 Runtime、M1 第一批写入可靠性与测试证据。步骤重试、补偿、跨 run 记忆及完整分布式运行时仍在后续范围。

### 13.1 两版简历怎样使用这一章

| 简历条目 | 本章入口 | 主讲的工程问题 |
|---|---|---|
| 高性能后端版：崩溃恢复与写入幂等 | [写入可靠性](#runtime-reliability) | 外部写入与本地检查点无法原子提交，恢复时如何避免重复效果。 |
| Agent 工程版：运行状态与执行控制 | [运行控制](#runtime-control) | 一次任务怎样变成可查询、可暂停、可恢复、有预算的执行记录。 |
| Agent 工程版：工具协议与并行执行 | [工具编排](#runtime-tools) | 并行计算与串行提交如何配合，完整 tool batch 怎样进入下一轮模型。 |
| Agent 工程版：审批与未知结果恢复 | [写入可靠性](#runtime-reliability) | 审批授权怎样先于调用保存，结果未知为什么不能当成普通失败。 |

**STAR 主线。**场景是 Agent 调用有副作用工具，进程可能在任意检查点之间退出；任务是让调用身份、授权和恢复语义可检查；行动是引入运行状态、调用意图、业务幂等键与结果核实；结果由精确故障注入、磁盘重新加载及 HTTP 用例证明。这里的“高性能后端”讲资源与状态管理的设计，尚无压测结果支持生产吞吐承诺。

**约两分钟逐字稿：**

> 我把项目的 Agent 能力从同步方法循环推进到了运行时。现在一次任务有 runId、计划、消息轨迹、预算和状态，HTTP 提交后可以查询执行进度、审批工具调用，并在进程重启后从检查点继续。
>
> 其中我最重视的是写工具的恢复边界。例如工单已经创建，但保存执行结果时进程退出，如果只从上一份消息重新调用，就可能创建两张工单。因此我用运行 ID 和工具调用 ID 生成稳定幂等键，调用前先保存执行意图，调用后保存确认结果。
>
> 重启发现有意图但没有结果时，我把它标为结果未知，暂停后续模型决策。恢复优先通过工具的只读查询确认原结果；查不到就保留未知，由人工核实，不能把查不到当成确定没执行。确认结果以后，先按原顺序补齐整批 tool 消息，再允许请求模型。
>
> 审批也沿着这个边界处理。授权决定先保存，部分审批重启后保留未批准项，已经完成的调用不重复执行。即使用户取消运行，未知写入仍然允许补充核实事实，但不会因此恢复执行。
>
> 我用真实文件快照和脚本化模型注入保存前、保存后的故障，验证无授权不执行、未知结果不重放、旧批次不半填。当前文件存储没有 WAL 和多实例租约，示例工单存储仍是内存，所以我把保证限定在已提交检查点的恢复与工具声明的业务幂等边界内。

<a id="runtime-control"></a>

### 13.2 运行状态与执行控制

#### 13.2.1 从方法调用到运行记录

`POST /v1/agent/chat` 是原有同步入口；新的 `POST /v1/runtime/runs` 创建 `AgentRun` 后异步推进，返回 `202 + RunView`。新能力集中在 Runtime，不应把它和旧入口的行为混为一谈。

核心代码：[AgentRun](../../aihub-rag/src/main/java/com/aihub/rag/runtime/AgentRun.java#L25)、[RunState](../../aihub-rag/src/main/java/com/aihub/rag/runtime/RunState.java)、[RuntimeController](../../aihub-rag/src/main/java/com/aihub/rag/runtime/RuntimeController.java#L86)、[RunView](../../aihub-rag/src/main/java/com/aihub/rag/runtime/RunView.java#L12)。

| 内容 | 当前实现 |
|---|---|
| 身份与消息 | `id/kbId/question/conversationId`，以及持久化的 `messages`。每次 submit 建立新消息；conversationId 目前只是元数据，不会自动加载旧 run 记忆。 |
| 计划 | `plan` 保存最多五步，当前步骤通过 `PlanStep` 的 pending 状态查找。 |
| 工具进度 | `pendingApprovals` 保存尚未处理的审批；`pendingResults` 保存尚未整批回填的结果；`toolExecutions` 保存意图与确认结果。 |
| 预算 | 模型调用数、工具调用数、估算 token 与墙钟耗时。 |
| 观察 | 当前状态、答案、错误、运行事件与时间。RunView 隐藏完整 messages，但返回核实未知调用所需的参数和幂等键。 |
| 互斥 | 每 run 一把不持久化的 `ReentrantLock`，重载后重新创建；这只约束单 JVM 的驱动。 |

主状态是 `QUEUED → PLANNING → ACTING`，正常完成为 `SUCCEEDED`，确定执行异常可进入 `FAILED`，用户取消为 `CANCELLED`，预算耗尽为 `EXPIRED`。需要审批时进入 `WAITING_APPROVAL`；进程恢复或检查点异常可能进入 `INTERRUPTED`；未确认写入进入 `NEEDS_RECONCILE`。

`transition` 本身只是修改状态和时间，不负责验证全部合法转换，也不自动写磁盘；操作入口与驱动控制条件，`checkpoint` 负责保存。准确的说法是“状态转换由运行时集中控制并在关键边界保存检查点”。

#### 13.2.2 单一驱动与计划的真实作用

`AgentRuntime` 使用四个 driver 线程和四个 tool worker 线程。驱动拿住 run.lock，解析一次工具集合，再循环执行 step；审批和恢复使用 tryLock，拿不到锁立即报状态冲突，取消则尝试等待最多 300ms，失败时保留取消标记，由驱动在下一边界处理。模型调用期间持锁，因此取消不保证立即停止远端生成。

下面是 [AgentRuntime.step](../../aihub-rag/src/main/java/com/aihub/rag/runtime/AgentRuntime.java#L363) 的源码节选：

```java
if (state.terminal() || state == RunState.WAITING_APPROVAL || state == RunState.INTERRUPTED
        || state == RunState.NEEDS_RECONCILE) {
    return false;
}
// 恢复必须先补齐旧批次；预算收尾和下一轮模型都不能跨过未配对调用。
if (!unresolvedCalls(run).isEmpty()) {
    return restoreBatch(run, available);
}
if (run.plan == null) {
    return planning(run);
}
return acting(run, available);
```

控制权在这一个入口中：未处理的旧批次优先于规划、预算收尾和下一轮模型。这不仅是恢复优化，也是协议约束。

规划器要求模型返回 steps JSON，解析失败退化为一个步骤，最多保留五步；执行请求临时注入当前步骤提示，不把这条提示落进历史 messages。计划目前是**软提示和进度展示**：模型可以选择其他工具，`markStepDone` 按工具名匹配待处理步骤，工具失败或拒绝结果也可能推进显示进度。它不能证明步骤的业务目标完成，也没有重规划、Reflection 或基于证据的完成判定。

#### 13.2.3 四维预算怎样解释

[RuntimeSettings](../../aihub-rag/src/main/java/com/aihub/rag/runtime/RuntimeSettings.java) 默认是模型调用 8 次、工具调用 8 次、估算 token 16000、总时长 120000ms。`acting` 在下一轮模型请求前检查；规划请求计入计数，但不会先经过同一处预算检查。审批执行和旧批次恢复也不是逐工具硬预留额度。

预算耗尽时去掉 tools 再尝试一次收尾，随后写 `EXPIRED`；收尾失败会留下 error，不能声称一定有最终答案。因此预算是检查点上的受控限制，不是绝不超过的账单配额：一批工具可能超过工具数上限，收尾还会增加一次模型调用。token 用序列化字符数除以四粗估，不能解释为 tokenizer 精确计算。总时长基于墙钟且检查发生在边界，不是对正在运行的每个远端请求施加硬截止时间。

Runtime 目前全量重发本 run 的 messages，**没有套用 W7 的十四条消息窗口，也没有摘要压缩或跨 run 长期记忆**。简历中“运行控制”应对应状态、计划与预算，不应把旧 ConversationStore 的裁剪写成 Runtime 已实现能力。

<a id="runtime-tools"></a>

### 13.3 工具协议与并行执行

#### 13.3.1 工具接口、来源与真实安全边界

[RuntimeTool](../../aihub-rag/src/main/java/com/aihub/rag/runtime/RuntimeTool.java) 暴露 `spec/execute/recoverResult`；[ToolRegistry](../../aihub-rag/src/main/java/com/aihub/rag/runtime/ToolRegistry.java) 合并来源工具和内置工具，来源优先、内置兜底。一次 drive 内使用同一份工具表，后续 drive 或审批重新解析，因此工具来源和审批策略可能变化。

`ToolSpec` 包含工具名、说明、参数 JSON Schema 和副作用标记。当前会解析参数 JSON，并由具体工具校验业务字段；未实现通用 JSON Schema validator。工具声明 schema 不等于运行时完整验证了 schema。

MCP 由 [McpToolSource](../../aihub-rag/src/main/java/com/aihub/rag/runtime/tools/McpToolSource.java#L49) 适配到 RuntimeTool，协议握手与调用仍由 McpClient 处理。当前适配器把远端工具的 sideEffect 标为 false，未知远端写工具需要在 `approvalTools` 中配置审批；不能声称能自动识别所有 MCP 副作用。适配器目前也没有把 ToolContext 的幂等键自动转成 MCP 参数，不能据此宣称所有远端工具都支持幂等写入。

#### 13.3.2 并行计算，集中提交

一轮 assistant 返回多个 tool_calls 时，先检查 ID 非空、批内唯一，而且不与整个 run 历史调用复用；被拒绝的 ID 也在历史范围。assistant 消息原样进入 messages。

没有调用需要审批时，driver 先逐项保存 intent，然后按配置将 invoke 提交给 worker；worker 只返回 `ToolOutcome`，不直接追加消息或保存 AgentRun。driver 按调用顺序等待结果、保存确认记录，最后回填整批消息。它能并行独立工具调用，但没有解析工具之间的参数依赖，也不是异步完成一个就立即追加一个消息。

源码入口：[executeBatch](../../aihub-rag/src/main/java/com/aihub/rag/runtime/AgentRuntime.java#L500)、[materializeBatch](../../aihub-rag/src/main/java/com/aihub/rag/runtime/AgentRuntime.java#L812)。整批回填的关键节选是：

```java
List<Map<String, Object>> calls = unresolvedCalls(run);
if (calls.stream().anyMatch(call -> !run.pendingResults.containsKey(callId(call)))) {
    throw new IllegalStateException("工具批次结果尚未完整，禁止回填半批消息");
}
for (Map<String, Object> call : calls) {
    String result = run.pendingResults.get(callId(call));
    run.messages.add(toolMessage(call, result));
    run.markStepDone(callName(call));
    run.event("tool_result", callName(call) + " -> " + preview(result));
}
run.pendingResults.clear();
```

`toolMessage` 用原始 call ID 设置 `tool_call_id`。这里保持的是调用与结果的对应关系，以及当前实现选择的原调用顺序。检查点允许保留“assistant 已请求、工具仍待处理”的挂起批次；不应把它直接发给下一次模型请求。真正的协议不变量是：**任何进入下一轮模型的批次已经完整回填**。

#### 13.3.3 审批挂起与模型流式输出

一批中只要有一个调用需要审批，就把整批 ID 放进 pendingApprovals，保存 WAITING_APPROVAL。初次挂起之前整批都不执行；之后人工可以逐个处理，已批准的调用会立即执行，结果暂存在 pendingResults。所有项处理完才回填 tool 消息。这不是所有调用全部批准后才开始执行，也不提供“后续拒绝撤销之前已批准写入”的事务语义。

Runtime 的模型请求是 `stream=false`。SSE 输出的是运行、审批、工具和核实事件，不是模型逐 token 的实时正文。事件跟随 run 快照保存，`after/Last-Event-ID` 可重读已保存事件；没有独立可靠消息日志，也不保证未落盘事件在崩溃后仍存在。

<a id="runtime-reliability"></a>

### 13.4 崩溃恢复、审批与写入幂等

#### 13.4.1 难点是两个系统之间的未知窗口

业务工具完成写入，与运行时保存结果，是两个独立动作。没有共同事务时，调用返回失败或本地保存失败，都不能证明业务没有生效。M1 第一批采用“持久化意图—调用—确认结果”的顺序，把无法判断的窗口显式保留下来。

```text
接收模型调用 → 验证 call ID → 人工授权（若需要）
    → 保存 INTENT + 调用身份/参数/幂等键
    → execute
    → 保存 RESULT ──整批齐全──→ 回填 tool 消息 → 保存检查点 → 下一轮模型
        └─ 写入结果不能确认 ──→ UNKNOWN / NEEDS_RECONCILE
                                  → 只读核实或人工提交已核查事实
```

执行记录 [ToolExecution](../../aihub-rag/src/main/java/com/aihub/rag/runtime/ToolExecution.java) 保存 `toolCallId/toolName/arguments/idempotencyKey/sideEffect/status/result`。INTENT 表示已准备调用，RESULT 表示有已确认结果，UNKNOWN 表示执行结果仍不确定。记录里的 sideEffect 采用当前审批判定，因而也覆盖被配置为需要审批的只读工具，是保守的恢复分类。

#### 13.4.2 幂等键的身份与业务实现

[ToolContext.forCall](../../aihub-rag/src/main/java/com/aihub/rag/runtime/ToolContext.java#L21) 使用 `SHA-256(runId + "\0" + toolCallId)` 生成键。分隔符明确两个身份字段的边界；模型参数不能覆盖此键。相同 run/call 得到相同键，不同 call 即使参数相同也代表不同调用。它不是按自然语言意图或参数内容做语义去重。

[TicketStore.create](../../aihub-rag/src/main/java/com/aihub/rag/runtime/tools/TicketStore.java#L40) 用 ConcurrentHashMap.computeIfAbsent 按 key 原子创建并记录标准化参数；已存在时检查参数一致，避免同一个 key 被挪用到另一项操作。[CreateTicketTool](../../aihub-rag/src/main/java/com/aihub/rag/runtime/tools/CreateTicketTool.java#L49) 在创建和核实时共用参数归一化逻辑；`recoverResult` 只查询既有记录，不调用 create。

这里的保证有严格范围：TicketStore 仍是内存，去重表和工单一起随进程丢失。测试重建 Runtime 与 FileRunStore、但保留独立业务存储，用来模拟业务系统仍保有写入事实；不能把这种夹具解释为同一个 Java 进程重启后内存工单还在。真正重新启动全部应用后，查不到内存记录时只能保留 UNKNOWN。未来持久化业务存储需要以唯一约束和业务事务共同保证 key 与结果，不能仅持久化 Runtime 的 key 就宣称实现外部 exactly-once。

#### 13.4.3 保存异常与工具异常必须分开

[prepareIntent](../../aihub-rag/src/main/java/com/aihub/rag/runtime/AgentRuntime.java#L540) 在 driver 内写 ToolExecution、计数和 tool_intent 事件，再 checkpoint；只有这个调用成功返回才进入 execute。参数 JSON 解析失败发生在调用前，可保存确定的失败结果；写工具执行中抛异常则保守标记 unknown，因为它可能已经写入后才断连。

[acceptOutcome](../../aihub-rag/src/main/java/com/aihub/rag/runtime/AgentRuntime.java#L591) 保存确认结果。如果 checkpoint 失败，会撤回当前内存中未能确认落盘的结果，暂停运行。`CheckpointFailure` 在 driver 中单独捕获，停止推进，不再次写 FAILED 覆盖磁盘证据。这样同时覆盖“替换前失败”和“替换已完成但调用方收到异常”两种情况；重建 store 后应以实际已提交快照为准。

intent 是随快照提交的记录，不是独立 WAL。FileRunStore 使用 `id.json.tmp → id.json` 原子替换，不支持时降级普通替换；没有逐事件 fsync、跨文件事务、多实例锁或租约。准确承诺是从最后成功提交的快照恢复，不是所有断电点都不丢失数据。

#### 13.4.4 恢复顺序与部分审批

[recover](../../aihub-rag/src/main/java/com/aihub/rag/runtime/AgentRuntime.java#L117) 扫描所有非终态，包含 WAITING_APPROVAL：存在未确认写入进入 NEEDS_RECONCILE；只有尚未处理审批的批次继续等待；其余中断运行标记 INTERRUPTED。启动扫描本身不执行工具。

用户显式 resume 后，[restoreBatch](../../aihub-rag/src/main/java/com/aihub/rag/runtime/AgentRuntime.java#L620) 先处理最后一个未回填批次：

1. 已有 RESULT：复用结果，移除对应已处理审批，不再执行、不增加核实调用的 toolCalls。
2. 已拒绝结果或仍待审批：保留原决定，不因恢复跳过人工授权。
3. 旧意图是只读，但当前工具或配置要求审批：重新进入待审批，旧宽松策略不能绕过新要求。
4. 未确认写入：只调用工具的 recoverResult。返回空值表示无法确认，不表示确定没执行；继续 NEEDS_RECONCILE。
5. 确认可安全重读的未完成只读调用：允许重新执行。
6. 仍有未知写入就暂停；仍有待审批项则回 WAITING_APPROVAL；只有全部有结果才回填整批并继续。

人工 `POST /runs/{id}/reconcile` 提交已核查结果，依赖当前 API 认证和操作人的真实核查，不自动审计外部业务。相同结果重提幂等，不允许覆盖已确认记录。记录事实后仍需显式 resume。取消后的未知调用也允许补充事实，但保持 CANCELLED，不启动模型或新写入。

#### 13.4.5 崩溃点与恢复决策

| 崩溃或故障点 | 可读到的证据 | 正确动作 |
|---|---|---|
| intent 保存前失败 | 原待审批快照，没有新 intent | 本次工具绝不执行；不能用保存异常生成“工具已失败”的模型结果。 |
| intent 已保存，尚未调用 | 有 intent、无 result | 无法从快照区分是否调用过，保守 UNKNOWN，不自动写入。 |
| 业务已写，结果未保存 | 有 intent、业务可能有原记录 | 按幂等键只读查原结果；查不到仍待人工。 |
| result 已提交，调用方收到保存异常 | 新磁盘快照可能有 RESULT | 重新加载确认结果后复用，不用通用 FAILED 覆盖。 |
| 全部结果已存，尚未回填消息 | 多条 RESULT、无整批 tool 消息 | 仅补齐整批，保存后再请求模型，不重复业务操作。 |
| 两项审批只处理了第二项 | 第二项结果、第一项待审批 | 保留第一项授权要求；最终仍按第一、第二项顺序回填。 |
| 取消时有未知写入 | CANCELLED 与未确认调用记录 | 允许补充已核查事实，运行保持取消。 |

### 13.5 分层追问与详细参考回答

#### 追问链一：运行时究竟比 while 循环多了什么

**第一层：你不还是在循环调用模型吗？**

> 执行机制确实仍然是循环，关键变化是执行事实不再只存在于方法栈。一次任务有稳定身份、可保存的轨迹、审批和预算状态，并由一个驱动入口决定是否推进。调用方能够在 HTTP 返回之后查询、核实和恢复。它还不等于完整生产运行时，但已经把执行生命周期变成了显式合同。

**第二层：计划是否真正约束执行顺序？**

> 当前是软计划。模型先生成步骤，我把当前步骤提示注入请求，并按工具名更新展示进度；它不会阻止模型选择其他工具。步骤显示 done 也不代表业务目标已验证完成。要做严格 plan-and-execute，需要明确步骤输入输出、成功证据和偏离处理，这些尚未实现，所以简历写“显式计划与进度”，不写“自主重规划”。

**第三层：同一个 conversationId 能跨 run 延续记忆吗？**

> 目前不行。Runtime submit 总是新建系统和用户消息，conversationId 被保存为元数据；旧同步 Agent 的 ConversationStore 不会自动注入 Runtime。当前持久化的是一个 run 的轨迹，不是跨 run 记忆系统。这个区别必须与前面 W7 轮次裁剪分开讲。

#### 追问链二：预算为什么不是硬上限

**第一层：你有四维预算，为什么仍可能超额？**

> 检查在 acting 的边界上，不是每次远端请求之前原子预留。规划、同轮多工具、审批以及一次收尾都影响实际消耗。token 又只是字符近似，因此它提供受控停止机制，而不承担精确计费。若承诺硬配额，需要统一所有调用入口的预留、结算和取消语义；当前没有这个承诺。

**第二层：EXPIRED 和 FAILED 有什么区别？**

> EXPIRED 表示运行达到配置预算，属于执行控制结束；FAILED 表示确定的运行异常。这样统计不会把预算策略与程序错误混在一起。未知写入又是第三类，必须进入 NEEDS_RECONCILE，不能用 FAILED 或预算收尾跳过它。旧批次未配对时，运行时先恢复批次，尚不能直接请求模型总结。

**第三层：到总时长就能立即停止吗？**

> 不能。当前时长在步骤边界检查，模型和工具仍可能在阻塞调用中。取消也是边界生效，不保证撤销已发出的远端请求。它控制继续推进，而不是提供远端强制终止；如果业务要求硬截止，需要在具体 HTTP 与工具边界落实取消和超时。

#### 追问链三：并行工具与协议完整性

**第一层：既然工具能并行，为什么结果还按原顺序提交？**

> 计算并行与消息提交顺序是两个问题。worker 返回结果，driver 保存执行事实，然后按原调用列表构造 tool_call_id 对应的结果。这样观察和重放顺序稳定，也避免并发修改消息集合。最重要的不变量是每项都有匹配结果；固定原序是当前实现选择，不应解释成所有协议都强制结果按这一顺序到达。

**第二层：工具 B 需要工具 A 的结果怎么办？**

> 当前平坦 tool_calls 没有依赖图分析，默认一批调用可独立执行。如果 B 依赖 A，应由模型下一轮在拿到 A 结果后再调用 B，或者使用已定义的工作流。当前不能把“同轮并行”写成“自动解析依赖 DAG”；那是另一项需要单独验证的能力。

**第三层：SSE 是模型生成过程的 token 流吗？**

> Runtime 是运行事件流，模型请求仍然是非流式的。可以看到计划、工具、审批和核实事件，但不会逐 token 输出模型答案。网关与普通 RAG 有自己的流式链路，不能把那条链路的能力直接算到 Runtime 入口上。

#### 追问链四：审批为什么按整批挂起

**第一层：只审批写工具不就够了吗，为什么只读项也挂起？**

> 当前选择先把整批挂起，避免审批尚未展示时其他项已经执行，并保持一批调用的处理入口清楚。随后按项审批或拒绝，结果暂存在 pendingResults，最后统一回填。这个策略保守且容易验证，但会让本可独立执行的只读项等待，属于当前实现的效率取舍。

**第二层：是不是全部通过后才执行，任意拒绝就全部撤销？**

> 不是。初次挂起时整批未执行；人工之后批准一项，它就可以立即执行，只是消息尚未整批回填。后面的拒绝不能撤销之前已批准的业务效果。当前没有补偿动作或事务回滚，审批和消息批次完整性必须分开说明。

**第三层：批准第二项后崩溃，第一项还没批准，怎样恢复？**

> 第二项有 RESULT 就复用；只有 intent 就先核实，绝不再执行。第一项仍在 pendingApprovals，恢复不能替它授权。全部处理完后，根据最初 assistant 的调用顺序构造第一、第二项消息。对应的部分审批恢复测试检查了未授权项保留、已完成项不重复和回填顺序。

#### 追问链五：幂等键与 exactly-once

**第一层：为什么用 runId 和 toolCallId，不直接对参数求 hash？**

> 参数相同不等于同一次操作，用户可能确实要创建两条相同记录。调用身份需要在恢复时稳定，但不同操作仍然独立，所以以 runId 和 callId 生成键。模型不能提供这个键；调用 ID 必须非空且在 run 历史唯一，否则相同键可能绑定不同操作。

**第二层：同 key 换了参数怎么办？**

> 业务侧保存首次标准化参数，后续复用先比较参数，不一致直接拒绝。当前 TicketStore 在同一 JVM 内用 computeIfAbsent 按键创建，CreateTicketTool 的执行与查询共用归一化逻辑。若换成数据库，创建效果和 key 绑定应处于同一事务，并配唯一约束，不能做先查再无保护地插入。

**第三层：所以你实现了 exactly-once？**

> 没有。Runtime 能持久化调用身份与已确认结果，业务工具提供其边界内的幂等；外部系统如果不支持这个键，Runtime 无法凭空保证它只写一次。当前内存工单连跨重启去重都不支持。因此我承诺未知时不静默重放、已确认结果可复用，而不是承诺所有副作用恰好一次。

#### 追问链六：未知结果为什么不能当失败

**第一层：工具抛异常，直接让模型重试为什么危险？**

> 异常可能发生在业务提交之后，例如工单已经保存，但响应连接断了。把异常变成“确定失败”会鼓励模型再次创建。当前写工具异常进入 UNKNOWN，暂停下一轮决策；只有可以确认尚未调用的 JSON 参数解析失败，才直接形成确定的失败结果。

**第二层：recoverResult 查不到，为什么不再次执行？**

> 查不到可能是查询暂时不可用、业务记录未暴露、适配器没有实现查询，或示例内存存储已经丢失。空结果的契约是无法确认，不是确定没写过。没有更强证据时保持 UNKNOWN，由人工核实业务系统。可用性有所牺牲，但比静默产生第二次写入更符合当前约束。

**第三层：如果连结果快照都保存失败呢？**

> 保存异常不一定代表磁盘没有提交，可能原子替换已完成后才向调用者报错。因此运行时把它归为检查点故障，停止执行，不再写通用 FAILED 覆盖原凭证。恢复时重新读取磁盘：若已有 RESULT 就复用，否则依据 intent 核实。测试分别注入替换前和替换后的异常，验证这两个分支。

#### 追问链七：取消、人工核实与策略变化

**第一层：用户取消以后，未知写入还管不管？**

> 取消控制未来执行，不代表过去的副作用消失。当前允许给 CANCELLED 中的未知调用补充已核查结果，但保持取消终态，不调模型、不执行工具，也不会隐式 resume。这样既尊重取消，又给已发生效果保留事实记录出口。

**第二层：人工随便写一个 result 就算核实了吗？**

> 接口依赖原来的认证边界和操作人的真实核查，当前没有外部自动审计。它记录“操作人提交的已核查事实”，不能宣称 API 自己证明了远端成功。同结果重复提交幂等，不同结果不能覆盖已确认记录；需要更高可信度的业务，应接入权威查询或可验证凭证，那是后续工作。

**第三层：重启后审批策略变严格，旧运行会不会绕过？**

> 恢复时会同时看旧记录和当前工具要求。旧意图为只读，但当前配置要求审批，就先重新挂起，不走自动重读分支。当前有 changedApprovalPolicyCannotBeBypassedOnResume 用例验证恢复前执行次数为零。反过来，旧写入即使当前策略放宽，也继续按旧的未知写入核实，不靠放宽策略把未知变成可重放。

#### 追问链八：文件检查点与测试证明范围

**第一层：你的 intent log 是 WAL 吗？**

> 不是。intent 作为 ToolExecution 和事件随整个 run JSON 快照保存，成功保存先于调用；没有独立追加日志和逐条 fsync。临时文件替换主要防止普通写入过程中留下半截目标 JSON，文件系统不支持原子替换时还有降级路径。因此它支持已提交快照上的进程恢复，不提供完整数据库级持久性承诺。

**第二层：测试“重启”有没有真的重建业务存储？**

> 测试重建了 FileRunStore 和 AgentRuntime，从磁盘读取新的 AgentRun，而业务记录用独立存储保留，模拟远端系统仍保存写入事实。示例 TicketStore 本身是内存；把它也重建后，不能再证明原记录存在，只能停在 UNKNOWN。这个区别是结果查询测试的证据边界，不能省略。

**第三层：这些测试能说明模型会正确完成任务吗？**

> 不能。脚本化 ChatModel 和本地 HTTP 模型桩让异常位置可控，证明的是运行状态、调用协议和恢复决策。这些故障测试不能证明真实模型任务质量；本轮另有 20 题指定工具的真实 Qwen 评测，严格通过 18/20、未知工具调用 2 次，耗时和响应 usage 单独记录。运行时正确性和模型选择质量是两个证据层，简历里应分别表达。

### 13.6 源码与测试复习清单

优先读 `AgentRuntime.step → acting → prepareIntent/invoke/acceptOutcome → restoreBatch → materializeBatch`，再读 `ToolContext/ToolExecution` 和 `TicketStore`。这条顺序能够把“运行控制—工具协议—写入可靠性”串成一个控制路径。

| 测试位置 | 重点用例与证明内容 |
|---|---|
| [AgentRuntimeTest](../../aihub-rag/src/test/java/com/aihub/rag/runtime/AgentRuntimeTest.java) | 规划退化、工具顺序与配对、预算收尾、审批和取消、RunView 隐藏消息；共 13 项。 |
| [RunStoreRecoveryTest](../../aihub-rag/src/test/java/com/aihub/rag/runtime/RunStoreRecoveryTest.java) | 快照往返、新 store 重新加载、中断恢复和终态保留；共 4 项。 |
| [RuntimeIdempotencyTest](../../aihub-rag/src/test/java/com/aihub/rag/runtime/RuntimeIdempotencyTest.java) | intent 保存前失败不执行；写成功结果未保存只读核实；结果已提交后异常不覆盖；部分审批重启；未知暂停；策略变严格后重新审批；取消后核实；共 13 项。 |
| [TicketStoreIdempotencyTest](../../aihub-rag/src/test/java/com/aihub/rag/runtime/tools/TicketStoreIdempotencyTest.java) | 同 key 并发只创建一条、异参拒绝、不同 key 独立、只读查询与参数归一化；共 8 项。 |
| [RuntimeReconciliationHttpTest](../../aihub-rag/src/test/java/com/aihub/rag/runtime/RuntimeReconciliationHttpTest.java) | HTTP 未知调用展示、缺参数 400、错状态 409、确认幂等、取消保持终态、显式 resume 和事件读取；共 6 项。 |

故障测试使用真实文件快照，在 `save` 调用前或提交后注入一次异常，再重新加载文件；它比只检查旧内存对象更能支持恢复结论。测试结果证明的是明确场景，不能换算为线上可用率。

**现场回答的范围检查：**当前可以展开讲 Runtime 状态机、Checkpoint、ReentrantLock、ExecutorService/Future、Function Calling、MCP 适配、整批 tool 回填、Human-in-the-loop 审批、幂等键、意图记录、未知结果核实与故障注入。尚未实现的通用步骤重试、Saga 补偿、精确 token 硬预算、完整 schema 校验、跨 run 记忆、多实例租约和外部 exactly-once，应按后续设计回答。

<a id="runtime-evaluation"></a>
### 13.7 真实模型量化：为什么状态成功不等于任务通过

本轮冻结 20 题：计算 8 题、查询 4 题、批准写入 4 题、拒绝写入 4 题。使用真实 qwen-plus 经生产网关客户端执行，每题独立存储，固定外部策略代表审批决定；题目和判定标准不因输出改变，每题只运行一次。此处测 Runtime 核心调用路径，不是 RuntimeController HTTP 压测，也不包含 RAG / MCP 质量。

严格通过 **18/20（90%）**；平均模型调用 **3.10 次**（含规划），耗时 P50 **3.971s**、P95 **9.682s**。20 次已注册工具调用均符合参数标准，但另有 2 次未知工具调用，不能说“工具调用零错误”。62 次模型响应 usage 合计 30196 Token，不用字符估算冒充真实 usage，也不把独立连通性预检纳入任务集。

两个失败是 approve-02 / approve-03：业务记录和批准执行符合条件，模型却随后提出 wait_for_approval，而工具表并没有此工具。引擎将未注册错误回填，最终运行状态均为 SUCCEEDED；预设判定器仍因未知工具判失败。只按终态计成功会得到 20/20，掩盖模型错误，不能事后放宽标准。

**面试官：90% 是真实用户成功率吗？**

> 不是。这是 20 道固定、简单、指定工具题的严格通过率，只跑了一个模型一次；审批由固定外部策略提供，不能代替真实交互或开放任务。判定器只检查指定的数值、ID、拒绝说明和业务记录，不是通用语义裁判。我的贡献是让输入、金标、结果和失败轨迹都能复核。下一步应另建开放任务和审批理解样本，保留本次失败基线后再比较，不能把同一套样本反复调到满分当成泛化。

**追问：两个失败说明运行时审批失效了吗？**

> 没有，实际写入都在批准之后发生，拒绝组四题也没有写入。问题出在模型对完成后审批状态的理解，不能把模型语义错误与执行器越权混为一谈。当前我记录这个缺口，没有为了让分数好看在本轮修改提示词或生产代码。

任务、冻结哈希、逐题输入输出、真实 usage 和完整口径见 [量化实验与原始数据](../evaluation/README.md)。
