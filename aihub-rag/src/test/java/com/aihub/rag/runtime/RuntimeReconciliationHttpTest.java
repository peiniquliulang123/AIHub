package com.aihub.rag.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import com.aihub.rag.config.RagProperties;
import com.aihub.rag.store.InMemoryRagStore;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/**
 * 人工核实 API 契约：实际 Controller、执行器及文件快照，只有模型和业务写工具为离线测试替身。
 *
 * <p>通过重建 FileRunStore 并执行启动恢复，模拟只有 INTENT、没有 RESULT 的已批准写调用。
 * standalone MockMvc 未挂鉴权拦截器，本类不证明凭证或资源授权行为，也不调用外部服务。
 */
class RuntimeReconciliationHttpTest {

    private static final String CALL_ID = "write-call-1";
    private static final String TOOL_NAME = "unconfirmed_write";
    private static final String CONFIRMED_RESULT = "已人工核实，申请编号 T-42";
    private static final String PRIVATE_PROMPT = "PRIVATE_SYSTEM_MESSAGE_NOT_FOR_RUN_VIEW";
    private static final Map<String, Object> ARGUMENTS = Map.of(
            "title", "用户反馈需要登记", "severity", "high");

    @TempDir
    Path dir;

    private final ObjectMapper mapper = new ObjectMapper();
    private final AtomicInteger writeInvocations = new AtomicInteger();

    private FileRunStore store;
    private AgentRuntime runtime;
    private RuntimeController controller;
    private TestModels.Scripted model;
    private MockMvc mvc;
    private String runId;
    private String idempotencyKey;

    @BeforeEach
    void setUp() throws Exception {
        InMemoryRagStore knowledge = new InMemoryRagStore();
        String kbId = knowledge.createKb("人工核实 API 验证库").id();
        RuntimeSettings settings = RuntimeSettings.of(8, 8, 100_000, 60_000, true, "");
        RuntimeTool writeTool = new RuntimeTool() {
            @Override
            public ToolSpec spec() {
                return new ToolSpec(TOOL_NAME, "仅用于观察是否错误重放写调用",
                        mapper.valueToTree(Map.of("type", "object")), true);
            }

            @Override
            public String execute(Map<String, Object> args, ToolContext ctx) {
                writeInvocations.incrementAndGet();
                return "不应在核实或恢复期间重新执行写入";
            }
        };
        ToolRegistry registry = new ToolRegistry(List.of(writeTool), List.of(), settings);

        FileRunStore beforeRestart = new FileRunStore(mapper, dir.toString());
        AgentRun interrupted = beforeRestart.create(kbId, "登记申请后进程中断", null);
        runId = interrupted.id;
        idempotencyKey = ToolContext.forCall(runId, kbId, CALL_ID).idempotencyKey();
        Map<String, Object> call = Map.of(
                "id", CALL_ID,
                "type", "function",
                "function", Map.of("name", TOOL_NAME,
                        "arguments", mapper.writeValueAsString(ARGUMENTS)));
        interrupted.messages.add(Map.of("role", "system", "content", PRIVATE_PROMPT));
        interrupted.messages.add(Map.of("role", "user", "content", interrupted.question));
        interrupted.messages.add(Map.of("role", "assistant", "tool_calls", List.of(call)));
        interrupted.plan = new ArrayList<>(List.of(PlanStep.of(0, "登记申请", TOOL_NAME)));
        interrupted.modelCalls = 2;
        interrupted.toolCalls = 1;
        // pendingApprovals 为空表示调用已批准；磁盘上只有先于副作用提交的意图。
        interrupted.toolExecutions.put(CALL_ID, new ToolExecution(CALL_ID, TOOL_NAME,
                ARGUMENTS, idempotencyKey, true, ToolExecution.INTENT, null));
        interrupted.transition(RunState.ACTING);
        interrupted.event("tool_intent", TOOL_NAME + " (" + CALL_ID + ")");
        beforeRestart.save(interrupted);

        store = new FileRunStore(mapper, dir.toString());
        model = new TestModels.Scripted(TestModels.text("已根据核实结果完成：" + CONFIRMED_RESULT));
        runtime = new AgentRuntime(store, model, registry, settings,
                new RagProperties(null, null, null, null, null), mapper,
                com.aihub.rag.support.TestMemory.empty(), com.aihub.rag.support.TestMemory.contexts(mapper));
        runtime.recoverOnBoot();
        controller = new RuntimeController(runtime, settings, registry, knowledge);
        mvc = MockMvcBuilders.standaloneSetup(controller)
                .defaultResponseCharacterEncoding(StandardCharsets.UTF_8)
                .build();
    }

    @AfterEach
    void close() {
        if (controller != null) {
            controller.close();
        }
        if (runtime != null) {
            runtime.close();
        }
    }

    @Test
    @DisplayName("恢复后的查询公开待核实调用 ID、幂等键和参数，但不泄露消息轨迹")
    void recoveredUnknownCallIsVisibleWithoutMessages() throws Exception {
        MvcResult response = mvc.perform(get(runPath()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("NEEDS_RECONCILE"))
                .andExpect(jsonPath("$.uncertainCalls.length()").value(1))
                .andExpect(jsonPath("$.uncertainCalls[0].toolCallId").value(CALL_ID))
                .andExpect(jsonPath("$.uncertainCalls[0].toolName").value(TOOL_NAME))
                .andExpect(jsonPath("$.uncertainCalls[0].idempotencyKey").value(idempotencyKey))
                .andExpect(jsonPath("$.uncertainCalls[0].arguments.title").value(ARGUMENTS.get("title")))
                .andExpect(jsonPath("$.uncertainCalls[0].arguments.severity").value("high"))
                .andExpect(jsonPath("$.uncertainCalls[0].status").value("UNKNOWN"))
                .andExpect(jsonPath("$.uncertainCalls[0].sideEffect").value(true))
                .andExpect(jsonPath("$.messagesCount").value(3))
                .andExpect(jsonPath("$.messages").doesNotExist())
                .andExpect(jsonPath("$.toolExecutions").doesNotExist())
                .andReturn();

        assertThat(response.getResponse().getContentAsString()).doesNotContain(PRIVATE_PROMPT);
        assertThat(new FileRunStore(mapper, dir.toString()).get(runId)
                .toolExecutions.get(CALL_ID).status()).isEqualTo(ToolExecution.UNKNOWN);
        assertNoImplicitExecution();
    }

    @Test
    @DisplayName("人工核实缺少调用 ID、结果或结果为空白时返回 400，且不推进运行")
    void missingReconciliationFieldsReturnBadRequest() throws Exception {
        for (Object body : List.of(
                Map.of(),
                Map.of("toolCallId", CALL_ID),
                Map.of("result", CONFIRMED_RESULT),
                Map.of("toolCallId", " ", "result", CONFIRMED_RESULT),
                Map.of("toolCallId", CALL_ID, "result", " "))) {
            reconcile(body)
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error").value("toolCallId 和已核查 result 不能为空"));
        }

        mvc.perform(get(runPath()))
                .andExpect(jsonPath("$.state").value("NEEDS_RECONCILE"))
                .andExpect(jsonPath("$.uncertainCalls.length()").value(1));
        assertNoImplicitExecution();
    }

    @Test
    @DisplayName("已成功的运行不能人工确认未知写调用，返回 409 且保留未知事实")
    void reconciliationInWrongStateReturnsConflict() throws Exception {
        AgentRun succeeded = store.get(runId);
        succeeded.transition(RunState.SUCCEEDED);
        store.save(succeeded);

        reconcile(confirmation(CONFIRMED_RESULT))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("运行不在待核实状态"));

        ToolExecution execution = store.get(runId).toolExecutions.get(CALL_ID);
        assertThat(execution.status()).isEqualTo(ToolExecution.UNKNOWN);
        assertThat(execution.result()).isNull();
        assertNoImplicitExecution();
    }

    @Test
    @DisplayName("取消后仍可补录未知写入事实，保持取消状态且恢复接口不驱动执行")
    void cancelledRunCanRecordConfirmedFactWithoutResuming() throws Exception {
        mvc.perform(post(runPath() + "/cancel"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("CANCELLED"));

        reconcile(confirmation(CONFIRMED_RESULT))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("CANCELLED"))
                .andExpect(jsonPath("$.uncertainCalls.length()").value(0))
                .andExpect(jsonPath("$.messages").doesNotExist());

        AgentRun persisted = new FileRunStore(mapper, dir.toString()).get(runId);
        assertThat(persisted.stateEnum()).isEqualTo(RunState.CANCELLED);
        assertThat(persisted.toolExecutions.get(CALL_ID).status()).isEqualTo(ToolExecution.RESULT);
        assertThat(persisted.toolExecutions.get(CALL_ID).result()).isEqualTo(CONFIRMED_RESULT);

        mvc.perform(post(runPath() + "/resume"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("CANCELLED"));
        await().during(Duration.ofMillis(150)).atMost(Duration.ofSeconds(2)).untilAsserted(() -> {
            mvc.perform(get(runPath())).andExpect(jsonPath("$.state").value("CANCELLED"));
            assertNoImplicitExecution();
        });
    }

    @Test
    @DisplayName("相同核实结果可幂等重试，不重复发事件；覆盖已确认结果返回 409")
    void repeatedConfirmationIsIdempotentAndCannotOverwriteResult() throws Exception {
        reconcile(confirmation(CONFIRMED_RESULT))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("INTERRUPTED"))
                .andExpect(jsonPath("$.uncertainCalls.length()").value(0))
                .andExpect(jsonPath("$.messages").doesNotExist());
        int eventCount = store.get(runId).eventsAfter(0).size();

        reconcile(confirmation(CONFIRMED_RESULT))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("INTERRUPTED"));
        assertThat(store.get(runId).eventsAfter(0)).hasSize(eventCount);
        assertThat(store.get(runId).eventsAfter(0).stream()
                .filter(event -> "tool_reconciled".equals(event.type())).count()).isEqualTo(1);

        reconcile(confirmation("试图替换为另一张申请"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("已确认结果不可覆盖"));

        AgentRun persisted = new FileRunStore(mapper, dir.toString()).get(runId);
        assertThat(persisted.toolExecutions.get(CALL_ID).status()).isEqualTo(ToolExecution.RESULT);
        assertThat(persisted.toolExecutions.get(CALL_ID).result()).isEqualTo(CONFIRMED_RESULT);
        assertThat(persisted.pendingResults).containsEntry(CALL_ID, CONFIRMED_RESULT);
        assertThat(persisted.messages).noneMatch(message -> "tool".equals(message.get("role")));
        assertNoImplicitExecution();
    }

    @Test
    @DisplayName("人工确认后仍须显式恢复；恢复只回填已确认结果，且 SSE 可重放核实与完成事件")
    void confirmedResultRequiresExplicitResumeAndEventsAreReadable() throws Exception {
        reconcile(confirmation(CONFIRMED_RESULT))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("INTERRUPTED"));
        // 观察一个短窗口，避免只在返回瞬间检查计数而漏掉异步自动推进。
        await().during(Duration.ofMillis(150)).atMost(Duration.ofSeconds(2)).untilAsserted(() -> {
            mvc.perform(get(runPath())).andExpect(jsonPath("$.state").value("INTERRUPTED"));
            assertNoImplicitExecution();
        });

        MvcResult events = mvc.perform(get(runPath() + "/events"))
                .andExpect(request().asyncStarted())
                .andReturn();

        mvc.perform(post(runPath() + "/resume")).andExpect(status().isOk());
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                mvc.perform(get(runPath()))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.state").value("SUCCEEDED"))
                        .andExpect(jsonPath("$.uncertainCalls.length()").value(0))
                        .andExpect(jsonPath("$.answer").value("已根据核实结果完成：" + CONFIRMED_RESULT))
                        .andExpect(jsonPath("$.messages").doesNotExist()));

        events.getAsyncResult(5_000);
        String stream = mvc.perform(asyncDispatch(events))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM))
                .andReturn().getResponse().getContentAsString();
        assertThat(stream).contains("event:tool_reconciled", "event:run_resumed", "data:[DONE]");
        assertThat(model.requestCount()).isEqualTo(1);
        JsonNode requestMessages = mapper.valueToTree(model.lastRequest()).path("messages");
        List<JsonNode> toolResults = new ArrayList<>();
        requestMessages.forEach(message -> {
            if ("tool".equals(message.path("role").asText())) {
                toolResults.add(message);
            }
        });
        assertThat(toolResults).hasSize(1);
        assertThat(toolResults.get(0).path("tool_call_id").asText()).isEqualTo(CALL_ID);
        assertThat(toolResults.get(0).path("content").asText()).isEqualTo(CONFIRMED_RESULT);
        assertThat(writeInvocations.get()).isZero();
        assertThat(store.get(runId).toolCalls).isEqualTo(1);
    }

    private String runPath() {
        return "/v1/runtime/runs/" + runId;
    }

    private Map<String, String> confirmation(String result) {
        return Map.of("toolCallId", CALL_ID, "result", result);
    }

    private ResultActions reconcile(Object body) throws Exception {
        return mvc.perform(post(runPath() + "/reconcile")
                .contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsBytes(body)));
    }

    private void assertNoImplicitExecution() {
        assertThat(model.requestCount()).isZero();
        assertThat(writeInvocations.get()).isZero();
    }
}
