package com.aihub.rag.api;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import com.aihub.rag.workflow.DslParser;
import com.aihub.rag.workflow.NodeExecutor;
import com.aihub.rag.workflow.WorkflowDsl;
import com.aihub.rag.workflow.WorkflowEngine;
import com.aihub.rag.workflow.WorkflowRun;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 工作流 API：
 * <pre>
 *   POST /v1/workflow/validate        DSL 静态校验（返回错误列表）
 *   POST /v1/workflow/run             提交运行 {dsl, inputs}（异步），返回 runId
 *   GET  /v1/workflow/runs/{runId}    运行状态与节点明细
 *   POST /v1/workflow/runs/{runId}/resume  断点恢复（保留 SUCCEEDED，重跑其余）
 * </pre>
 */
@RestController
@RequestMapping("/v1/workflow")
public class WorkflowController {

    private final WorkflowEngine engine;
    private final Set<String> allowedTypes;
    private final ObjectMapper objectMapper;

    public WorkflowController(WorkflowEngine engine, List<NodeExecutor> executors,
                              ObjectMapper objectMapper) {
        this.engine = engine;
        this.objectMapper = objectMapper;
        this.allowedTypes = executors.stream().map(NodeExecutor::type)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        this.allowedTypes.add("condition"); // 引擎特殊处理，无执行器
    }

    public record RunReq(WorkflowDsl dsl, Map<String, Object> inputs) {
    }

    @PostMapping("/validate")
    public ResponseEntity<Object> validate(@RequestBody JsonNode body) {
        try {
            WorkflowDsl dsl = DslParser.parse(body.path("dsl"), allowedTypes);
            List<String> errors = DslParser.validate(dsl, allowedTypes);
            return ResponseEntity.ok(errors.isEmpty()
                    ? Map.of("valid", true) : Map.of("valid", false, "errors", errors));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.ok(Map.of("valid", false, "errors", List.of(e.getMessage())));
        }
    }

    @PostMapping("/run")
    public ResponseEntity<Object> run(@RequestBody RunReq req) {
        if (req.dsl() == null) {
            throw new IllegalArgumentException("dsl 不能为空");
        }
        // 先静态校验再入库
        DslParser.parse(objectMapper.valueToTree(req.dsl()), allowedTypes);
        WorkflowRun run = engine.start(req.dsl(),
                req.inputs() == null ? Map.of() : req.inputs());
        return ResponseEntity.accepted().body(Map.of("runId", run.id(), "status", run.status()));
    }

    @GetMapping("/runs/{runId}")
    public WorkflowRun get(@PathVariable String runId) {
        return engine.get(runId);
    }

    @PostMapping("/runs/{runId}/resume")
    public WorkflowRun resume(@PathVariable String runId) {
        return engine.resume(runId);
    }
}
