# AIHub：面向 Java 开发者的 Agent 学习与面试指南

> 更新日期：2026-11-29。适合熟悉 Java、准备 AI 应用或 Agent 开发面试，但尚未参与本项目开发的读者。
> 业务实现依据：本仓库当前 PostgreSQL 持久化与三层会话记忆版本，延续 W9 Runtime 与 M1 首批可靠性机制。`b17c405` 中的性能与真实模型数据属于数据库持久化、记忆改造前的历史基线，不代表当前版本重新测量的结果。
> 阅读目标：能画出调用链、解释关键方法、分析故障窗口、复现代表性测试，并准确说明实现边界。示例消息和时序用于解释机制，不保证真实模型每次选择相同路径。

## 阅读方法与导航

第一次阅读先走第 1—5 节，建立功能、消息和运行状态的联系；第二次读第 6—10 节，掌握工具执行与恢复；第三次结合第 14—17 节做实验和模拟面试。

本指南以第三人称介绍项目。学习经历、复现经历与独立开发贡献应分别描述；只有实际完成的工作才能写成个人实现。面试时优先讲能在源码和实验中指出证据的内容。

| 阅读入口 | 主要问题 |
|---|---|
| [1. 项目定位与架构](#overview) | 产品做什么，各模块负责什么？ |
| [2. 核心概念](#concepts) | Agent、RAG、工作流、Function Calling、MCP 如何区分？ |
| [3. 一个任务的全过程](#journey) | “查告警资料并创建工单”怎样完成？ |
| [4. 同步 Agent 循环](#agent-loop) | 模型调用、消息回填和会话记忆怎样实现？ |
| [5. Runtime 状态与代码](#runtime) | 一次任务为什么要变成一个运行对象？ |
| [6. 工具注册与 MCP](#tools) | 工具怎样描述、发现、执行和校验？ |
| [7. 并行与消息一致性](#parallel) | 完成顺序不同，怎样保证协议完整？ |
| [8. 人工审批](#approval) | 批次挂起、逐个批准和拒绝分别意味着什么？ |
| [9. 幂等与未知写入恢复](#recovery) | 写入成功但检查点丢失，怎样处理？ |
| [10. 规划、预算、上下文和取消](#control) | 怎样控制执行成本和长任务行为？ |
| [11. RAG、缓存与检索评测](#rag) | 怎样让模型获得事实，怎样检验检索效果？ |
| [12. 工作流与模型网关](#support) | 配套系统有哪些值得讲的工程难点？ |
| [13. Agent 评测与已有证据](#evaluation) | 状态成功、任务成功和测试通过有什么区别？ |
| [14. 动手复现](#practice) | 怎样从测试与 HTTP 接口观察真实行为？ |
| [15. 面试表达与连续追问](#interview) | 怎样把实现机制讲成清楚的技术回答？ |
| [16. 分阶段学习与自测](#study) | 怎样判断自己已经理解，而不只是记住名词？ |
| [17. 源码索引与能力边界](#index) | 到哪里查实现，哪些能力尚未落地？ |

<a id="overview"></a>
## 1. 项目定位与架构

### 1.1 一句话介绍

AIHub 是一个使用 Java 17 和 Spring Boot 3 开发的 AI 应用平台：把文档接成可检索知识库，通过大模型回答问题或选择工具完成任务，并用运行状态、审批、预算和检查点控制执行过程。

项目调用已有模型，主要工程工作发生在检索、工具执行、状态管理和可靠性上。运维手册、静态巡检和示例工单用于展示业务链路，不代表实际企业部署或实时设备数据；当前工单记录和幂等凭证保存到 PostgreSQL。

### 1.2 两个服务的职责

| 服务 | 主要职责 | 重要入口 |
|---|---|---|
| `aihub-gateway` | 聊天模型路由、鉴权、令牌桶、重试、备用链路、SSE 代理、用量记录 | `POST /v1/chat/completions` |
| `aihub-rag` | 知识库、RAG、同步 Agent、Agent Runtime、工作流、评测、缓存、静态管理台 | `/v1/kb`、`/v1/agent/chat`、`/v1/runtime/runs` |

```mermaid
flowchart TD
    U["管理台 / HTTP 客户端"] --> R["aihub-rag：业务入口"]
    R --> I["PostgreSQL：元数据 / 原始资料 / 向量 / 会话 / 工单"]
    R --> K["Lucene：磁盘关键词索引"]
    R --> E["Embedding / Rerank 接口"]
    R --> G["aihub-gateway：聊天模型访问"]
    G --> L["大模型：生成内容与选择工具"]
    R --> T["本地工具 / MCP 工具"]
    R --> F["PostgreSQL：Runtime / 工作流 / 评测检查点"]
```

聊天生成和 Function Calling 经过网关；Embedding 与 Rerank 当前直接调用模型服务。Runtime 对模型的调用路径是 `GatewayChatModel → GatewayChatClient → aihub-gateway`。

### 1.3 数据分别保存在哪里

| 数据 | 当前所有者与介质 | 重启后的情况 |
|---|---|---|
| 知识库、文档、切片元数据 | `JdbcRagStore`，PostgreSQL | 从已提交记录继续查询 |
| 上传的原始文本或文件 | `document_source`，PostgreSQL | 中断入库标记 FAILED，可用原资料显式 retry |
| 向量 | `JdbcVectorStore`，PostgreSQL；查询时精确余弦排序 | 无需再次向量化即可检索已发布资料 |
| 关键词索引 | Lucene `FSDirectory`，磁盘派生索引 | 启动时根据 PostgreSQL 中 READY 切片重建 |
| 两个 Agent 入口的完整会话 | `ConversationMemory`，PostgreSQL `conversation_turn` | 按 turnId 幂等追加已完成原文；同一 conversationId 可继续对话 |
| 滚动摘要与长期事实 | `ConversationMemory`，PostgreSQL `conversation_memory / conversation_fact` | 加载摘要水位及带来源事实，按当前问题召回 |
| 工作流运行、节点、上下文和事件 | `WorkflowEngine → JdbcRecordStore`，PostgreSQL | 未结束运行标记 INTERRUPTED，显式 resume |
| Runtime 运行与事件 | `JdbcRunStore → JdbcRecordStore`，PostgreSQL | 加载检查点，再由 Runtime 分类与显式恢复 |
| 工单及业务幂等凭证 | `TicketStore`，PostgreSQL 同一行保存与唯一约束 | 重启后可按幂等键只读核实 |
| 评测数据集与报告 | `EvalStore → JdbcRecordStore`，PostgreSQL | 已完成产物保留；进行中作业标记 FAILED，需重新发起 |
| 答案语义缓存 | `InMemorySemanticCache`，内存 | 缓存失效，后续问答按正常链路重新生成 |
| 网关用量 | 后台写 JSONL | 已写入且保存的日志文件可保留 |

PostgreSQL 是业务数据与运行检查点的持久来源，进程内映射主要保留执行对象和锁，Lucene 是可从 READY 资料重建的派生索引。现有 Compose 为 PostgreSQL、RAG 数据目录和用量日志配置命名卷；普通容器重建保留这些卷，删除卷或更换数据库则是不同的数据生命周期。

旧 Runtime JSON 文件只在缺少对应 SQL 记录时导入，原文件保留，已有 SQL 记录优先；它们不再是生产检查点的写入目标。会话原文记录已完成的用户轮次；未完成的工具、审批及未知写入仍由 Runtime 检查点管理。

架构核对入口：[根 POM](../../pom.xml)、[Compose](../../compose.yaml)、[JdbcRunStore](../../aihub-rag/src/main/java/com/aihub/rag/runtime/JdbcRunStore.java)、[持久化存储设计](../design/持久化存储.md)。

<a id="concepts"></a>
## 2. 先分清核心概念

### 2.1 用 Java 开发经验建立联系

| 概念 | 在项目中的含义 | 理解时可以联系什么 |
|---|---|---|
| LLM | 根据消息和工具定义返回内容或调用请求 | 一个通过 HTTP 调用的外部依赖，其输出需要解析与校验 |
| Prompt / messages | 任务、规则、历史消息和工具结果构成的输入 | 请求上下文；会影响后续决策 |
| Token | 模型处理和计费常用的文本单位 | 与字符数不同，预算估算与供应商实际 usage 要分开 |
| Function Calling | 模型返回结构化工具名称和参数 | 声明一个待应用执行的动作 |
| MCP | 应用发现与调用工具的协议 | 工具服务的协议边界与适配层 |
| Agent | 模型选择动作，应用执行并回传结果的循环 | 动态决策与确定性执行配合 |
| Runtime | 驱动任务状态、审批、预算、检查点及恢复 | 有执行约束的任务运行系统 |
| RAG | 检索资料后让模型基于资料回答 | 搜索链路与生成链路组合 |
| Workflow | 按用户定义的节点和依赖执行 | DAG 调度与节点执行器 |

### 2.2 三条业务路径如何选择

| 需求 | 对应路径 | 谁决定下一步 |
|---|---|---|
| “E203 怎样处理？” | 知识库问答 | `RagChatService` 按固定步骤检索和生成 |
| “按既定流程检索，生成，再根据条件分支” | 工作流 | DSL 中的图、依赖和条件 |
| “查询资料，必要时计算，再创建工单” | Agent / Runtime | 模型提出动作；Runtime 检查并执行 |

RAG 可以成为 Agent 的一个工具。工作流也可以包含调用模型的节点。它们能够组合，但控制下一步的主体不同。

### 2.3 模型与应用的权限边界

模型负责提出工具名称、参数和最终回答。应用负责判断工具是否存在、参数是否合法、是否需要审批、有没有执行预算，以及如何保存结果。

“提示词要求先审批”只能影响模型行为。项目真正的审批判断位于 `ToolRegistry.needsApproval` 和 Runtime 执行入口。模型不能靠一句“用户已经同意”把自己提升为授权方。

工具输出和知识库文本可能包含错误或恶意指令。当前项目没有完整的提示注入防护与租户资源授权体系；不能把一条 system 指令描述为完整安全机制。

<a id="journey"></a>
## 3. 用一个任务走完整条链路

任务示例：**查询 E203 告警处理流程，再创建一张维修工单。** 前提是知识库资料已经入库到 `READY`。

下面是一次合理的执行示意。真实模型可能合并步骤、选择不同工具或提前结束，需要用轨迹确认实际行为。

```mermaid
sequenceDiagram
    participant U as 用户
    participant A as RuntimeController
    participant R as AgentRuntime
    participant S as JdbcRunStore / PostgreSQL
    participant M as 聊天模型（经网关）
    participant T as 工具
    U->>A: POST /v1/runtime/runs
    A->>R: submit(kbId, question, conversationId)
    R->>S: 保存初始消息与运行记录
    A-->>U: 202 + 运行 ID 和快照
    R->>M: 请求结构化计划
    M-->>R: steps
    R->>S: 保存计划
    R->>M: messages + tools
    M-->>R: kb_search 调用请求
    R->>S: 保存调用意图
    R->>T: 执行检索
    T-->>R: 资料片段
    R->>S: 保存确认结果并补齐消息
    R->>M: 附带检索结果再次请求
    M-->>R: create_ticket 调用请求
    R->>S: WAITING_APPROVAL
    U->>A: approve(toolCallId, true)
    A->>R: 审批指定调用
    R->>S: 保存授权后的执行意图
    R->>T: 创建工单
    T-->>R: 工单 ID
    R->>S: 保存结果并回填消息
    R->>M: 请求后续决策
    M-->>R: 最终回答
    R->>S: SUCCEEDED + answer
    U->>A: 查询状态 / 订阅事件
    A-->>U: 计划、状态、结果与事件
```

这里有三种不同结果：HTTP 202 表示任务被接受；工具返回表示某次调用得到结果；`SUCCEEDED` 表示执行器按结束条件终止。这些都需要与实际业务结果核对。

例如模型没有调用 `create_ticket` 就返回“已创建”，Runtime 仍可能走到无工具调用的结束分支。判定任务正确需要检查工单记录，不能只看状态或最终文案。

<a id="agent-loop"></a>
## 4. 从同步 Agent 循环读起

主要文件：[AgentService](../../aihub-rag/src/main/java/com/aihub/rag/agent/AgentService.java)、[ConversationMemory](../../aihub-rag/src/main/java/com/aihub/rag/memory/ConversationMemory.java)、[ContextAssembler](../../aihub-rag/src/main/java/com/aihub/rag/memory/ContextAssembler.java)。

### 4.1 先抓住 `AgentService.chat`

下面是对应实际控制结构的伪代码，省略 HTTP 请求构造和日志：

```text
按 kbId + conversationId 获取历史、摘要和相关长期事实的快照
新建只包含当前 system 与用户问题的本轮原文
准备工具定义
重复最多 maxRounds 轮：
    用 ContextAssembler 组装有界模型输入，再请求模型
    如果返回 tool_calls：
        保留 assistant 原始调用消息
        逐个执行工具
        将结果按 tool_call_id 追加为 tool 消息
        进入下一轮
    否则：
        幂等追加完整本轮原文，尝试维护摘要和长期事实
        返回
轮次耗尽：去掉 tools，再请求一次模型收尾
```

阅读时依次定位 `chat → toolSchemas → executeTool`。先理解完整循环，再研究序列化细节。

### 4.2 一轮消息到底长什么样

模型提出动作的 assistant 消息示例：

```json
{
  "role": "assistant",
  "content": null,
  "tool_calls": [
    {
      "id": "call_search_1",
      "type": "function",
      "function": {
        "name": "kb_search",
        "arguments": "{\"query\":\"E203 告警处理流程\",\"kbId\":\"kb-demo\"}"
      }
    }
  ]
}
```

工具结果示例：

```json
{
  "role": "tool",
  "tool_call_id": "call_search_1",
  "content": "[1] 运维手册 > 告警处理：这里是实际检索返回的资料。"
}
```

`arguments` 在模型消息中是 JSON 字符串，需要再次解析。模型输出能成功解析为 JSON，也不代表参数满足具体工具的业务约束。

保存 assistant 消息的原因是保留“模型提出了什么”。保存 tool 消息的原因是向下一轮提供“应用实际观察到了什么”。二者通过调用 ID 关联。

### 4.3 三层会话记忆：原文、摘要与长期事实

`/v1/agent/chat` 和 `/v1/runtime/runs` 共同使用 `ConversationMemory`，以 `kbId + conversationId` 限定记忆范围。同一个 conversationId 不能绑定另一个知识库。新请求没有会话 ID 时生成新 ID，调用方保存响应中的 conversationId 才能继续同一会话。当前没有 userId，长期记忆不会自动跨不同会话分享。

| 层次 | 保存内容 | 新一轮怎样使用 |
|---|---|---|
| 完整原文 | `conversation_turn` 追加本轮 user、assistant、全部 tool_calls 与完整工具结果；turnId 唯一且重复归档幂等 | 默认选最近 6 个已完成轮次作为候选历史；数据库原文不随模型窗口裁剪 |
| 滚动摘要 | `conversation_memory.summary` 与 `summary_through` 水位 | 维护调用结合旧摘要及尚未处理的用户问题、最终答案产生新摘要；水位表示已经处理到哪一轮，不代表原文被删除 |
| 长期事实 | `conversation_fact` 保存逻辑 key、value、用户原文证据、来源 turnId/sequence、向量及模型指纹 | 以本轮问题做语义召回；默认最多 4 条，Embedding 不可用时按词面相关性降级 |

例如用户先说“我熟悉 Java，准备 Agent 面试”，经过多轮其他问题后再问“按我的技术背景解释”，最近历史可能已不包含原句。若维护成功提取该事实，长期召回仍可带着证据和来源把它补回。这里应检查实际召回结果；不能把模型可能提取的内容当成保证必记住的内容。

维护至多发起一次有输入、输出和超时上限的模型请求，只接受证据确实出现在用户原文、value 又确实出现在证据中的自动事实。工具和 assistant 的陈述不会自动成为用户事实。相同逻辑 key 的新来源可更新旧值；手动增改和删除有水位保护，避免迟到的旧维护覆盖修改或复活已删项。删除事实保留原始聊天，也不撤回已提交 run 的记忆快照，不能当作彻底删除个人信息。

Runtime 提交时把历史、摘要与召回事实放入 `AgentRun.memoryContext` 并随检查点持久化；恢复继续使用原快照，运行途中不会不断拼入其他并发请求的新历史。本轮 `messages` 只保存自己的问题、调用和结果，避免每次归档都复制整个会话。并发轮次按独立 turnId 追加，不再用整份会话 `load → save` 覆盖，解决了旧的丢更新问题；并发启动的请求仍可能互相看不到尚未完成的回答。

成功或有答案的 EXPIRED 运行先提交终态检查点，再按 runId 幂等归档本轮。归档间隙崩溃可在下次启动从已提交终态补齐；启动不重放工具，也不自动调用模型维护。摘要/事实维护失败保留原文与待处理水位，不丢已完成答案；可在下一轮完成时或显式维护接口重试。

记忆帮助模型理解背景，不构成工具、写入或审批授权。原文、摘要和事实的作用还应区分于 RAG：RAG 检索知识库资料，长期会话事实主要记录当前会话中的用户偏好与明确陈述。

对应测试：[ConversationMemoryTest](../../aihub-rag/src/test/java/com/aihub/rag/memory/ConversationMemoryTest.java)、[ConversationMemoryControllerTest](../../aihub-rag/src/test/java/com/aihub/rag/memory/ConversationMemoryControllerTest.java)、[ContextAssemblerTest](../../aihub-rag/src/test/java/com/aihub/rag/memory/ContextAssemblerTest.java)。存储、接口与限制见 [记忆与上下文设计](../design/记忆与上下文设计.md)。

### 4.4 为什么继续引入 Runtime

同步循环能够展示工具调用，并在一轮结束时持久化会话，但请求执行期间仍缺少一个独立、逐步保存的任务对象。审批、取消、恢复和过程查询需要明确的运行生命周期。

Runtime 保留消息循环的原理，将进度交给 `AgentRun` 和 `RunStore` 管理。两个入口共享记忆与上下文组装，执行生命周期仍不同：只有 Runtime 提供逐步检查点、写工具审批及显式恢复。

<a id="runtime"></a>
## 5. Runtime：状态、对象与关键方法

主要文件：[AgentRuntime](../../aihub-rag/src/main/java/com/aihub/rag/runtime/AgentRuntime.java)、[AgentRun](../../aihub-rag/src/main/java/com/aihub/rag/runtime/AgentRun.java)、[RunState](../../aihub-rag/src/main/java/com/aihub/rag/runtime/RunState.java)、[RuntimeController](../../aihub-rag/src/main/java/com/aihub/rag/runtime/RuntimeController.java)。

### 5.1 `AgentRun` 保存了什么

| 字段 | 作用 | 为什么需要它 |
|---|---|---|
| `id / kbId / conversationId / question` | 运行身份、资料范围、会话与用户任务 | 查询、继续会话、工具上下文和恢复入口 |
| `messages` | 本轮原始问题、模型消息与完整工具结果 | 从已有观察继续执行，保留未经上下文压缩的轨迹 |
| `memoryContext` | 提交时的历史、摘要和长期召回事实快照 | 重启恢复仍使用同一背景，避免被其他并发会话轮次改变 |
| `plan` | 结构化计划 | 提示当前目标、展示进度 |
| `pendingApprovals` | 尚待决策的调用 ID | 未授权调用不能因恢复而被执行 |
| `pendingResults` | 已获得但尚未整批回填的结果 | 保持工具批次完整 |
| `toolExecutions` | 意图、参数、幂等键、确认结果 | 判断是否可以继续或需要核实 |
| `modelCalls / toolCalls / tokensEstimated` | 执行用量 | 预算检查 |
| `state / answer / error` | 生命周期和结果 | 对外查询与终止控制 |
| `events` | 带序号的过程记录 | 观察与断线后重放 |
| `lock / cancelRequested` | 进程内互斥与取消标记 | 防止重复驱动；它们不随 JSON 持久化 |

### 5.2 状态含义

| 状态 | 含义 | 后续动作 |
|---|---|---|
| `QUEUED` | 已创建，等待驱动 | 调度驱动线程 |
| `PLANNING` | 生成计划 | 解析计划，转入执行 |
| `ACTING` | 请求模型或推进工具调用 | 继续、挂起或结束 |
| `WAITING_APPROVAL` | 存在待审批调用 | 调用审批接口 |
| `NEEDS_RECONCILE` | 写入效果未知 | 只读核实或人工记录已核实结果 |
| `INTERRUPTED` | 执行中断 | 显式 `resume` |
| `SUCCEEDED` | 模型返回无工具调用的答案，运行结束 | 业务正确性另行判定 |
| `FAILED` | 执行出现失败且没有待核实写入 | 查询错误；当前终态不再恢复 |
| `CANCELLED` | 用户取消 | 保持终态；未知写入仍可补录核实事实 |
| `EXPIRED` | 预算耗尽后的受控结束 | 查询答案或收尾错误；当前终态不再恢复 |

`RunState` 定义枚举，`AgentRun.transition` 更新字段。合法操作的条件主要在 Runtime 各入口检查，并没有一个覆盖所有允许边的通用状态转换矩阵。

### 5.3 按方法读主循环

```text
RuntimeController.submit
  → AgentRuntime.submit：创建运行、加入初始消息、保存检查点
  → submitDrive：投递驱动任务
  → drive：获取单 run 锁、解析工具表、循环推进
  → step：检查状态，优先补齐旧工具批次
      → planning：尚无计划时生成计划
      → acting：检查预算，请求模型，处理工具或答案
```

`drive` 每次获得驱动权后解析一次可用工具，避免每轮都进行 MCP 握手。审批或后续恢复可能重新解析工具，因此“本次驱动内稳定”不能扩展为“整个任务终身冻结工具版本”。

### 5.4 并发控制的保证范围

同一个 run 使用 `ReentrantLock` 串行推进，模型调用期间也持锁。不同 run 可以占用不同驱动线程；工具在独立 worker 池执行。

`approve` 和 `resume` 使用 `tryLock`，忙时抛出状态错误供 HTTP 层返回冲突，调用方需要稍后重试。取消通过标记在步骤边界生效。

这把锁只对当前进程内的对象有效。多个实例同时读取同一数据库时，没有分布式租约阻止它们分别驱动同一个 run；改为 PostgreSQL 不会自动获得跨实例执行所有权。

### 5.5 API 快照与完整运行对象

Controller 返回 `RunView`，其中包含用于继续会话的 conversationId，不直接返回含完整 messages 与 memoryContext 的 `AgentRun`，以减少大量工具输出和内部提示词向普通查询暴露。待核实调用仍会包含核查所需参数。

这是一层输出裁剪，不等于已经建立用户级资源授权。当前接口没有完整的“哪个用户能查看或审批哪个 run”的归属模型。

<a id="tools"></a>
## 6. 工具定义、注册、MCP 与参数校验

### 6.1 一个工具的最小契约

主要文件：[RuntimeTool](../../aihub-rag/src/main/java/com/aihub/rag/runtime/RuntimeTool.java)、[ToolSpec](../../aihub-rag/src/main/java/com/aihub/rag/runtime/ToolSpec.java)、[ToolContext](../../aihub-rag/src/main/java/com/aihub/rag/runtime/ToolContext.java)。

```java
public interface RuntimeTool {
    ToolSpec spec();
    String execute(Map<String, Object> args, ToolContext ctx) throws Exception;
    default Optional<String> recoverResult(
            Map<String, Object> args, ToolContext ctx) throws Exception {
        return Optional.empty();
    }
}
```

这是接口核心结构的节选；`Map`、`Optional` 的 import 省略。

`spec` 提供名称、说明、参数结构与副作用声明；`execute` 执行业务；`recoverResult` 只读核查过去的执行结果。默认空值表示无法确认，不表示确定未执行。

`ToolContext` 传递运行 ID、知识库 ID、幂等键。工具接收业务上下文，不直接获得整个 `AgentRun`；运行状态和消息提交由 Runtime 集中负责。

内置工具包括 `calculator`、`kb_search`、`search_tickets` 和 `create_ticket`。其中创建工单会提交 PostgreSQL 业务记录，并声明 `sideEffect=true`。

### 6.2 工具定义怎样进入模型请求

以创建工单为例，以下是简化后的模型可见定义：

```json
{
  "type": "function",
  "function": {
    "name": "create_ticket",
    "description": "创建一张运维工单，需要人工审批",
    "parameters": {
      "type": "object",
      "properties": {
        "title": {"type": "string"},
        "detail": {"type": "string"},
        "severity": {"type": "string"}
      },
      "required": ["title"]
    }
  }
}
```

工具说明影响模型选择，Schema 帮助模型表达参数；应用仍要校验。`CreateTicketTool` 会检查标题非空，并限制严重程度为 `low / medium / high`。

当前 Runtime 没有完整的通用 JSON Schema 校验器，主要检查参数 JSON 能否解析，再由各工具处理具体约束。不能声称发送 Schema 后就能保证所有输出符合类型和业务规则。

### 6.3 注册表与适配器

[ToolRegistry](../../aihub-rag/src/main/java/com/aihub/rag/runtime/ToolRegistry.java) 先汇总 `ToolSource` 提供的工具，再用内置实现补齐。同名时，来源工具优先。

这一点解释了为什么项目同时存在内置 `KbSearchTool` 和 MCP 的 `kb_search`：默认发现成功时使用 MCP 来源，发现失败或关闭来源时才使用内置兜底。讨论一次实际调用时，应先确认采用了哪个实现。

[McpToolSource](../../aihub-rag/src/main/java/com/aihub/rag/runtime/tools/McpToolSource.java) 将远端工具包装为 `RuntimeTool`。Runtime 处理统一接口，HTTP 与 JSON-RPC 细节留在 [McpClient](../../aihub-rag/src/main/java/com/aihub/rag/agent/McpClient.java)。这是适配器隔离协议的具体例子。

### 6.4 项目实际使用的 MCP 链路

```text
initialize
  → notifications/initialized
  → tools/list
  → 将工具定义转换为 Function Calling 定义
  → 模型提出调用
  → tools/call
  → 将 content 中的文本交给 Runtime
```

客户端检查 JSON-RPC 版本、请求 ID、错误对象以及工具 `isError`。自托管服务提供 `kb_search`，采用无状态 HTTP POST 与 JSON 响应，协议版本常量为 `2024-11-05`。

这里可以声称实现了当前代码中的 MCP 工具发现与调用子集。完整的多客户端会话、所有传输形式和其他协议能力需要另行验证。源码：[McpServerController](../../aihub-rag/src/main/java/com/aihub/rag/agent/McpServerController.java)。

### 6.5 MCP 不能自动继承本地安全保证

有两个值得在阅读源码时主动发现的边界：

1. 内置 `KbSearchTool` 用 `ToolContext.kbId` 约束知识库，拒绝模型请求其他库。当前 MCP 适配器直接转发参数，没有统一注入或核对运行绑定的 kbId；自托管服务只检查传入的知识库是否存在。因此，不能把内置工具的检查扩写为所有工具路径的资源隔离。
2. 当前 MCP 适配器创建的 `ToolSpec` 将 `sideEffect` 标为 false，审批要求主要依赖本地配置补充；也没有把 `ToolContext` 的幂等键传给远端。接入外部写工具时，需要明确审批、去重与结果查询契约，现有本地工单保证不会自动覆盖远端。

这些是当前实现的限制。本指南记录它们用于理解和面试讨论，不包含相应业务代码改造。

<a id="parallel"></a>
## 7. 多工具并行与消息一致性

### 7.1 并行发生在哪里

当一轮返回多个调用且无需审批时，`executeBatch` 可以将它们提交到 worker 池。驱动线程按照原调用列表等待和接收结果。

```text
模型给出：call_A、call_B、call_C
实际完成：call_C、call_A、call_B
消息回填：call_A、call_B、call_C
```

协议关联的核心是 ID 和完整配对；项目另外选择原序回填，使消息和事件顺序更稳定。原序等待不妨碍工具计算并行，但会让后面已完成结果的处理等待前面的慢调用。

一轮并行适合没有先后数据依赖的调用。例如“分别查询两类已有记录”。如果创建工单的参数依赖检索结果，应先取得资料，再让模型生成后续调用。Runtime 没有自动推导工具间数据依赖。

### 7.2 状态由谁修改

```text
驱动线程：保存调用意图
worker：执行工具，返回 ToolOutcome
驱动线程：acceptOutcome，保存确认结果
驱动线程：materializeBatch，整批追加 tool 消息
```

这里的集中提交降低了多个 worker 同时改写消息、计划和快照的复杂度。工具执行本身仍可能修改它拥有的业务存储。

### 7.3 为什么不能只补一半消息就继续问模型

例如 assistant 提出了 A、B 两个调用，但 messages 只追加 A 的结果。下一次模型请求会跨过一个尚未解决的调用，恢复和错误分析也会失去明确边界。

项目将已获得结果先放在 `pendingResults`。`materializeBatch` 检查本批每个调用都有结果后，再按顺序追加消息。`step` 也优先调用 `restoreBatch`，补齐旧批次后才允许进入后续模型请求或预算收尾。

模型提供的调用 ID 在执行前检查：空 ID、批内重复 ID、与先前调用重复的 ID 都会被拒绝，避免结果关联和幂等身份混乱。

源码定位：`AgentRuntime.executeBatch / acceptOutcome / materializeBatch / unresolvedCalls / validateCallIds`。

代表测试：[AgentRuntimeTest](../../aihub-rag/src/test/java/com/aihub/rag/runtime/AgentRuntimeTest.java) 中的 `parallelToolCallsKeepOrderAndPairing`、`batchApprovalMaterializesInOriginalOrder`；[RuntimeIdempotencyTest](../../aihub-rag/src/test/java/com/aihub/rag/runtime/RuntimeIdempotencyTest.java) 中的 `duplicateCallIdsAreRejectedBeforeExecution`。

<a id="approval"></a>
## 8. 人工审批：授权和执行结果分别记录

### 8.1 审批要求来自哪里

`ToolRegistry.needsApproval` 使用下面的条件：

```text
工具声明 sideEffect=true
    或
工具名位于 RuntimeSettings.approvalTools
```

本地 `create_ticket` 即使从配置名单中移除，仍因副作用声明需要审批。审批条件由应用控制，模型输出不构成批准证据。

### 8.2 一批中只要有一个调用需要审批，整批先挂起

假设一轮提出 A 检索、B 创建、C 创建。当前实现会把 A、B、C 全部放入 `pendingApprovals`，在执行前保存 `WAITING_APPROVAL`。

这个策略避免开始挂起时已经执行半个批次，代价是同批只读调用也需要逐个处理。它比“只挂起写工具”更保守，面试时要按实际代码描述。

### 8.3 每次批准只处理对应调用

`approve` 检查运行状态和调用 ID。批准时先保存意图，再执行指定工具；拒绝时写入“用户拒绝执行该操作”作为该调用结果。

部分审批的示例：

```text
批准 B：B 已执行，结果暂存在 pendingResults
拒绝 C：C 不执行，拒绝成为工具结果
处理 A：本批最后一个待决策调用完成
全部结果齐全：按 A、B、C 顺序回填，继续请求模型
```

后续拒绝 C 不会回滚之前批准的 B。当前没有批次事务或补偿工具。因此，“整批先挂起”不能被解释为“整批原子提交”。

### 8.4 审批接口返回也不等于业务任务完成

批准只说明执行授权已给出。工具可能失败，写入可能未知，模型还可能需要后续步骤。判断任务是否完成，要继续观察运行状态、工具记录与业务结果。

拒绝结果回传给模型，目的是让模型依据真实授权结果调整行为。提示词要求它不要反复尝试，但当前没有面向业务意图的永久拒绝去重；它仍可能提出带新 ID 的类似调用，只是又需要经过审批。

源码定位：`AgentRuntime.acting / approve`。重点测试为 `writeToolWaitsForApprovalThenExecutes`、`rejectedApprovalDoesNotExecute` 和 `partialApprovalSurvivesRestartWithoutReexecutingCompletedCall`。

<a id="recovery"></a>
## 9. 幂等与未知写入：最值得讲透的难点

### 9.1 为什么普通异常处理不够

一次写调用的真实业务效果和应用收到的结果之间，可能出现网络错误、进程退出或检查点保存失败。

```text
保存执行意图 → 调用工具 → 业务写入成功 → 保存确认结果
                                    ↑
                          此时退出就留下未知窗口
```

收到异常并不能推出业务没有发生。如果直接把所有错误作为普通 tool 结果交给模型，它可能换参数或新调用 ID 再写一次。

### 9.2 三个层次分别负责什么

| 机制 | 所有者 | 解决的问题 |
|---|---|---|
| 调用身份与意图 | Runtime | 记录准备执行的具体动作 |
| 按键去重与业务结果 | 业务工具 / 业务存储 | 同一个操作身份重复到达时复用已有结果 |
| 只读或人工核实 | 工具与操作者，Runtime 记录结论 | 处理执行结果无法确认的窗口 |

一个稳定字符串本身不能防止重复写入，必须有业务存储按该键执行去重。

### 9.3 幂等键为什么由运行时生成

[ToolContext.forCall](../../aihub-rag/src/main/java/com/aihub/rag/runtime/ToolContext.java) 使用 runId、分隔符和 toolCallId 计算 SHA-256。

同一调用恢复时保持相同键；不同调用即使参数相同，也有不同身份。因此它提供的是调用级去重，模型用新 ID 再提出同样业务操作，并不会自动按业务含义去重。

键不采用模型参数，是为了让执行器拥有稳定调用身份。`TicketStore` 将工单与幂等键放在同一次 INSERT 中提交，由数据库唯一约束处理同键并发；遇到重复键后读取原记录并核对参数。同键不同参数会被拒绝，业务记录与去重凭证在重启后仍可查询。

源码：[TicketStore](../../aihub-rag/src/main/java/com/aihub/rag/runtime/tools/TicketStore.java)、[CreateTicketTool](../../aihub-rag/src/main/java/com/aihub/rag/runtime/tools/CreateTicketTool.java)。

### 9.4 执行前后分别保存什么

[ToolExecution](../../aihub-rag/src/main/java/com/aihub/rag/runtime/ToolExecution.java) 保存调用 ID、工具名、参数、幂等键、副作用标记和状态。

```text
INTENT：已记录准备执行，尚无确认结果
RESULT：已获得并记录结果
UNKNOWN：写入可能发生，当前无法确认
```

`prepareIntent` 成功保存检查点是执行前提。`invoke` 返回结果；`acceptOutcome` 更新确认状态并保存。写工具执行异常会被保守地视为未知，即使某些异常实际上发生在业务写入前，也可能需要核实。

结果保存失败时，不能用一个新的 FAILED 快照覆盖可能已经提交的结果凭证；SQL 调用报错也可能发生在数据库已提交但确认结果未返回之后。项目停止驱动，保持待核实或中断状态，后续重新读取和核查。

### 9.5 用故障窗口表理解恢复

| 故障发生位置 | 恢复可见信息 | 当前处理原则 |
|---|---|---|
| 尚未批准写调用 | 待审批 ID，未产生已授权意图 | 保留审批要求 |
| 意图保存失败 | 最后快照可能仍是待审批 | 当前调用不执行，停止推进 |
| 意图已保存，工具尚未执行 | 有意图，无结果 | 与“已写但没结果”无法区分，保守核实 |
| 业务已写，结果未保存 | 有意图，无结果 | 进入 NEEDS_RECONCILE，禁止直接重放写入 |
| 结果已保存，消息尚未回填 | RESULT 凭证存在 | 复用结果，补齐消息 |
| 只读工具尚未得到结果 | 未完成的只读调用 | 在当前审批策略允许时可以重新执行 |
| 部分审批后退出 | 已完成结果和剩余待审批 ID | 不重做已完成调用，不提升未授权调用 |

### 9.6 启动扫描、resume 与 reconcile

启动只加载与分类，不自动执行工具：未知写入优先进入 `NEEDS_RECONCILE`；纯待审批运行继续等待；其他未完成运行标记为 `INTERRUPTED`。

显式 `resume` 会先恢复旧批次。对写调用调用 `recoverResult` 进行只读查询；找不到凭证时继续等待核实。查询返回空值不能证明“从未执行”。

人工 `reconcile` 记录外部已经核查的结果，同结果重复提交幂等，不允许覆盖已确认结果。核实结束后仍需要显式 resume；如果还有未授权调用，会继续等待审批。

已取消的运行可以记录未知写入的核实事实，状态仍保持 CANCELLED，不重新驱动模型或工具。取消停止未来推进，不会撤销已产生的业务效果。

### 9.7 SQL 检查点与旧文件导入的保证范围

[JdbcRunStore](../../aihub-rag/src/main/java/com/aihub/rag/runtime/JdbcRunStore.java) 通过 [JdbcRecordStore](../../aihub-rag/src/main/java/com/aihub/rag/store/JdbcRecordStore.java) 把完整运行 JSON 保存到 PostgreSQL。单次检查点是一行记录的原子提交；提交失败向 Runtime 传播，不回退成只写内存或本地文件。缓存保留当前进程内同一 run 的对象身份与互斥锁。

本地工单与幂等键也已持久化，因此重建 `TicketStore` 后仍可查询同一次调用的结果。不过，保存意图、创建工单、保存运行结果仍是不同 SQL 提交，当前没有把它们绑定成一个事务。写入与结果之间的未知窗口仍需核实，外部工具的保证也取决于对方契约；没有跨系统 exactly-once 或多实例租约。

`aihub.runtime.store-dir` 当前只用于导入旧 `*.json`：已有 SQL 记录优先，缺失记录才导入，原文件保留。新增导入文件必须是合法 ID、文件名与内容 ID 一致的普通文件，且不超过 64MiB；损坏的待导入记录会阻止启动，避免静默遗失审批或写入凭证。SQL 已有可信记录时，不会被损坏的旧副本覆盖。

[FileRunStore](../../aihub-rag/src/main/java/com/aihub/rag/runtime/FileRunStore.java) 保留为旧机制测试实现，不再注册为生产存储。旧测试 `repeatedResumeDoesNotDuplicateWrite` 仍验证文件窗口；新版 [JdbcRunStoreTest](../../aihub-rag/src/test/java/com/aihub/rag/runtime/JdbcRunStoreTest.java) 同时重建 SQL 运行存储和工单存储，验证只读核实不会再次创建工单。

数据库本身的断电持久性取决于 PostgreSQL 提交和服务器配置。应用没有另外建立独立的可靠事件日志，也不能仅凭一项重启测试声称所有崩溃、所有事件都不丢。

### 9.8 阅读一个反例测试的方法

对照 [RuntimeIdempotencyTest](../../aihub-rag/src/test/java/com/aihub/rag/runtime/RuntimeIdempotencyTest.java) 与 [JdbcRunStoreTest](../../aihub-rag/src/test/java/com/aihub/rag/runtime/JdbcRunStoreTest.java)，依次回答：

1. `FailingStore` 把失败插入了意图保存还是结果保存？
2. 断言读取的是旧内存对象，还是重新从持久化存储加载的 run？
3. 写入次数和工单数量有没有直接检查？
4. 恢复是否只查业务凭证？有没有额外请求模型？
5. 如果把未知写入改成直接重做，哪个断言会失败？

掌握这五点后，就能从“知道幂等”进到“能解释具体故障语义”。

<a id="control"></a>
## 10. 规划、预算、上下文、取消与事件

### 10.1 计划是软提示

`planning` 请求模型返回最多五步的结构化计划。解析失败会退化为单步计划。`messagesForModel` 临时添加当前计划步骤，`markStepDone` 按工具名匹配待完成项。

计划没有强制绑定每一轮调用。模型可以提前回答，剩余步骤会标为跳过。因此它提供任务提示与进度展示，不能当成严格计划执行率或多步规划正确性的保证。

### 10.2 四维预算如何工作

| 维度 | 主要针对什么 | 当前边界 |
|---|---|---|
| 模型调用次数 | 多轮循环过长 | 包含规划；收尾可能再多一次 |
| 工具调用次数 | 反复执行或单轮调用过多 | 按批次边界检查，可能超出一批 |
| 累计 Token 估算 | 一次任务多次调用的估算消耗增长 | 按各次请求与响应的序列化字符数 / 4 粗估累计，不是单次窗口上限或账单 |
| 墙钟总时长 | 少量但很慢的步骤 | 边界检查，不能立即打断长时间远端调用 |

默认值由 [RuntimeSettings](../../aihub-rag/src/main/java/com/aihub/rag/runtime/RuntimeSettings.java) 给出：8 次模型、8 次工具、16000 估算 Token、120000ms。检查主要发生在 `acting` 开始处；规划和旧批次恢复不构成严格的统一费用硬门禁。

耗尽后 `wrapUp` 去掉工具定义，让模型根据已有信息收尾，最后标记 EXPIRED。收尾调用失败会记录错误，所以“强制收尾”也不能保证远端必定返回有效答案。

当前 YAML 和 Runtime 读取者已经统一使用 `aihub.runtime.*`。实验可使用 `--aihub.runtime.max-model-calls=...` 等实际键，通过 API 返回的 budget 核对；`store-dir` 是旧文件导入目录，当前检查点数据源由 `spring.datasource.*` 或对应 `AIHUB_POSTGRES_*` 环境变量配置。

### 10.3 原文保存、单次上下文与累计预算是三件事

原文负责恢复与追溯，所以完整写入数据库；模型输入负责本次推理，所以由两个入口共用的 `ContextAssembler` 投影。它把可信 system 和当前计划提示、摘要/长期事实、最近完整历史轮、本轮原文组装起来，工具 schema 也计入预算。摘要和事实放在明确标注的 user 数据消息中，旧历史里的 system 提示不继承。

默认上下文配置为 `context-window-tokens=32768`、`output-reserve-tokens=4096`，可用于输入的预算是二者之差；每次请求还用 `max_tokens` 限制输出。这里的输入计数采用序列化 messages/tools 的 **UTF-8 字节数加封装余量**作保守估算，并非 Qwen 的精确 tokenizer，也不是供应商 usage。

超预算时依次处理：先缩短很长的工具结果文本，再淘汰最早的完整历史轮，接着整批移除本轮较早且已闭合的 `assistant.tool_calls + 全部 tool 结果`；最后可缩短摘要、事实及剩余工具文本。最新工具批次的调用及结果 ID 保留完整，文本截短和本轮批次省略会标记，原文始终不改；当前用户问题和工具 schema 不暗中裁剪，仍放不下就报明确错误。

例如同一轮查询十次工具，不能为了凑长度从第五条 tool 结果开始保留。应保留合法配对的一批或多批结果；被省略的完整原文仍在会话/检查点里。压缩保持协议合法，不代表保留了全部业务信息；精确 token 校准与摘要、召回的信息损失评测仍需继续。

这套单次输入边界独立于 `RuntimeSettings.maxTokens`：后者仍按字符数 / 4 累计任务估算消耗，用来控制多轮运行。记忆维护是有独立输入/输出/超时上限的附加请求，经过网关，但不计入 run 的 modelCalls/tokensEstimated；核对成本应结合网关实际 usage。两种估算都不能直接当作供应商费用硬限额。

### 10.4 取消的可观察语义

`cancel` 设置 `cancelRequested`，短时间尝试获取 run 锁；拿到锁可结束运行，拿不到则由驱动线程在后续边界处理。

取消请求返回不等于所有远端操作立即停止。已执行写入不会自动回滚，模型阻塞调用也没有完整的立即取消传播。分析时应分别检查用户请求、运行状态和外部业务效果。

### 10.5 SSE 事件重放与流式生成

Runtime 事件使用递增序号，接口支持 `after` 和 `Last-Event-ID`，重连时读取序号更大的事件。事件随 run 的 JSON 检查点提交到 PostgreSQL，持久程度继承该检查点的提交边界。

Runtime 的模型调用使用 `stream=false`。它通过 SSE 展示状态与工具轨迹，不能据此声称模型答案在这里逐 Token 生成。知识库问答的生成 SSE 是另一条链路。

事件可重放不代表工具会重新执行，也不构成独立可靠消息日志。客户端断开事件连接不会自动取消运行。

<a id="rag"></a>
## 11. RAG、缓存与检索评测

### 11.1 入库：把文档变成可检索片段

入口为 [KbController](../../aihub-rag/src/main/java/com/aihub/rag/api/KbController.java)，后台流水线为 [IngestionService](../../aihub-rag/src/main/java/com/aihub/rag/ingest/IngestionService.java)。

```text
UPLOADED → PARSING → CHUNKING → EMBEDDING → INDEXING → READY
                    任意步骤出错 → FAILED，记录错误
```

文件通过 Tika 抽取文字；直接提交的文本进入后续处理。[Chunker](../../aihub-rag/src/main/java/com/aihub/rag/ingest/Chunker.java) 识别 Markdown 标题，维护标题路径，再按字符长度拆片。默认目标长度 600 字符、重叠参数 60；重叠发生在超长文本的滑窗拆分中，不能推断所有相邻片段都严格重叠 60 字符。

切片太大增加无关内容和输入成本，太小容易丢上下文。标题路径提供小节信息，但没有实现完整的“检索子块、回填父块”结构，也没有 PDF 页码级引用。

Embedding 默认使用 1024 维向量。[JdbcVectorStore](../../aihub-rag/src/main/java/com/aihub/rag/search/JdbcVectorStore.java) 将向量以 JSON 文本存入 PostgreSQL；查询时读取该知识库 READY 文档的向量，在 Java 中计算余弦，再排序取前 K。长期事实也采用 JSON 文本与 Java 余弦排序，但限定在当前会话、默认最多 200 个有效事实。两者都没有使用 pgvector、HNSW、Milvus 或数据库 ANN 检索。知识库查询计算约为 `O(N×D)`，另有 `O(N log N)` 排序及数据库读取开销。

[JdbcRagStore](../../aihub-rag/src/main/java/com/aihub/rag/store/JdbcRagStore.java) 将元数据、切片和资料 revision 保存到 PostgreSQL，相关元数据变更与 revision 在同一事务内提交；原始上传先保存为 `document_source`，再提交进程内异步入库任务。向量、关键词索引和最终 READY 状态仍分步更新，没有覆盖 PostgreSQL 与 Lucene 的统一事务。检索只允许 READY 文档提供资料，启动时根据 READY 切片重建磁盘 Lucene 索引。

服务重启后，未完成入库标记为 FAILED，保留原始文本或文件。使用 `POST /v1/kb/{kbId}/documents/{docId}/retry` 可以保持原 docId，显式重新处理已保存资料；当前不自动重跑模型调用，也没有持久消息队列。没有成功保存原资料的请求仍需要重新上传。

### 11.2 查询：召回、融合、精排、生成

核心文件：[RagChatService](../../aihub-rag/src/main/java/com/aihub/rag/chat/RagChatService.java)、[KeywordSearcher](../../aihub-rag/src/main/java/com/aihub/rag/search/KeywordSearcher.java)、[RrfMerger](../../aihub-rag/src/main/java/com/aihub/rag/search/RrfMerger.java)。

```text
问题向量 → PostgreSQL 向量读取与余弦召回 ─┐
                        ├→ RRF → 可选精排 → 来源与提示词 → 网关生成
问题分词 → Lucene BM25 ──┘
```

向量有助于处理不同措辞；BM25 提供错误码、型号等词项信号。两者可能互补，具体收益需要在语料中测量。当前 `retrieve` 中两路调用是先后进行的，双路不意味着代码已经并行召回。

默认两路各取 20 条。RRF 去重融合后截取候选，精排对这些候选重新排序，最后默认给生成提供 4 条来源。候选融合、排序评测窗口与生成来源数量应分别理解。

RRF 使用：

```text
score(d) = Σ 1 / (60 + rank_i(d))
```

例如片段在两路分别排第 2、第 5，贡献是 `1/62 + 1/65`。它避免直接混合余弦与 BM25 原始分数，代价是丢失分数间隔信息；k、候选数量仍然需要验证。

FULL 模式尝试 Rerank，失败或返回不可用结果时保留融合排序。报告使用 `rerankApplied` 说明是否实际采用精排，配置启用不能代替执行证据。

### 11.3 引用与答案质量

项目将来源编号注入提示词，返回文档名、标题路径和片段摘要。当前 `Source.snippet` 最多取前 200 字符，生成提示词和检索工具使用这段文本，命中长切片后仍可能截掉答案。

有 `[1]` 表示模型输出了引用标记，不能直接证明每个结论受到资料支持。评价时应区分检索相关性、上下文充分性、回答事实正确性与引用忠实度。

### 11.4 语义缓存的真实调用顺序

```text
归一化精确匹配
  → 命中：直接返回完整答案与来源
  → 未命中：计算问题向量，尝试语义匹配
      → 命中：复用答案与来源
      → 未命中：检索、精排、生成，满足条件后回填
```

精确命中可以跳过 Embedding；语义命中仍需要得到问题向量。缓存作用在知识库问答入口，当前没有包住整个 Agent Runtime 的工具循环。

[InMemorySemanticCache](../../aihub-rag/src/main/java/com/aihub/rag/cache/InMemorySemanticCache.java) 按知识库、资料 revision 和生成模型隔离，采用 TTL、LRU 和数字锚点约束。阈值默认 0.92，是待语料校准的参数；相似文本可能代表不同业务含义。

RAG 客户端要求上游流出现 `[DONE]` 才正常返回，完整生成后才保存答案。revision 比较减少旧结果回填，但比较与写入之间没有统一事务，不能声称强一致资料快照。

### 11.5 四模式消融与指标口径

| 模式 | 实际路径 |
|---|---|
| FULL | 向量 + BM25 + RRF + 尝试精排 |
| NO_RERANK | 向量 + BM25 + RRF |
| VECTOR_ONLY | 仅向量 |
| BM25_ONLY | 仅关键词，不调用 Embedding、向量检索和精排 |

[EvalMetrics](../../aihub-rag/src/main/java/com/aihub/rag/eval/EvalMetrics.java) 的 `recallAtK` 是前 K 位命中任一 golden 则记 1，再对问题平均。单 golden 时是命中率；多个相关片段时，它不计算命中相关片段占全部相关片段的比例。

`MRR@10` 取前十名首个 golden 的排名倒数，再求平均。正确片段排第二，单题贡献 0.5；排第八，贡献 0.125；未进入前十则为 0。因此生成只用 4 条来源时，仍需要保留至少 10 条排名供评价。

[EvalService](../../aihub-rag/src/main/java/com/aihub/rag/eval/EvalService.java) 同一问题复用一次查询向量，并把已经评分的 `RetrievalOutput` 交给生成，绕过答案缓存，避免评测排序与答案来自不同次检索。

只有 FULL 且启用 judge 时计算答案正确率，其他返回 null 表示未测。裁判输出格式非法会使评测失败，不能当成普通答错。合成问题和模型裁判仍有偏差，需要人工核查、开放问题和独立测试集补充。

<a id="support"></a>
## 12. 工作流与模型网关：配套工程的重点

### 12.1 DAG 调度为什么值得讲

[WorkflowEngine](../../aihub-rag/src/main/java/com/aihub/rag/workflow/WorkflowEngine.java) 根据显式依赖找到就绪前沿，一批提交多个节点，再等待本批结果。当前是批次屏障推进，并非某个节点完成后立即持续调度全部下游。

普通节点需要前驱边都已解决，且至少有一条活跃成功边；条件节点的未选择边视为 SKIPPED，跳过会传播到没有活跃输入的后继。汇聚节点仍可被另一条有效分支触发。

协调线程和节点 worker 分池，避免协调任务占满固定池后等待同池子任务的饥饿死锁。当前各 4 个线程，使用的是平台线程池。

### 12.2 超时与迟到结果

节点提交时确定 deadline，包含 worker 排队时间；计算结果携带 completedAt。协调线程既限制 Future 等待时间，也检查实际完成时间。

反例：A 很慢，协调线程先等待 A；B 的截止时间是 100ms，实际在 150ms 完成。300ms 后再读取 B 的 Future 时，它已经完成，但仍应判超时。只检查“Future 是否完成”会错过这个问题。

`cancel(true)` 是中断请求，任务可能继续返回。worker 只返回计算结果，协调线程决定是否提交，因此迟到返回不能按正常成功路径覆盖输出。这个保证不撤销工具已产生的外部副作用，也不约束任意插件直接修改共享状态。

工作流将 DSL、输入、执行上下文、节点状态与输出、尝试次数和事件保存到 PostgreSQL。进程重启后，原 RUNNING 运行标记为 INTERRUPTED，等待显式 `POST /v1/workflow/runs/{runId}/resume`；恢复保留已成功输出，重置其他节点并重算分支，不自动重跑。

恢复前重新读取 SQL 检查点，避免用陈旧内存覆盖可能已成功提交的结果；最终状态在对应检查点成功提交后才对查询者发布。节点仍需只读或业务幂等，因为节点外部副作用与运行检查点没有共同事务。

代表测试：[WorkflowEngineTest](../../aihub-rag/src/test/java/com/aihub/rag/workflow/WorkflowEngineTest.java) 的 `manyConcurrentRunsCannotStarveNodeWorkers`、`timedOutAttemptCannotCommitLateOutput` 和 `completedSiblingStillFailsWhenItFinishedAfterItsOwnDeadline`；跨重启的检查点与事件恢复见 [WorkflowPersistenceTest](../../aihub-rag/src/test/java/com/aihub/rag/workflow/WorkflowPersistenceTest.java)。

### 12.3 网关各机制解决不同问题

| 机制 | 当前实现要点 | 应理解的取舍 |
|---|---|---|
| 路由 | model 映射到 provider，备用目标同时映射模型名 | 不同供应商模型名称不能直接通用 |
| 令牌桶 | apiKey + model；容量 qpm，补充速率 qpm/60 | 允许积累后的突发，不是固定窗口计数 |
| 重试 | 对指定状态码和网络失败设置尝试与退避分支 | 失败分类、总耗时和上游建议等待需一起考虑 |
| 熔断 | Resilience4j 按供应商包装调用 | 需要明确定义哪些结果算失败 |
| 降级 | 按配置尝试备用 provider/model | 默认备用链为空；能力存在不代表实际配置已启用 |
| SSE | `SseEmitter` + JDK HttpClient 转发 data | 流建立后的错误不能直接拼接另一模型答案 |
| 用量记录 | 请求路径入队，后台写 JSONL | 可减轻写盘耦合，但不是可靠计费系统 |

### 12.4 当前源码中必须讲准确的缺口

在 [OpenAiProxyService](../../aihub-gateway/src/main/java/com/aihub/gateway/service/OpenAiProxyService.java) 中能直接定位：

- 熔断器包装 `HttpClient.send`，HTTP 500 是正常返回的响应，状态码判断位于包装外，没有配置相应结果失败判定；SSE 后续读取失败也不在 send 统计范围内。
- `backoff` 只解析整数秒的 Retry-After，并与本地退避取较小值，可能提前重试；不能声称完整遵守该头的等待要求。
- 网络 IOException 与 InterruptedException 的联合 catch 都设置中断标记，可能干扰原本的退避重试。
- 网关收到没有 DONE 的 EOF 仍记录 200；RAG 客户端另有完成校验，不能用后者替代网关自己的完整成功计量。
- SSE 泵使用平台线程池；当前没有代表性高并发容量结论或完整取消传播。

[JsonlUsageRecorder](../../aihub-gateway/src/main/java/com/aihub/gateway/usage/JsonlUsageRecorder.java) 使用无界队列，写盘异常可丢批次，关闭也没有可靠排空保证。它适合作为异步观察记录，不能宣称准确、不丢的账单流水。

面试可以解释这些缺口的责任边界与验证方式，当前指南不把修复建议写成已完成成果。

<a id="evaluation"></a>
## 13. Agent 评测：先核对业务结果，再解释数字

### 13.1 三层证据

| 层次 | 能证明什么 | 常见检查 |
|---|---|---|
| 单元与故障测试 | 特定机制在断言场景中按契约运行 | 消息完整、审批拒绝不写入、未知恢复不重放 |
| HTTP 集成 | 实际入口、序列化与执行链连通 | 提交、状态查询、审批、SSE、核实接口 |
| 真实模型固定任务 | 给定模型在给定任务和环境中的表现 | 工具、参数、业务记录、答案、成本与失败轨迹 |

把模型替换为本地协议桩有利于稳定复现执行器行为，但不能用它评价模型自主选择工具的质量。真实模型跑通一次也不能推出多实例恢复、长期可靠性或生产吞吐。

### 13.2 已有真实 Qwen 样本应该怎样介绍

已提交的 [评测说明](../evaluation/README.md)、[固定任务集](../evaluation/agent-tasks.json) 和 [逐题结果](../evaluation/runs/2026-11-29-agent/agent.json) 记录了一次真实 `qwen-plus` 实验。这是数据库持久化与记忆改造前的历史基线，使用当时的业务存储和文件检查点，不是当前持久化版本的重新测量：

| 条件或结果 | 记录内容 |
|---|---|
| 输入 | 20 题：8 计算、4 查询、4 批准写入、4 拒绝写入 |
| 执行 | 每题一次，题目明确指定工具；审批由预先固定的外部策略给出 |
| 历史调用链 | 真实 Runtime、当时的本地内存工具存储、文件检查点、GatewayChatModel、网关和模型接口；不含 RuntimeController HTTP 层 |
| 严格通过 | 18/20，即该固定样本的 90% |
| 运行状态 | 20 题均为 SUCCEEDED |
| 平均模型调用 | 3.10 次/题，包含规划 |
| 失败 | 两题创建工单后又提出不存在的 `wait_for_approval` |

两道失败题虽然实际只创建了一条正确工单，但严格标准还要求没有未知工具等错误，因此仍然失败。Runtime 把未知工具回填错误后，模型最终回答，状态可以成功，任务判定仍失败。

已注册工具调用的参数错误为 0/20；另外有 2 次未知工具请求，不能合并表述为“工具调用零错误”。这组实验衡量指定工具指令下的执行与审批交互，尚不能证明开放任务的自主工具选择能力。

本指南保留原始结果，没有重新调用模型或修改任务标准。评测说明中的调度与缓存性能数字同样属于当时受控依赖和存储条件下的历史观察；PostgreSQL 的网络、事务和索引重建成本需要在当前版本另测，不能直接继承旧延迟与吞吐结论。

### 13.3 一个 Agent 任务怎样判定通过

对创建工单任务，至少分别核对：是否调用正确工具、字段是否正确、批准前是否没有写入、批准后是否只创建预期记录、拒绝后是否保持无写入、答案是否与记录一致。

对查询任务，还要检查返回 ID 集合和无意外写入。对失败任务保留完整轨迹，区分未知工具、参数错误、模型幻觉、业务异常和预算耗尽。

现有判定器主要采用数值、ID、字段和拒绝说明等规则，不能当成通用语义裁判。后续开放任务需要独立设计标准，不能为了提高已有成绩修改金标或只选择成功重跑。

<a id="practice"></a>
## 14. 动手复现：先稳定机制，再观察真实模型

### 14.1 环境与练习顺序

从仓库根目录运行。需要 JDK 17+、Maven 3.9+；容器方式需要 Docker。若 `mvn` 不在 PATH，先配置 Maven 或将命令替换为实际安装路径。

先运行不需要真实模型 Key 的测试，理解确定性行为；再使用真实模型观察变化。以下是供学习者执行的步骤，本指南写作没有新增真实模型运行。

```sh
# 核心机制：消息、审批、预算与恢复；不调用真实模型。
mvn -B -ntp -pl aihub-rag \
  -Dtest=AgentRuntimeTest,RuntimeIdempotencyTest,JdbcRunStoreTest test

# 记忆与上下文：原文、摘要水位、事实召回、管理 API、工具批次压缩。
mvn -B -ntp -pl aihub-rag \
  -Dtest=ConversationMemoryTest,ConversationMemoryControllerTest,ContextAssemblerTest test

# 精读未知写入窗口时，单独运行这一例。
mvn -B -ntp -pl aihub-rag \
  '-Dtest=JdbcRunStoreTest#unknownWriteRecoversFromDurableTicketAfterBothStoresRestartWithoutReexecuting' test

# 资料、工作流和完整 HTTP 重启链路的回归。
mvn -B -ntp -pl aihub-rag \
  -Dtest=JdbcRagStoreTest,WorkflowPersistenceTest,PersistenceRestartHttpTest test

# 整体机制与接口回归，含本地模型协议桩。
mvn -B -ntp verify
```

默认测试采用隔离的 H2 PostgreSQL 兼容模式，不要求真实模型 Key；它用于机制和 JDBC 回归，实际 PostgreSQL 部署与重启仍要单独验收。运行结果以本机实际输出为准。测试成功后回到源码，看它到底保留了哪些对象、从哪里重新加载、断言了什么，不把用例名字当成保证范围。测试与真实 PostgreSQL 验证的使用方式见 [持久化存储设计](../design/持久化存储.md)。

### 14.2 在测试中设置断点

| 断点 | 观察内容 | 要回答的问题 |
|---|---|---|
| `acting` 收到模型响应后 | assistant message、calls | 模型提出了什么，ID 是否唯一？ |
| `prepareIntent` 保存前后 | toolExecutions、幂等键 | 执行前到底持久化了什么？ |
| `approve` | pendingApprovals、pendingResults | 决策和执行何时发生？ |
| `acceptOutcome` | INTENT / RESULT / UNKNOWN | 哪种异常会变成未知？ |
| `materializeBatch` | messages | 完整结果怎样变成下一轮上下文？ |
| `restoreBatch` | 已确认结果与只读查询 | 为什么没有重新执行写操作？ |

测试使用短超时，长时间暂停断点可能触发测试等待失败。先读断言，再调试对应逻辑，避免把调试暂停造成的超时归因于业务缺陷。

### 14.3 用 HTTP 观察一次任务

先按 [README 快速开始](../../README.md#-快速开始) 配置 `.env` 并启动 Compose。当前应用依赖 PostgreSQL 服务；模型任务会产生 API 调用。计算和示例工单任务不要求先向量化文档，但仍要有已创建的知识库 ID。

以下命令用于 macOS/Linux 的 shell。终端中的 `AIHUB_API_KEY` 应与 `.env` 的本地平台 Key 一致；它是平台入站 Key，模型供应商 Key 由服务环境配置。

```sh
# 将终端变量设置为 .env 中实际使用的平台 Key。
export AIHUB_API_KEY='sk-aihub-local-dev'

# 查看工具清单与 approvalRequired。
curl --fail-with-body -sS http://localhost:18081/v1/runtime/tools \
  -H "Authorization: Bearer ${AIHUB_API_KEY}"

# 创建练习知识库，记下返回的 id。
curl --fail-with-body -sS http://localhost:18081/v1/kb \
  -H "Authorization: Bearer ${AIHUB_API_KEY}" \
  -H 'Content-Type: application/json' \
  --data '{"name":"Agent 学习库"}'

# 替换为上一条返回的实际 id。
AIHUB_KB_ID='<实际知识库ID>'

# 先用无写入的计算题理解正常完成路径，记下运行 id。
curl --fail-with-body -sS http://localhost:18081/v1/runtime/runs \
  -H "Authorization: Bearer ${AIHUB_API_KEY}" \
  -H 'Content-Type: application/json' \
  --data "{\"kbId\":\"${AIHUB_KB_ID}\",\"question\":\"请调用 calculator 计算 (12+8)*3/5，报告结果。\"}"

AIHUB_RUN_ID='<实际运行ID>'
curl --fail-with-body -sS "http://localhost:18081/v1/runtime/runs/${AIHUB_RUN_ID}" \
  -H "Authorization: Bearer ${AIHUB_API_KEY}"

# 观察事件。连接断开后可用最后收到的事件序号替换 after=0。
curl --fail-with-body -N "http://localhost:18081/v1/runtime/runs/${AIHUB_RUN_ID}/events?after=0" \
  -H "Authorization: Bearer ${AIHUB_API_KEY}"
```

计算题的预期结果是 12。核对工具结果、最终答案与 modelCalls，而不只看最终状态。

再在同一知识库提交创建工单任务，观察 WAITING_APPROVAL。重新记录该任务的运行 ID，查询 `pendingApprovals`，再将实际调用 ID 写入审批请求：

```sh
curl --fail-with-body -sS http://localhost:18081/v1/runtime/runs \
  -H "Authorization: Bearer ${AIHUB_API_KEY}" \
  -H 'Content-Type: application/json' \
  --data "{\"kbId\":\"${AIHUB_KB_ID}\",\"question\":\"请调用 create_ticket 创建工单，标题为学习演示，detail 为检查 E203，severity 为 medium。\"}"

AIHUB_RUN_ID='<写入任务的实际运行ID>'
curl --fail-with-body -sS "http://localhost:18081/v1/runtime/runs/${AIHUB_RUN_ID}" \
  -H "Authorization: Bearer ${AIHUB_API_KEY}"

# approved=false 练习拒绝；另建一次任务再练习批准。
curl --fail-with-body -sS \
  "http://localhost:18081/v1/runtime/runs/${AIHUB_RUN_ID}/approve" \
  -H "Authorization: Bearer ${AIHUB_API_KEY}" \
  -H 'Content-Type: application/json' \
  --data '{"toolCallId":"<实际调用ID>","approved":false,"note":"本次练习拒绝写入"}'
```

观察拒绝工具结果和最终回答；批准练习会创建 PostgreSQL 工单，应结合 `ticket` 表、检查点或调试器核对实际记录。不要假设每次模型都会按示例调用；它偏离时保存轨迹，判断是模型选择、配置还是执行器行为。

检索练习再上传 [运维知识样例](../sample/运维知识样例.md)，等待 READY 后提交 E203 问题，比较普通 RAG 与通过 Agent 工具检索时的轨迹。

### 14.4 三个必须亲自解释的反例

1. **写入成功后结果保存失败**：运行 `JdbcRunStoreTest.unknownWriteRecoversFromDurableTicketAfterBothStoresRestartWithoutReexecuting`。画出 PostgreSQL 中运行检查点和工单分别提交的内容，解释为什么重建两类存储后只查询原结果，工单仍只有一条；再与旧文件窗口测试 `repeatedResumeDoesNotDuplicateWrite` 对照。
2. **并行结果乱序**：阅读 `parallelToolCallsKeepOrderAndPairing`。分别列出调用顺序、实际完成可能顺序、最终消息顺序。
3. **Future 完成但已超过自身 deadline**：运行 `completedSiblingStillFailsWhenItFinishedAfterItsOwnDeadline`。解释为什么后来读到已完成 Future 仍判失败。

真实进程重启验证与测试中的重建对象不是同一实验。需要另外确认 PostgreSQL 数据卷、连接配置、工具来源和授权策略是否保留，再验证资料检索、会话、工单、运行状态与事件是否仍可查询。中断入库通过原资料 retry，工作流与 Runtime 分别按自己的状态接口显式恢复；已完成评测保留，进行中评测标记失败后重新发起。

### 14.5 亲自检查记忆，而不只相信回答

先通过一个 Agent 入口说明自己的 Java 背景，保存响应中的 conversationId。等待本轮结束，再查看会话状态、原文和长期事实；`pendingTurns` 大于零或 `maintenanceError` 非空时，不能假设维护已经成功。继续使用同一 ID 提问，检查新 run 的输入投影是否包含相关事实，再比较换一个会话 ID 后的结果。

管理接口统一要求 `kbId` 参数，并沿用 `/v1` 的入站 Key；没有用户级所有权隔离。路径中 `{conversationId}` 应替换为实际值：

| 请求 | 用途 |
|---|---|
| `GET /v1/conversations/{conversationId}?kbId=...` | 摘要、已处理水位、归档/待处理轮次、维护错误 |
| `GET /v1/conversations/{conversationId}/turns?kbId=...&afterSequence=0&limit=20` | 按序号分页检查原始完整轮次 |
| `GET /v1/conversations/{conversationId}/memories?kbId=...` | 查看事实、证据、来源及 embeddingReady |
| `PUT /v1/conversations/{conversationId}/memories/preferred_language?kbId=...`，body 为 `{"value":"我熟悉 Java"}` | 手动创建或更正一个事实；此类来源标记为 manual |
| `DELETE /v1/conversations/{conversationId}/memories/preferred_language?kbId=...` | 删除该长期事实，保留防迟到结果覆盖的水位 |
| `POST /v1/conversations/{conversationId}/maintenance?kbId=...` | 显式重试维护，可能调用模型或 Embedding |

删除事实后也查看 `/turns`：原话仍然存在，已提交运行的 memoryContext 也不会被改写。再结合 `ContextAssemblerTest.aLongSingleTurnCompactsWholeToolBatchesAndKeepsTheLatestBatch`，观察数据库完整原文和模型有限输入为何可以同时成立。

<a id="interview"></a>
## 15. 面试表达与连续追问

### 15.1 项目介绍的顺序

按“业务目标 → 控制链路 → 一个难点 → 证据 → 边界”组织。先让面试官知道系统负责什么，再选择能够展开的问题。

约一分钟的第三人称介绍模板：

> AIHub 是一个 Java AI 应用平台，支持知识库问答和工具驱动任务。它的重点是 Agent Runtime：模型选择工具，Java 执行器负责预算、审批、检查点和恢复。并行工具按原序整批回填；写入前保存意图与稳定幂等键，结果未知先核实。两个 Agent 入口共享完整会话、滚动摘要和带证据的长期事实，按预算组装模型上下文。业务与检查点存入 PostgreSQL，Lucene 是可重建的磁盘索引。记忆不代替审批，业务提交与检查点仍有未知窗口，也没有跨实例接管。

个人贡献另行按事实补充。尚未参与开发时，可以表述“我研究并复现了其中的……”，前提是已经完成相应阅读和实验。

### 15.2 连续追问：工具调用与协议

**模型返回工具名称后，谁执行？** 应用解析名称和参数，找到注册工具执行；模型响应本身没有完成业务调用。

**为什么要保存 assistant 原始消息？** 它记录本轮所有 tool_calls，后续 tool 消息通过 ID 与之关联，恢复时也需要判断哪些调用尚未补齐。

**工具并行需要按完成顺序回填吗？** 当前项目选择原调用顺序，关联靠 ID。结果暂存后整批提交，下一次模型请求不跨过未解决批次。

**MCP 能解决审批和重试吗？** 项目中的 MCP 层负责工具发现与调用；审批和执行恢复由 Runtime 管理，远端写工具还要明确自己的幂等及核实契约。

### 15.3 连续追问：审批与未知写入

**创建工单为什么不能只靠提示词要求审批？** 授权属于应用的确定性边界，不能由模型生成的文本决定。工具注册信息与本地策略在执行前拦截。

**审批通过后工具抛异常，直接重试可以吗？** 要先区分业务效果是否确定。写工具异常可能发生在已写之后，当前实现进入未知状态，先核实。

**有幂等键为什么还要核实？** 键需要业务系统持久、正确地执行去重；外部工具可能不支持，凭证也可能丢失。查询恢复与重复执行是不同动作。

**同参数为什么不直接去重？** 两次合法创建可能参数相同。项目使用调用身份；它没有实现跨不同调用 ID 的业务意图去重。

**只读查询没有查到，能否判断未执行？** 不能。凭证可能暂不可见、已丢失或查询失败。当前空结果继续等待核实。

**这是 exactly-once 吗？** 当前有 SQL 检查点和持久工单幂等凭证，同键重复创建由唯一约束处理；业务写入与运行结果仍分开提交，没有跨系统事务或多实例租约。未知结果继续通过核实处理，不能推导所有外部副作用 exactly-once。

### 15.4 连续追问：规划、成本和上下文

**计划有没有强制执行？** 当前是结构化软提示与进度记录，实际动作仍由模型选择，剩余计划可以在提前回答时跳过。

**预算能否保证总费用不超过上限？** 当前按执行边界检查并估算 Token，收尾和批次可能额外消耗，不能作为供应商账单硬限额。

**长工具卡住，120 秒后立刻终止吗？** 不保证。墙钟预算主要在步骤边界检查，并没有统一打断阻塞调用的调度机制。

**检查点有完整 messages，是否就有长期记忆？** 检查点保存一次 run 的进度与原始观察。长期会话记忆由独立的 `ConversationMemory` 维护：完成轮次追加原文，模型维护滚动摘要及带用户证据的事实，新任务按 conversationId 加载、按问题召回。Runtime 把这次背景存入 memoryContext，恢复不会重新抽取一套背景。

**完整原文越来越长，怎样控制单次输入？** `ContextAssembler` 只改模型投影：计入 system、计划、历史、记忆和 tools，预留输出；按完整历史轮和已闭合工具批次压缩，不能切出孤立 tool。超大的用户问题或 schema 明确拒绝，不悄悄改变输入含义。

**摘要是不是准确事实？** 它是模型产生的派生数据，可能遗漏或过时；自动长期事实必须有用户原文证据和来源。查设备现状仍应调用工具。原文保留方便追溯，确定性的审批、工具注册和幂等逻辑仍在应用侧。

**存了 PostgreSQL 向量就是 pgvector 吗？** 当前向量保存为 JSON 文本，Java 做精确余弦扫描。pgvector、ANN 索引及大规模性能收益都没有落地，不能只凭数据库名称推导。

**长期记忆能跨会话吗，能彻底忘记一件事吗？** 当前只在知识库与会话范围内召回，没有 userId 跨会话共享或 TTL。删除接口只移除长期事实并保留删除水位，原始聊天和已提交运行快照仍在，不是完整的数据删除机制。

### 15.5 连续追问：质量与改进

**历史实验中所有运行 SUCCEEDED，为什么通过率只有 90%？** 运行结束与严格业务通过条件不同。该基线中两个样本写入成功后仍调用未知工具，最终状态成功也保留失败判定；当前 PostgreSQL 版本的模型表现需要另外测量。

**混合检索和精排一定更好吗？** 先核对精排是否实际生效，再在固定语料和独立问题集上比较。当前机制存在不代表已经证明质量收益。

**RAG 有引用为什么仍会错？** 资料可能不相关、上下文被截断，模型也可能误读或生成不被来源支持的结论。需分别评价检索、上下文、答案和引用。

**接下来最该改什么？** 先根据实际失败选择一项：例如针对历史审批理解失败建立新的任务集与回归，再评估提示词或控制逻辑；如果目标是多实例共享部署，则在已完成持久化的基础上处理运行认领、索引拓扑和用户资源授权。说明选择依据，不同时承诺一整套尚未实现的平台能力。

更多岗位版讲述与长追问见 [项目讲解与面试逐字稿](AIHub-项目讲解与面试逐字稿.md)。

<a id="study"></a>
## 16. 分阶段学习与自测

按掌握程度推进，不以读完文件数量判断进度。

| 阶段 | 阅读与练习 | 过关标准 |
|---|---|---|
| A：全貌 | 第 1—3 节、Controller、架构图 | 不看稿画出用户、Runtime、模型、工具、存储五方交互 |
| B：工具循环 | 第 4、6、7 节，AgentService 与消息测试 | 手写两轮 messages，解释 ID 配对和并行结果回填 |
| C：可控运行 | 第 5、8、10 节，审批与预算测试 | 说清整批挂起、逐个批准、拒绝、收尾与取消的区别 |
| D：恢复 | 第 9 节，JdbcRunStore 与 SQL 幂等测试 | 在任意写入崩溃点说明检查点、业务记录和恢复动作 |
| E：事实与质量 | 第 11、13 节，检索与真实失败轨迹 | 分清召回指标、答案质量、执行状态和严格任务通过 |
| F：面试 | 第 12、15 节，连续模拟 | 连续回答至少三层追问，每层指出源码或实验依据 |

每次练习记录四行即可：本次问题、对应方法、观察证据、仍有限制。运行测试或阅读源码本身不自动成为实现贡献。

闭卷自测：

- [ ] 说明 Function Calling、MCP、Runtime 分别位于哪个边界。
- [ ] 画出检索后创建工单的消息与状态变化。
- [ ] 解释 Runtime 为什么先补齐旧批次，再请求下一轮模型。
- [ ] 解释同批有一个写工具时，为什么只读调用也会挂起。
- [ ] 说明批准一个调用后拒绝另一个，为何不会回滚前者。
- [ ] 区分审批拒绝、普通只读工具失败、未知写入三种结果。
- [ ] 解释幂等键的身份范围，以及同参数不同键为什么可以创建两次。
- [ ] 分析“结果提交成功后保存函数报错”的处理原因。
- [ ] 说明 SQL 检查点、持久业务幂等凭证、旧文件导入与多实例恢复的边界。
- [ ] 区分完整会话原文、滚动摘要、长期事实与 Runtime 的 memoryContext 快照。
- [ ] 解释摘要水位、事实证据、并发追加与删除水位的作用。
- [ ] 区分单次上下文的字节估算、累计任务的字符 / 4 估算与供应商 usage。
- [ ] 说明双路召回、RRF、精排分别解决什么问题。
- [ ] 手算正确片段排第八时的 Hit@5 和 RR@10。
- [ ] 解释历史样本中 20 个 SUCCEEDED 与 18 个严格通过为何同时成立。
- [ ] 讲清一个真正复现过的反例，并说明它没有验证什么。

<a id="index"></a>
## 17. 源码索引与能力边界速查

### 17.1 按问题找代码

| 问题 | 主要文件或方法 |
|---|---|
| 请求入口与状态查询 | [RuntimeController](../../aihub-rag/src/main/java/com/aihub/rag/runtime/RuntimeController.java) |
| 原始工具循环 | [AgentService.chat](../../aihub-rag/src/main/java/com/aihub/rag/agent/AgentService.java) |
| Runtime 驱动与挂起 | [AgentRuntime.drive / step / acting](../../aihub-rag/src/main/java/com/aihub/rag/runtime/AgentRuntime.java) |
| 运行事实与查询裁剪 | [AgentRun](../../aihub-rag/src/main/java/com/aihub/rag/runtime/AgentRun.java)、[RunView](../../aihub-rag/src/main/java/com/aihub/rag/runtime/RunView.java) |
| 工具来源与审批条件 | [ToolRegistry](../../aihub-rag/src/main/java/com/aihub/rag/runtime/ToolRegistry.java) |
| MCP 协议与适配 | [McpClient](../../aihub-rag/src/main/java/com/aihub/rag/agent/McpClient.java)、[McpToolSource](../../aihub-rag/src/main/java/com/aihub/rag/runtime/tools/McpToolSource.java) |
| 稳定调用身份 | [ToolContext.forCall](../../aihub-rag/src/main/java/com/aihub/rag/runtime/ToolContext.java) |
| 业务去重与核实 | [TicketStore](../../aihub-rag/src/main/java/com/aihub/rag/runtime/tools/TicketStore.java)、[CreateTicketTool](../../aihub-rag/src/main/java/com/aihub/rag/runtime/tools/CreateTicketTool.java) |
| SQL 检查点与旧文件导入 | [JdbcRunStore](../../aihub-rag/src/main/java/com/aihub/rag/runtime/JdbcRunStore.java) |
| 资料与原始上传持久化 | [JdbcRagStore](../../aihub-rag/src/main/java/com/aihub/rag/store/JdbcRagStore.java) |
| 持久向量与精确余弦排序 | [JdbcVectorStore](../../aihub-rag/src/main/java/com/aihub/rag/search/JdbcVectorStore.java) |
| PostgreSQL 表结构与检查点记录 | [schema.sql](../../aihub-rag/src/main/resources/schema.sql)、[JdbcRecordStore](../../aihub-rag/src/main/java/com/aihub/rag/store/JdbcRecordStore.java) |
| 原文、摘要水位与长期事实 | [ConversationMemory](../../aihub-rag/src/main/java/com/aihub/rag/memory/ConversationMemory.java)、[memory-schema.sql](../../aihub-rag/src/main/resources/memory-schema.sql) |
| 统一上下文预算与工具批次压缩 | [ContextAssembler](../../aihub-rag/src/main/java/com/aihub/rag/memory/ContextAssembler.java)、[ContextAssemblerTest](../../aihub-rag/src/test/java/com/aihub/rag/memory/ContextAssemblerTest.java) |
| 记忆管理与维护接口 | [ConversationMemoryController](../../aihub-rag/src/main/java/com/aihub/rag/memory/ConversationMemoryController.java)、[MemorySettings](../../aihub-rag/src/main/java/com/aihub/rag/memory/MemorySettings.java) |
| 检索、生成与缓存入口 | [RagChatService](../../aihub-rag/src/main/java/com/aihub/rag/chat/RagChatService.java) |
| 精确与语义缓存 | [InMemorySemanticCache](../../aihub-rag/src/main/java/com/aihub/rag/cache/InMemorySemanticCache.java) |
| 排序指标与裁判 | [EvalMetrics](../../aihub-rag/src/main/java/com/aihub/rag/eval/EvalMetrics.java)、[EvalService](../../aihub-rag/src/main/java/com/aihub/rag/eval/EvalService.java) |
| 节点调度与超时提交 | [WorkflowEngine](../../aihub-rag/src/main/java/com/aihub/rag/workflow/WorkflowEngine.java) |
| 模型代理与故障分支 | [OpenAiProxyService](../../aihub-gateway/src/main/java/com/aihub/gateway/service/OpenAiProxyService.java) |

### 17.2 面试前核对表

| 可以据源码解释 | 必须同时说明的范围 |
|---|---|
| Runtime SQL 恢复 | PostgreSQL 与数据卷要保留；旧 JSON 只导入缺失记录；无多实例接管 |
| 意图与结果记录 | 位于 SQL 全量检查点；业务写入与结果分开提交，无跨系统事务 |
| 调用级幂等 | 工单与键同次 INSERT，凭证持久化；新调用 ID 不按业务意图自动去重 |
| 人工审批 | 当前无完整用户归属授权；同批挂起不等于批次事务 |
| MCP 工具接入 | 自托管 HTTP 子集；远端审批、知识库范围和幂等需独立约束 |
| 规划与预算 | 软计划、估算预算、边界检查，有额外收尾和批次消耗 |
| 长期会话记忆 | kbId + conversationId 隔离，带用户证据的事实；无 userId 跨会话、TTL 或质量收益量测 |
| 模型上下文组装 | 两个入口共用，保留工具配对；UTF-8 字节保守估算，压缩可能丢信息，原文不删 |
| 事件 SSE | 观察与重放；Runtime 模型调用非流式；断线不自动取消任务 |
| 混合检索与精排 | PostgreSQL 向量读取后精确余弦排序、磁盘 Lucene；精排可能回退，来源文本有截断 |
| 语义缓存 | 只接 RAG 问答；数字保护是启发式，版本检查非事务 |
| 工作流恢复 | PostgreSQL 保存完整上下文与事件，重启后显式 resume；超时输出隔离不撤销外部副作用 |
| 真实模型 18/20 | 持久化前历史基线；指定工具、单模型、每题一次的固定小样本；失败轨迹保留 |
| Redis Lua 限流实现 | 可选实现存在，默认内存；共享配额行为需要相应环境验证 |

PostgreSQL 已用于业务、会话记忆与执行持久化。Milvus、Elasticsearch、Kafka、ClickHouse、pgvector、多 Agent、分布式租约、自动补偿和完整多租户治理不作为当前已落地能力。Lucene 不等于已接 Elasticsearch，平台线程池也不能描述成虚拟线程。

资料分工：[README](../../README.md) 负责启动与能力入口，[本指南](AIHub-Agent开发学习与面试指南.md) 负责学习路径，[持久化存储设计](../design/持久化存储.md) 负责数据所有权、部署与重启验证，[记忆与上下文设计](../design/记忆与上下文设计.md) 负责三层记忆和输入预算，[面试逐字稿](AIHub-项目讲解与面试逐字稿.md) 负责岗位展开，[评测说明](../evaluation/README.md) 负责实验条件和原始结果。第一轮先掌握任务链路与未知写入，随后按自己的复现证据扩展讲述。
