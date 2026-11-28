# AIHub 项目讲解与面试逐字稿

> 适用方向：Agent 应用开发为主，Java 后端为基础。
> 编写日期：2026-11-28；源码基线：5ce0a23。
> 使用方式：先练第 2 节开场，再练第 4—7 节四个 STAR，最后由同伴按追问链模拟面试。引用的“当前实现”以源码为准；“后续方案”均未在本次文档工作中实现。

## 阅读导航

1. [简历精简稿与关键词](#resume)
2. [项目开场逐字稿](#opening)
3. [架构、完整请求路径与代码导航](#architecture)
4. [Agent 多轮工具调用一致性](#agent)
5. [工作流并发调度与超时隔离](#workflow)
6. [检索评测可信性](#retrieval)
7. [缓存复用正确性](#cache)
8. [模型网关与 Java 后端追问](#gateway)
9. [综合追问与架构取舍](#cross)
10. [连续模拟面试与现场演示](#mock)
11. [验证证据、已知限制与阅读顺序](#evidence)
12. [参考资料](#references)

### 先统一讲述口径

这是一份个人开源技术项目讲稿。第一人称回答用于说明当前方案和技术取舍；实际面试时，应按自己真实做过、理解过的工作表述贡献，避免把参考回答背成一段不存在的生产事故经历。

| 可以据源码说明 | 需要同时说明的边界 |
|---|---|
| Function Calling 循环、工具失败回填、完整轮次记忆、MCP HTTP 调用 | 真实模型的任务成功率尚未形成公开基线；当前没有多 Agent 协作、长期记忆或 Token 硬预算 |
| DAG 前沿调度、条件分支、有限重试、超时和恢复 | 当前是批次前沿推进；运行记录在内存，恢复仅限本进程 |
| 向量 + BM25 + RRF + Rerank、引用和四模式评测 | 向量为暴力扫描，Lucene 使用内存目录；真实质量表仍待补齐 |
| 精确/语义缓存、TTL、LRU、资料 revision 隔离 | 相似阈值与数字保护属于启发式；未建立强一致读取快照 |
| 网关限流、重试分支、供应商熔断器与备用路由 | 有待补齐的故障治理缺陷见第 8、11 节；没有生产高并发吞吐证明 |
| 92 项单元与 HTTP 集成测试通过 | 本次沿用本轮此前 mvn verify 的结果；模型由本地协议桩替代，不是质量或压测结论 |

仓库现有样例仍包含运维资料和静态巡检工具，它们是演示输入，不是实习或企业落地经历。电商售后只是讨论过的选题，尚未实现。本讲稿以通用技术平台为定位，不把这些样例扩写为真实业务。

<a id="resume"></a>
## 1. 简历精简稿与关键词

### 1.1 推荐投递版本（疑难问题导向，约 14 行）

**AIHub｜个人开源 · Java AI Agent 应用平台** ｜ 2026.11 – 至今
github.com/peiniquliulang123/AIHub
**技术栈：** Java 17、Spring Boot 3、Function Calling / MCP（JSON-RPC 2.0）、RAG、Lucene、Docker Compose。

**项目介绍：** 面向企业知识库的轻量 AI 应用平台：统一模型网关、RAG 问答、DAG 工作流与工具调用 Agent。

**▍Agent 工程化**

- **多轮工具调用协议一致性：** 按消息条数裁剪历史会切出「孤儿 tool 消息」，tool_call_id 失配直接导致上游 400——改为按用户轮次边界裁剪 + system 常驻，工具失败以结果回填让模型自纠错而非抛异常，轮次上限时去掉 tools 强制收尾防死循环烧 token；HTTP 集成测试断言调用与结果严格成对、异常中断后会话可继续。
- **MCP 外部工具接入：** 实现 JSON-RPC 2.0 的 MCP Server/Client 双端（initialize → tools/list → tools/call），工具的 JSON Schema 直接映射为 Function Calling 定义，MCP 独立凭证与主服务隔离；真实 Agent trace 可看到工具选择、参数与单次耗时。
- **记忆窗口的软硬边界：** 窗口裁剪要同时满足「协议完整」与「成本可控」，按条数与按 token 裁剪失效模式不同——采用 system 常驻 + 轮次边界 + 最近 N 条，并明确未做 token 级预算与摘要压缩。

**▍高性能后端**

- **线程池饥饿与超时迟到结果：** DAG 调度最初用同池 `invokeAll` 等待自身子任务，协调线程与节点线程互等造成饥饿；改为协调/执行分池，节点只返回结果、由协调线程校验截止时间（含排队时间）后集中提交状态，超时取消后的迟到结果不得写状态；断点恢复仅复用 SUCCEEDED 节点。并发/超时/恢复回归 12 项通过。
- **限流熔断的边界语义：** 令牌桶按 `apiKey+model` 分桶（容量与速率解耦、允许分钟级突发），Redis Lua 保证 refill+扣减原子、Redis 故障 fail-open；Resilience4j 供应商级熔断，降级链只能在**首字节之前**切换（SSE 一旦转发 chunk 就无法中途换上游），429/5xx 指数退避并尊重 Retry-After。
- **检索评测的可信度：** 自造评测最容易「用同一份数据自我验证」——四模式共用同一组用例与同一份 Query 向量、LLM 合成 QA 时记录 golden chunk、排名窗口 MRR@10 与回答引用条数解耦、披露精排实际生效次数；真实模型 10 条用例 Recall@5=1.0、MRR@10=0.95，并发现四模式指标无差异 → 判定评测集难度不足并给出扩充方案。

**▍Agent Runtime（W9，与 RAG 无关的工程部分）**

- **可恢复的任务执行：** 把「一次 Agent 任务」从方法内 `for` 循环做成持久化运行对象——状态机（QUEUED/PLANNING/ACTING/WAITING_APPROVAL/INTERRUPTED/终态）+ 每步落盘检查点，进程重启后 **resume 从断点继续而不是重跑**；四维预算（模型调用/工具调用/token 估算/墙钟）耗尽时**去掉 tools 强制收尾**并记 `EXPIRED`（与 `FAILED` 区分）；写工具整批挂起等**人工审批**，批准/拒绝都以工具结果回填、审批完按**原调用顺序**回填保证 `tool_call_id` 配对；一轮多工具并行执行但消息按调用序入栈。运行时 21 项 + HTTP 端到端 2 项回归。

**验证：** 92 项单元 + HTTP 集成测试全绿（含本地模型协议桩）、真实模型端到端冒烟通过、Docker Compose 双服务、同源管理台 6 视图。

版面更紧时压成 5 条（Agent 协议一致性 / MCP / DAG 调度 / 限流熔断 / 评测可信度），或把「缓存 anchor 校验」替换「MCP」条以适配后端岗。各条目的完整 STAR 拆解与源码测试映射见第 4-7 节；本文档只承诺已实现、可验证的内容。

### 1.2 关键词如何安排

关键词应来自目标 JD，并且有代码支撑。统一使用可检索的正式名称，中文与英文在首次出现时并列即可。岗位筛选机制并不统一，命中词语不保证通过；有针对性地使用 JD 术语是提高材料匹配度的方法。[Harvard 简历写作建议](https://careerservices.fas.harvard.edu/resources/create-a-strong-resume/)

| 关键词层次 | 可用词 | 放置位置与证明 |
|---|---|---|
| Agent 核心 | AI Agent、LLM、Function Calling、Tool Calling、MCP、JSON-RPC 2.0、上下文管理 | 标题、技术栈和第一条；AgentService、ConversationStore、McpClient |
| 检索与评测 | RAG、Embedding、向量检索、Hybrid Search、BM25、RRF、Rerank、Recall@5、MRR@10、消融实验 | 第三条；RagChatService、RrfMerger、EvalService、EvalMetrics |
| Java 并发 | JUC、ExecutorService、Future、ConcurrentHashMap、线程池、超时控制、DAG | 第二条；WorkflowEngine、WorkflowRun |
| 缓存与协议 | Semantic Cache、TTL、LRU、SSE、HTTP、OpenAI 兼容接口 | 第四条与项目描述；InMemorySemanticCache、各 Controller 和 GatewayChatClient |
| 测试与交付 | JUnit 5、Mockito、HTTP 集成测试、Maven、Docker Compose、GitHub Actions | 技能栏或验证行；测试代码、pom.xml、compose.yaml、CI |
| 网关扩展 | Resilience4j、令牌桶、指数退避、熔断降级、异步计量 | Java 后端 JD 较重时，可用一条替换缓存描述；第 8 节有实现及限制 |

Redis Lua / Lettuce 已有可选限流实现，但默认部署和既有测试不证明多实例 Redis 配额已经验收。可以在深入讨论时说明“已实现可选适配，待部署验证”，主技术栈先保留已经走通的路径。

MySQL、Kafka、Milvus、Elasticsearch、ClickHouse、Kubernetes、Spring AI、LangGraph、虚拟线程、多 Agent、分布式持久化恢复目前不能作为本项目已落地能力填写。CI 使用 JDK 21，不代表 SSE 已改为虚拟线程。Lucene 也不等同于已经接入 Elasticsearch。

### 1.3 后端岗位的可选替换句

如果 JD 更强调 Java 网关，将第四条替换为：

> **模型调用治理：** 基于 Spring MVC / SseEmitter 与 JDK HttpClient 实现 OpenAI 兼容聊天代理，接入 apiKey + model 令牌桶、供应商级 Resilience4j 熔断器和备用模型路由，将重试与切换限定在下游内容输出前，并异步记录调用用量。

这是实现范围描述，不附带“全部 HTTP 错误均计入熔断”“高并发已验证”等承诺。对应追问要能解释第 8.5 节的现存缺口。

<a id="opening"></a>
## 2. 项目开场逐字稿

### 2.1 约 30 秒：先让面试官知道项目是什么

> 我做的项目叫 AIHub，是一个基于 Java 的轻量 AI Agent 应用平台。它把模型调用、知识检索、工具执行和工作流编排串起来。我主要研究三个工程问题：多轮工具调用怎样保持上下文完整，并发执行怎样处理超时和恢复，以及检索方案怎样被可信地评估。目前有完整的本地部署和 92 项自动化测试，真实模型质量和大规模性能数据还在补充。

### 2.2 约 2 分钟：引导面试官进入你的主线

> 我选择做 AIHub，是因为接入模型以后，还有一组需要后端解决的问题。比如模型可以返回工具调用，但应用必须正确执行工具、把结果按调用 ID 回填，并在历史记录过长时保持协议完整。工具失败和轮次耗尽，也需要明确的处理方式。
>
> 我用熟悉的 Java 和 Spring Boot 实现这个平台。整体是两个服务：gateway 负责聊天模型的统一协议与调用治理，rag 服务负责知识库、Agent、工作流、评测和管理台。Embedding 和精排当前直连模型服务，不经过聊天网关。
>
> 我最想展开的是四个点。第一是 Agent 调用一致性：保留完整用户轮次，避免裁剪出孤立的工具结果，并将工具错误回填给模型。第二是工作流调度：协调线程与节点线程分池，节点只返回结果，由协调线程检查截止时间后提交状态。第三是检索评测：让四个模式使用同一组用例，区分回答引用和排名窗口，并记录精排是否真的生效。第四是缓存：精确命中先于向量化，按资料版本隔离，只有完整流才缓存。
>
> 当前结果主要由单元和本地 HTTP 集成测试支撑，包括并发饥饿、超时迟到结果、记忆裁剪和中断流等场景。我还没有用这些测试推导真实模型成功率或生产吞吐。面试时我可以从 Agent 执行循环或工作流并发问题展开。

### 2.3 约 5 分钟：完整技术介绍

> 这个项目的目标，是提供一个能够运行、能够看见执行过程、也能够比较检索方案的 Java AI 应用实现。目标使用者可以是希望搭建和理解 Agent 应用的 Java 开发者。知识库样例用于验证技术链路，我没有把它表述成企业部署或实习成果。
>
> 请求入口在 rag 服务。文档上传后，会依次经过 Tika 解析、结构化切片、批量向量化、向量写入和 Lucene 索引。当前切片按字符控制长度，保留 Markdown 标题路径；它还不是基于 tokenizer 的严格 Token 切分，也没有完善的 PDF 页码或父子块回填。
>
> 问答阶段有向量和 BM25 两条召回路径。BM25 适合精确词，向量用于语义表达。两路分数量纲不同，我用 RRF 按排名融合，再按配置调用 Rerank。精排不可用时回到融合结果。回答带来源片段，但引用存在不等于内容一定得到证据支持，所以后续还需要评估引用正确性。
>
> Agent 在检索之外增加了工具选择能力。我把工具 schema 交给模型，解析返回的 tool_calls，执行工具，再以对应的 tool_call_id 回填。MCP 客户端负责发现和调用知识检索工具；本地统计工具直接在应用内执行。工具失败作为结果进入下一轮，轮次上限触发后去掉 tools 请求收尾。它是有边界的工具调用循环，没有实现多 Agent 或长期自主任务。
>
> 我特别关注上下文裁剪。一个用户问题可能触发多次工具调用，如果按消息条数机械截断，就可能只留下工具结果。我改为从用户轮次边界裁剪，并保留 system 消息。这里的窗口是软消息限制，没有解决 Token 超长和同会话并发覆盖，都是可以继续演进的点。
>
> 对步骤已确定的任务，平台提供 DSL 工作流。它先做节点、边、变量引用和无环校验，然后按就绪前沿并发执行。协调和执行分池，避免协调线程等待同池子任务造成饥饿。工作线程的返回值经过协调线程确认后才写回状态，截止时间包括排队时间。恢复保留成功节点，其余重新计算，因此副作用仍需要各节点自己的业务幂等。
>
> 我还为 RAG 建立四模式消融，分别比较完整检索、关闭精排、仅向量和仅 BM25。为了保证指标口径，评测排名至少保留前十，引用默认最多四条；答案生成复用已经评分的检索结果，绕过答案缓存，同时披露精排生效次数。当前所谓 Recall@5 实际是命中任意有效来源的二值指标，多来源时需要特别说明口径。
>
> 缓存方面，我先查归一化精确命中，再做向量相似判断。缓存作用域包含知识库、revision 和生成模型，存储用 TTL 与 LRU 控制。文档变化推进版本；流式输出必须完整结束才回填。不过版本读取和命中不是事务快照，所以还不能声称强一致。
>
> 目前两个服务支持 Compose 启动和健康检查，有同源静态管理台。业务数据大部分在内存，网关用量写 JSONL。已经通过的 92 项测试证明机制与接口在这些用例下工作；真实模型评测、持久化恢复和代表性压测是下一步需要补齐的证据。

### 2.4 为什么做、自研价值与贡献怎么回答

**面试官：为什么要做这个项目？**

> 我想研究模型接入之后、应用运行之前这段工程链路。工具消息要满足协议，超时不能随意污染状态，评测需要和真实执行路径对应。我把这些问题放在一个项目里，方便跑端到端验证和解释设计取舍，也能发挥我已有的 Java 后端基础。

**追问：为什么不直接使用成熟平台或框架？**

> 实际业务交付时，我会先比较成熟平台的能力和维护成本。这个个人项目的自研范围集中在执行循环、调度和评测，目标是理解关键机制。我复用了 Spring Boot、JDK HttpClient、Tika、Lucene、Resilience4j 和模型 API，没有从零重写 HTTP、搜索引擎或大模型。如果引入框架能减少协议维护成本，我会让它承担协议层，保留有价值的业务与评测边界。

**追问：你最有把握的贡献是什么？**

> 我会选择自己能画出调用链、解释代码、运行反例测试的两三个点，具体说明设计与验证。比如完整轮次裁剪为什么能维持工具配对，超时取消为什么仍需结果提交检查。涉及工具辅助开发时，我会如实说明使用方式，重点展示自己对需求、代码和验收的掌握。

最后这段是回答方法，不替你预设实际贡献比例、开发时长或 GitHub 热度。

<a id="architecture"></a>
## 3. 架构、完整请求路径与代码导航

### 3.1 一张图讲清职责

~~~text
同源静态管理台 / HTTP 客户端
                |
                v
aihub-rag（Spring MVC）
  ├─ 知识库入库：Tika -> Chunker -> Embedding -> 向量 / Lucene
  ├─ RAG：缓存 -> 混合召回 -> RRF -> Rerank -> 引用与生成
  ├─ Agent：会话消息 -> 模型 -> 工具 -> 结果回填 -> 下一轮
  │                    └─ MCP Client -> /mcp -> kb_search -> RAG检索
  ├─ Workflow：DSL校验 -> 协调线程 -> 节点工作线程 -> 状态 / 事件
  └─ Eval：评测集 -> 四模式检索 -> 指标 / 可选FULL答案裁判
                |
       聊天生成 / Function Calling
                v
aihub-gateway
  鉴权 -> 路由 / 令牌桶 -> HTTP重试 / 备用链 -> SSE / JSON -> 用量记录
                |
                v
       OpenAI兼容模型服务

Embedding / Rerank 从 rag 直连模型服务。
知识库、索引、会话、运行与事件多数在内存；用量记录写 JSONL。
~~~

### 3.2 为什么是两个服务

> 网关的职责是模型接入与治理，知识库服务承担应用能力。把它们分开，可以让聊天接口的协议与供应商配置集中维护。rag 内部仍按包组织，因为知识库、检索、评测和 Agent 数据交互较多，当前没有独立扩缩容的实测需求。以后是否拆入库 worker，应由上传规模、积压和故障影响决定。

“两服务”不自动带来高可用。多个 rag 实例各有自己的内存数据，直接负载均衡会遇到会话、索引、缓存和运行状态不共享的问题。Redis 限流只能解决共享配额的一部分。

### 3.3 请求路径对应源码

| 从哪里讲 | 调用路径 | 最应关注的函数 |
|---|---|---|
| Agent 入口 | [AgentController](../../aihub-rag/src/main/java/com/aihub/rag/api/AgentController.java) → [AgentService](../../aihub-rag/src/main/java/com/aihub/rag/agent/AgentService.java) | chat、toolSchemas、executeTool |
| 对话记忆 | [ConversationStore](../../aihub-rag/src/main/java/com/aihub/rag/agent/ConversationStore.java) | load、save、trim |
| MCP 协议 | [McpClient](../../aihub-rag/src/main/java/com/aihub/rag/agent/McpClient.java) → [McpServerController](../../aihub-rag/src/main/java/com/aihub/rag/agent/McpServerController.java) | listTools、rpc、callTool、handle、toolsCall |
| 入库 | [KbController](../../aihub-rag/src/main/java/com/aihub/rag/api/KbController.java) → [IngestionService](../../aihub-rag/src/main/java/com/aihub/rag/ingest/IngestionService.java) | submitText、submitFile、ingest |
| RAG 与缓存 | [RagChatService](../../aihub-rag/src/main/java/com/aihub/rag/chat/RagChatService.java) → [InMemorySemanticCache](../../aihub-rag/src/main/java/com/aihub/rag/cache/InMemorySemanticCache.java) | prepare、retrieve、answer、streamAnswer、remember |
| 检索组件 | [InMemoryVectorStore](../../aihub-rag/src/main/java/com/aihub/rag/search/InMemoryVectorStore.java)、[KeywordSearcher](../../aihub-rag/src/main/java/com/aihub/rag/search/KeywordSearcher.java)、[RrfMerger](../../aihub-rag/src/main/java/com/aihub/rag/search/RrfMerger.java) | search、replaceDoc、merge |
| 工作流 | [DslParser](../../aihub-rag/src/main/java/com/aihub/rag/workflow/DslParser.java) → [WorkflowEngine](../../aihub-rag/src/main/java/com/aihub/rag/workflow/WorkflowEngine.java) → [WorkflowRun](../../aihub-rag/src/main/java/com/aihub/rag/workflow/WorkflowRun.java) | parse、validate、execute、complete、resume、eventsAfter |
| 评测 | [EvalService](../../aihub-rag/src/main/java/com/aihub/rag/eval/EvalService.java)、[EvalMetrics](../../aihub-rag/src/main/java/com/aihub/rag/eval/EvalMetrics.java) | generateDataset、startRun、recallAtK、mrr |
| 网关 | [ChatCompletionController](../../aihub-gateway/src/main/java/com/aihub/gateway/api/ChatCompletionController.java) → [OpenAiProxyService](../../aihub-gateway/src/main/java/com/aihub/gateway/service/OpenAiProxyService.java) | blockingChat、streamPipeline、pumpLines、resolveChain |

记代码时，应知道入口、核心循环、状态提交和测试位置。无需背全部字段或每个配置默认值；不能把类注释中的升级计划当成已实现接口。


<a id="agent"></a>
## 4. 简历第一点：Agent 多轮工具调用一致性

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
| [`ConversationStore.load/save/trim`](../../aihub-rag/src/main/java/com/aihub/rag/agent/ConversationStore.java#L27) | 内存会话与知识库绑定，构造历史记录，按完整用户轮次裁剪。 |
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

[`ConversationStore.trim`](../../aihub-rag/src/main/java/com/aihub/rag/agent/ConversationStore.java#L54) 的算法是：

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
| [`ConversationStoreTest`](../../aihub-rag/src/test/java/com/aihub/rag/agent/ConversationStoreTest.java) 的三个用例 | 完整轮次裁剪、超长旧轮整体淘汰、会话不可换知识库。 |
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
## 5. 简历第二点：并发调度与超时隔离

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
## 6. 简历第三点：检索评测可信性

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
## 7. 简历第四点：缓存复用正确性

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
## 8. 模型网关与 Java 后端追问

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

> RAG 用于提供文档证据，工具还可以查询当前状态、统计记录或执行业务操作。Agent 可以根据用户问题决定先检索还是查询。当前项目主要是只读工具，没有实现电商退货、真实退款或外部工单写入。

**第二层：有引用就能消除幻觉吗？**

> 不能。检索可能找错片段，生成也可能添加片段没有支持的结论。当前引用关系能帮助用户定位来源，但还需要核对编号有效性、证据是否支持对应断言，以及资料不足时能否正确拒答。提示词要求“不要编造”不是机械保证。

**第三层：Prompt Injection 怎么防？**

> 当前有工具名称检查、特定知识库范围检查和入站 Key，但没有覆盖全部注入场景。检索资料与工具输出应作为数据处理，不能自行提升权限。涉及写操作时，身份、资源授权和确认状态由可信后端检查。参数 Schema 只是其中一层，无法替代业务授权。

### 9.3 并发容器和内存状态

**第一层：用了 ConcurrentHashMap，还可能有什么一致性问题？**

> Map 保护单次操作，不保护 load-execute-save、多个索引顺序替换或版本检查再回填等组合流程。会话可能丢更新，资料读写可能看见不同阶段，缓存命中也不属于事务快照。必须针对每个事实的写入者和读取边界分析。

**第二层：统一加 synchronized 呢？**

> 单进程锁可以保护一段明确的共享状态，但不能让远端模型和多个存储自动成为事务，长时间持锁还会阻塞其他请求。我会把锁用在短的状态操作上，远端调用在锁外执行，再用版本或状态检查提交。跨实例则需要共享状态和认领机制。

### 9.4 Spring、接口与扩展方式

**第一层：用了哪些设计模式？**

> 节点执行器是接口加按 type 注册的策略，VectorStore、SemanticCache、RateLimiter 把能力与实现分开；网关路由负责选择供应商。Spring 注入执行器集合，不等于用了 JDK ServiceLoader。我会先解释调用边界，再给模式命名，避免把每个类都说成一种模式。

**第二层：接口存在就能零成本换存储吗？**

> 不能。VectorStore 可以替换查询实现，但外部索引还有写入确认、删除、过滤和重试语义。元数据服务直接依赖 InMemoryRagStore，当前也没有一套完整 Repository 抽象。迁移时要先定义切片版本和可见性，再处理多存储一致性，不能只把 Map 换成 MySQL。

### 9.5 如果要支持更多用户

**第一层：首先要拆微服务吗？**

> 先看实际瓶颈。当前明显缺的是持久化、资源有界和身份授权；拆服务不会自动解决这些问题。先保证重启后数据与任务有明确状态，再观察查询、入库和模型调用的负载，决定是否拆独立 worker。

**第二层：共享缓存会不会泄露数据？**

> 未来有资源级权限时，缓存作用域必须覆盖授权可见性，不能只靠知识库 ID 和模型。当前还没有用户级权限模型，因此不能承诺多租户隔离。权限变化、Prompt 变化和模型更新也可能使旧答案失效，需要定义失效依据。

### 9.6 怎样做有说服力的性能实验

**第一层：你能提供多少 QPS？**

> 当前没有经过代表性压测的数据，我不会给一个估算数字冒充结果。我会分别测网关受控上游容量、固定语料检索耗时、缓存命中路径，以及真实模型端到端表现。每份结果都说明硬件、并发、持续时间、输入输出长度和错误率。

**第二层：用模拟上游是否有意义？**

> 有，它能把供应商波动移开，定位线程、队列、连接和序列化开销。但得到的是本地代理容量。真实模型的生成速率、配额和成本要单独报告，不能把两个结果混成一个“模型吞吐提升”。

**第三层：会看哪些指标？**

> 请求接收与成功完成速率、在途连接、队列等待、P50/P95/P99、首内容延迟、总耗时、超时与取消、CPU、堆内存和线程数。缓存还要结合误命中率与冷启动看收益；检索需要同时报告召回损失，不能只比较延迟。

### 9.7 AI 辅助开发、开源与技术判断

**第一层：如果使用了 AI 编码工具，你具体掌握什么？**

> 我会如实说明辅助方式，并展示自己能独立完成的问题拆解、代码解释、反例构造与验收。比如现场画出线程饥饿的资源等待图，或者修改一个测试暴露不完整工具消息。这比背一串框架名更能说明掌握程度。

**第二层：目前最值得改进的一点是什么？**

> 对 Agent 岗位，我优先补真实任务评测与整体执行预算；对当前网关，则先处理已有错误分类、重试与流结束语义缺口。选择有明确问题和验收方法的工作，避免为了技术栈数量引入中间件。跨重启恢复需要单独设计和验证，不作为本轮文档已经完成的能力。

<a id="mock"></a>
## 10. 连续模拟面试与现场演示

### 10.1 约 20 分钟模拟对话

下面是一条可连贯练习的路线。详细原理对应前面的追问链，回答时先说结论，再画图或展示测试。

**面试官：先介绍一下你最熟悉的项目。**

> 我做的 AIHub 是一个 Java AI Agent 应用平台。我重点处理多轮工具调用一致性、工作流并发与超时、检索评测和缓存正确性。它有两个服务：聊天网关负责模型调用，rag 服务负责应用能力。已有 92 项机制与 HTTP 集成测试，我可以从工具执行或并发调度展开。

**面试官：你说“Agent”，模型究竟控制了什么？**

> 模型选择下一轮工具及参数，执行器维护消息、执行工具和返回观察。代码限制可用工具和轮次。当前没有预先写死工具序列；工作流则按提交的图执行，两者各有独立入口。

**面试官：为什么按轮次裁剪？**

> 一轮包含用户消息、assistant 工具调用和对应结果，机械截最后 N 条可能破坏关联。我保留 system，并从 user 边界裁剪。代价是窗口不是硬条数和硬 Token 上限；长工具结果仍需进一步预算。

**面试官：把窗口改成严格十四条会怎样？**

> 可能留下无法匹配原调用的 tool 消息。我会先展示 ConversationStoreTest 的配对断言，再说明为什么不能通过把工具结果改成普通 user 文本掩盖协议问题。

**面试官：工作流最难的部分是什么？**

> 我会选超时结果提交。取消 Future 不代表计算真的停止，因此我让 worker 返回计算结果，由协调线程在 deadline 检查后提交。测试用忽略中断的执行器，等它实际返回后仍检查输出没有回填。

**面试官：这能保证插件没有副作用？**

> 不能。当前执行器拿到可变 context，外部写入也无法回滚。我能说明的是引擎返回值提交路径的隔离。开放插件需要只读输入边界，写工具需要业务幂等。这是实现边界，不能用“集中提交”概括成所有操作都可撤销。

**面试官：你怎么证明 Rerank 有用？**

> 目前实现了四模式对照和生效统计，但真实收益数据尚未补齐。我会在固定问题和标注下比较完整链路与关闭精排，并披露 FULL 是否发生回退；同时比较耗时和调用用量。不会预设精排一定胜出。

**面试官：Recall@5 到底怎么计算？**

> 当前每题检查前五是否命中任一 golden chunk，命中记一，是 any-hit 口径。单有效来源时可按命中率理解；多个相关片段时不是找回相关片段比例的标准集合 Recall。报告应明确这个定义。

**面试官：那么缓存能否掩盖真实效果？**

> 可以，所以评测绕过答案缓存，生成使用本次评分的检索结果。线上式问答缓存另行验证精确命中、语义误命中和版本失效，不能把缓存命中率当答案正确率。

**面试官：你最想承认的不足是什么？**

> 当前业务存储在内存，同会话并发和资料索引发布没有完整事务语义，网关故障分类也有待修复。下一步优先用真实 Agent 任务集定位问题，再完善执行预算、持久化和资源准入。这样每次改动都有清楚的验收依据。

### 10.2 三分钟演示脚本

| 时间参考 | 操作 | 口述要点 |
|---|---|---|
| 0:00—0:30 | 展示两服务健康状态和管理台 | 说明两个进程职责、当前内存存储 |
| 0:30—1:10 | 查看一个已 READY 的小知识库，提问并展开引用 | 说明混合检索、引用片段与完整原文的区别 |
| 1:10—1:50 | 发起“检索资料并统计文档”的 Agent 请求，再追问 | 展示实际工具名、结果、耗时及 conversationId；明确事件流不是 Token 流 |
| 1:50—2:25 | 展示工作流节点结果与重放事件 | 说明成功、跳过、失败和进程内恢复边界 |
| 2:25—3:00 | 展示原始评测或机制测试结果 | 标明真实模型还是协议桩，展示失败用例的价值 |

没有真实模型 Key 时，使用测试结果和预先保存、明确标注来源的演示材料。协议桩页面能展示流程，却不应冒充现场真实模型推理。不要为了三分钟演示临时改造业务系统或引入新服务。

### 10.3 现场读代码顺序

1. 打开 AgentService.chat：指出 assistant 追加、逐工具结果、下一轮与无工具收尾。
2. 打开 ConversationStore.trim：用一组被截断的调用消息说明边界。
3. 打开 WorkflowEngine.submit / complete：指出 deadline、completedAt、提交结果三处。
4. 打开相应反例测试：说明错误实现会破坏哪个断言。
5. 打开 RagChatService.retrieve 与 EvalService：区分引用数量、评测排名和精排生效。
6. 打开 RagChatService.prepare / remember / streamAnswer：说明命中先后、版本和完整流。

<a id="evidence"></a>
## 11. 验证证据、已知限制与阅读顺序

### 11.1 92 项测试的范围

此前本轮会话已经执行 Maven verify，结果为 gateway 4 项、rag 88 项，失败与跳过均为 0，构建成功。源码在本次文档整理时未修改；本次复用该结果并核对测试，不为文档重复运行相同套件。

| 类别 | 数量 | 主要断言 |
|---|---:|---|
| Gateway 上下文 / 令牌桶 | 4 | 容器上下文、突发与补充、模型分桶、关闭限流 |
| Agent 服务 / 记忆 / MCP 服务 / HTTP | 12 | 消息关联、错误反馈、收尾、裁剪、JSON-RPC、实际 HTTP 路径 |
| Workflow 机制 / HTTP | 15 | 并行、分支、超时、重试、恢复、事件、入口校验 |
| Cache / RAG 缓存 / 流结束 | 9 | 隔离、TTL/LRU、重复调用跳过、版本失效、中断不回填 |
| RAG 排名 / 切片 / 向量 / RRF | 11 | 排名窗口、精排降级、BM25 独立路径、切片与排序 |
| Eval 机制 / 指标 / HTTP | 14 | 模式、裁判、数据集状态、排名指标、完整报告 |

测试数量是回归范围的辅助说明。测试中的模型按预设响应返回，不能据此填写真实工具选择率、检索收益、用户留存、QPS 或成本节省百分比。

复现测试命令，在仓库根目录执行：

~~~sh
mvn -B -ntp verify
~~~

不依赖真实模型 Key 的运行机制验证和需要 Key 的质量评测应分开。真实 RAG 评测脚本见 [smoke-test-eval.ps1](../../scripts/smoke-test-eval.ps1)；它会启动/清理测试服务并进行模型调用，配置与操作步骤以 [README](../../README.md) 为准。Agent 现有 [smoke-test-agent.ps1](../../scripts/smoke-test-agent.ps1) 是链路验收脚本，不是统计任务成功率的完整评测器。

### 11.2 容易讲过头的地方

| 容易夸大的说法 | 准确口径 |
|---|---|
| “上下文严格控制在十四条” | 按完整用户轮次裁剪的软消息窗口 |
| “Agent 真正实时逐字输出” | 当前模型轮次非流式；SSE 发送工具完成事件与最终完整答案 |
| “支持完整 MCP” | 固定声明版本的自托管 JSON HTTP 工具子集，外部互操作待验证 |
| “完整 Schema 校验与多租户隔离” | 注册检查、特定工具参数与知识库范围检查；无完整用户资源授权 |
| “流式调用支持中途无损切换模型” | 输出前有备用路由；进入上游 200 泵送后不再切换 |
| “500 必然触发熔断，Retry-After 已完全遵守” | 结果统计与等待计算尚有缺陷，详见第 8.5 节 |
| “超时会停止所有业务副作用” | 旧 Future 返回值不再由引擎提交；插件直接写和远端副作用另论 |
| “断点恢复支持服务重启” | 当前仅进程内保留成功结果并恢复 |
| “入库状态机保证跨索引原子一致” | 多存储顺序写入，缺少统一发布与失败补偿 |
| “缓存不会返回过期或错误内容” | 有版本和启发式保护，尚无强一致快照或完整语义正确性保证 |
| “四模式都完成答案质量比较” | 当前只有 FULL 可选 judge；其他模式的答案正确率为 null |
| “65 测试证明真实模型质量与生产吞吐” | 证明已覆盖的机制、HTTP 路径和接口契约 |

### 11.3 投递前的阅读与练习顺序

- 第一遍：读第 1、2、3 节，能在不看文档时讲清项目定位与两个服务。
- 第二遍：逐条阅读第 4—7 节，并在 IDE 中找到对应方法；每个 STAR 至少亲自跑懂一个反例测试。
- 第三遍：让同伴只看“面试官”问题，连续追问；每层回答用“结论—机制—证据—边界”组织。
- 第四遍：读第 8、9、11 节，练习承认当前缺口并提出有验收条件的改进方案。

遇到没实现的能力，可以回答：“当前没有做；我会先定义这个能力需要保证的状态与失败边界，再选方案验证。”随后给出具体设计推演，并明确它属于后续方案。无需编造生产流量、团队协作或线上事故来增加分量。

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
## 13. 附录 A：Agent Runtime（W9，2026-11-28 新增）

> 这一节回答的是「你这个项目和 RAG 有什么区别」。答案不在「我接了更多工具」，而在
> **「我把一次任务变成了可恢复、有预算、要审批的运行对象」**。代码在 `aihub-rag/src/main/java/com/aihub/rag/runtime/`，设计细节见 `docs/design/运行时设计.md`。

### 13.1 一句话定位

> 原先是「模型说调工具，我在 `for` 循环里调，调完拼回去」。现在是「提交一个运行，运行时按状态机推进，
> 每步落盘，预算卡住，写操作要人批，崩了能接着跑」。RAG 只是这个运行时能跑的任务之一。

### 13.2 STAR

| 部分 | 内容 |
|---|---|
| S | 工具调用循环跑通了，但状态活在调用栈里：进程崩了要重来；只有「最多 5 轮」，一轮能调 10 个工具、每个返回 5KB；写操作谁批准没有定义；用户提交后只能等一个 HTTP 响应，中途无法介入 |
| T | 把「一次任务」变成可观察、可中断、可恢复的对象；给执行加上硬预算；给写操作加上人工确认 |
| A | 运行状态机 + 每步检查点（tmp + 原子替换）；启动扫描非终态运行 → `INTERRUPTED` → `resume` 从断点继续；显式计划（提示临时注入、不落库）；四维预算 + 去 tools 强制收尾；`sideEffect` 工具整批挂起审批、按原序回填；并行工具执行 + 顺序回填 |
| R | 运行时 21 项 + HTTP 端到端 2 项回归：审批前零副作用、逆序审批后回填顺序不变、预算耗尽必给答案、重启后不重新规划且原消息保留。**真实模型任务成功率仍未测** |

### 13.3 两分钟口述

> Agent 那部分我解决的是「协议正确」，但跑起来以后还有四个问题没答：崩了怎么办、花超了怎么办、
> 写操作谁批准、用户怎么在中途介入。所以我把「一次任务」抽成了一个运行对象。
>
> 它有状态机：排队、规划、执行、等审批、终态。每次状态转换都会把整个检查点落盘——消息轨迹、计划、
> 预算消耗、事件，一个 run 一个 JSON，写临时文件再原子替换，所以不会留下半截文件。
>
> 崩溃恢复我做得很克制：重启时扫描到非终态的运行，**不自动重跑**，而是标记成 `INTERRUPTED` 并留一条事件。
> 因为节点可能有副作用，自动重放等于重复下单。要恢复得显式调 `resume`，从最后一个检查点继续，
> 已经执行过的工具不会重跑。这是快照式恢复，不是 WAL，我也不声称 exactly-once。
>
> 预算我做了四个维度：模型调用数、工具调用数、token 估算、墙钟。耗尽不是抛异常，而是去掉 tools
> 再问一次拿到收尾答案，状态记 `EXPIRED`——和 `FAILED` 分开，因为任务没出错，只是被截断了。
>
> 审批这块有个细节：一批里只要有一个调用要审批，我就**整批挂起**。否则会出现「工单已创建、
> 第二张待审批」的半批副作用，回滚语义没法定义。审批期间不写任何 tool 消息，等整批都批完，
> 再按模型给出的调用顺序一次性回填，保证 `tool_call_id` 还是配对的。
>
> 这些都用脚本化模型离线测了：审批前工单数为零、逆序审批后回填顺序仍是 c1、c2、预算耗尽时最后一次请求不带 tools。

### 13.4 追问链 A：这不就是个 while 循环加了个数据库？

**第一层：为什么不能就在原来的循环里加个保存？**

> 加保存只能解决「崩了以后能看到历史」，解决不了「崩了以后能接着跑」。接着跑要求每一步的状态都是自洽的：
> 消息成对、计划进度、预算消耗、待审批批次都得在同一个检查点里。这已经是状态机，不是循环了。
> 而且审批必须能把执行挂起再唤醒，循环没有「暂停」这个状态。

**第二层：这和工作流引擎有什么区别，是不是重复建设？**

> 控制流归属不同。工作流由用户提交的 DSL 决定下一步，引擎按图调度；Agent 由模型逐轮决定调什么工具。
> 我没有让两套调度器控制同一次执行。如果以后要跑「Agent 作为一个工作流节点」，边界应该是：图管这个节点的
> 生命周期，节点内部的工具决策归 Agent。

**第三层：那你为什么不直接用成熟的工作流/Agent 框架？**

> 个人项目的目的之一就是把状态机和失败语义写明白，所以先做一个范围有限的内存+文件版本。代价是没有
> 多实例接管、没有持久化队列。真实业务里我会先比较框架的恢复语义和运维成本，再决定替换哪一层。

### 13.5 追问链 B：你的「崩溃恢复」到底保证什么？

**第一层：重启后能保证一条事件都不丢吗？**

> 不能。检查点是文件快照，原子替换保证不会读到半截 JSON，但没有逐事件 fsync，也没有 WAL。
> 最坏情况是丢掉最后一个未完成步骤，回到上一个已提交检查点。这个边界我写在设计文档里，
> 不会说成「可靠消息」。

**第二层：恢复会不会重复执行工具？**

> 会，在「工具已经执行、结果还没落盘」这个窗口里会。消息级别的恢复能保证已回填的工具不重跑，
> 但外部副作用没法撤销。所以写工具必须带业务幂等键——`(runId, toolCallId)` 去做重是下一步，
> 现在没有，我不会声称已经幂等。

**第三层：为什么恢复要人工触发，不能自动？**

> 因为自动重放有副作用的节点等于替用户做决定。标记 `INTERRUPTED` 并留下事件，是让调用方
> 明确知道「这条运行上次没跑完」，再决定是恢复还是放弃。

### 13.6 追问链 C：审批为什么要整批挂起？

**第一层：一个个审批不是更灵活吗？**

> 灵活但危险。模型一批返回两个写调用，如果我只挂起第二个、执行第一个，用户拒绝第二个时，
> 第一个的副作用已经在外面了。我又没有补偿事务。所以选择整批挂起，代价是审批交互变多。

**第二层：审批期间为什么不先把已批准的结果写进消息？**

> 协议要求 tool 消息成组对应 assistant 的 tool_calls。先写一半，下一次请求里就会出现
> 「有调用没有结果」的历史，上游会直接报错。所以批准结果先暂存在 `pendingResults`，
> 整批批完再按原序一次性回填。

**第三层：模型被拒绝以后会不会一直重试？**

> 可能。我把拒绝写成工具结果（`用户拒绝执行该操作：<备注>`），并在系统提示里要求它不要重复尝试、
> 改为向用户说明。但这只是提示词约束，不是硬保证；真正兜底的是工具预算和轮次预算。

### 13.7 追问链 D：预算为什么允许「超一点」？

**第一层：说好 8 次，为什么可能 9 次？**

> 因为在每轮开始前检查。预算耗尽时要再请求一次模型才能拿到收尾答案，这一次是额外消耗。
> 一批并行工具也可能一次超出批次大小。这是刻意的取舍：宁可多花一次调用得到一个答案，
> 也不要让运行停在没有答案的中间态。

**第二层：那预算还算硬约束吗？**

> 算「有界的软约束」：上界是 `上限 + 1 次收尾 + 一批工具数`，不会无限增长。要严格不超，
> 就得在批次执行前逐个扣减并可能丢弃模型已经请求的调用，语义会更别扭。

**第三层：token 预算是准的吗？**

> 不准，是按请求/响应 JSON 字符数除以 4 粗估的，只用来拦住「上下文滚雪球」，不能拿去计费。
> 真要计费得用上游返回的 usage，并且定义缺失时的对账规则——那是另一套工程。

### 13.8 这一节不能说的话

| 别说 | 要说 |
|---|---|
| 支持分布式/多实例运行 | 单机文件快照；多实例下同一 run 可能被两个进程驱动，需要租约（未实现） |
| 崩溃后一条不丢、exactly-once | 回到最后一个检查点；最坏丢一个未完成步骤；副作用可能重复 |
| 写工具已经幂等 | 幂等键是下一步；现在只做了审批 |
| 取消会立刻停止模型生成 | 只是本地不再采纳结果，远端可能仍在生成、仍在计费 |
| 运行时证明 Agent 效果好 | 证明的是状态机、预算、审批、恢复这些机制；真实任务成功率未测 |
