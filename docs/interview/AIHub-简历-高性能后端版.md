# AIHub｜Java AI 应用平台与 Agent 运行时｜个人开源

**项目仓库：** [GitHub · AIHub](https://github.com/peiniquliulang123/AIHub)

**技术栈：** Java 17、Spring Boot 3、Spring MVC、JUC、ExecutorService / Future、ConcurrentHashMap、ReentrantLock、JDK HttpClient、SSE、TTL / LRU、Docker Compose。

**项目描述：** 开发面向模型调用与 Agent 长任务的 Java 应用平台，提供统一聊天网关、并发编排、文件检查点与检索缓存，重点处理线程饥饿、超时结果隔离及未知写入恢复。

- **并发调度与超时隔离：** 针对协调任务等待同池子任务导致的线程饥饿，以及超时结果晚到回写问题，基于 JUC ExecutorService / Future 实现 DAG 前沿调度、协调与执行分池及集中状态提交；在 4×25ms 受控节点、并发 1 下，同一引擎串行链/并行图三轮对照中，P95 从 120.5ms 降至 33.6ms；1/4/12 并发共 864 次测量均通过输出校验。
- **检查点与写入恢复：** 针对写操作成功但结果未落盘的崩溃窗口，采用文件快照、调用意图记录和稳定幂等键，为内置写工具在进程内按键去重；恢复时将结果未知的写调用转入 NEEDS_RECONCILE，通过只读核查或人工确认补录结果，回归验证确认幂等与写操作不静默重放。
- **缓存复用正确性：** 针对重复问答调用开销、资料更新失效与中断流污染，实现按知识库 / revision / 模型隔离的精确与语义缓存，结合 TTL / LRU、数字差异检查及完整流回填；在 80% 预设重复率下，100 次请求的 Embedding 与生成调用各由 100 次减至 20 次，三轮复验且答案与来源保持一致。
- **流式代理与流量治理：** 基于 Spring MVC / SseEmitter 与 JDK HttpClient 实现 OpenAI 兼容聊天代理，按 apiKey + model 执行令牌桶限流，支持供应商路由与模型名映射；将用量写盘移至后台线程，降低请求路径与磁盘 I/O 的耦合。

**验证与交付：** 119 项单元及 HTTP 接口测试通过，支持 Docker Compose 双服务部署与同源管理台操作。

实现索引：[并发调度](AIHub-项目讲解与面试逐字稿.md#workflow) · [检查点与恢复](AIHub-项目讲解与面试逐字稿.md#runtime-reliability) · [缓存](AIHub-项目讲解与面试逐字稿.md#cache) · [网关](AIHub-项目讲解与面试逐字稿.md#gateway)。

使用边界：2026-11-29 更新，源码基线 `6bb7f7c`，119 项自动化测试通过，其中 M1 相关 27 项。119 项机制测试中的模型由本地桩替代；已有本地受控调度与缓存对照，数据不代表真实模型延迟或生产 QPS；另有 RAG 历史小样本及新增 20 题真实 Qwen 指定工具评测，不外推生产任务成功率。内置工单与幂等凭证仍在内存；文件检查点不提供跨实例恢复；网关现存故障语义缺口见讲稿，不将治理分支存在解释为完整验收。

[量化条件、完整对照与原始数据](../evaluation/README.md)

[返回项目讲解与面试逐字稿](AIHub-项目讲解与面试逐字稿.md)
