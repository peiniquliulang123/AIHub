# AIHub｜Java AI 应用平台与 Agent 运行时｜个人开源

**项目仓库：** [GitHub · AIHub](https://github.com/peiniquliulang123/AIHub)

**技术栈：** Java 17、Spring Boot 3、LLM / 大模型、Function Calling / Tool Calling、MCP / JSON-RPC 2.0、JUC、RAG、Lucene、SSE、Docker Compose。

**项目描述：** 开发面向 Java 开发者的 Agent 运行平台，提供显式规划、工具执行、人工审批与检查点恢复，重点处理执行预算、消息配对、写调用不确定性及检索评测。

- **状态机与执行预算：** 针对长任务状态难追踪、模型循环难收敛，基于显式计划与状态机实现 Agent Runtime，按模型次数、工具次数、估算 Token 与总时长检查预算；结合文件检查点和 SSE 事件重放，实现状态查询、中断恢复及预算耗尽后的无工具受控收尾。
- **工具协议与并行执行：** 针对工具完成乱序与异常反馈破坏消息关联的问题，适配 Function Calling / MCP，保留原始 assistant(tool_calls)，通过 ExecutorService / Future 并行执行、按调用序回填 tool_call_id；以单元及 HTTP 集成回归验证消息配对与失败反馈。
- **审批与未知结果恢复：** 针对写调用执行与结果落盘间的崩溃窗口，结合人工审批、执行器生成幂等键及 INTENT / RESULT 记录，为内置写工具在进程内按键去重；未知结果进入 NEEDS_RECONCILE，经只读核查或人工补录结果后显式恢复，回归验证确认幂等与未知写入不静默重放。
- **检索与评测可信性：** 针对检索方案缺乏可比基线、精排回退掩盖实验路径的问题，实现向量与 Lucene BM25 双路召回、RRF 融合及 Rerank；构建四模式消融，分离引用条数与排名窗口，记录精排生效次数，通过回归验证 Recall@5 / MRR@10 指标与降级口径。

**量化与交付：** Qwen-plus 的 20 题指定工具任务，18/20 满足预设严格标准，平均 3.10 次模型调用；另有 119 项单元及 HTTP 接口测试通过，其中 M1 新增 27 项。

实现索引：[Runtime 执行](AIHub-项目讲解与面试逐字稿.md#runtime-control) · [FC / MCP 消息一致性](AIHub-项目讲解与面试逐字稿.md#runtime-tools) · [审批与恢复](AIHub-项目讲解与面试逐字稿.md#runtime-reliability) · [检索评测](AIHub-项目讲解与面试逐字稿.md#retrieval)。

使用边界：2026-11-29 更新，业务源码基线 `6bb7f7c`。20 题为指定工具小样本，2 次未知工具调用单列，不外推生产成功率。Runtime Token 为估算，评测另记真实 usage；业务幂等凭证仍在内存，无长期记忆、跨实例恢复、外部 exactly-once 或完整 MCP 互操作。Recall@5 为 any-hit 口径，检索质量收益待测；步骤重试与补偿尚未实现。

[量化条件、失败轨迹与原始数据](../evaluation/README.md)

[返回项目讲解与面试逐字稿](AIHub-项目讲解与面试逐字稿.md)
