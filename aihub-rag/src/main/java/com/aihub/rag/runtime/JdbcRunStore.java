package com.aihub.rag.runtime;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import com.aihub.rag.store.JdbcRecordStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * PostgreSQL 运行检查点。缓存只保留当前进程中每个 run 的对象身份与互斥锁，数据库拥有持久状态。
 *
 * <p>旧 JSON 文件只在对应 SQL 记录不存在时导入，原文件保留；损坏的新导入文件会阻止启动，
 * 避免静默丢失待审批或待核实的写入凭证。运行恢复与工具执行仍由 AgentRuntime 显式驱动。
 * 当前仍是单实例运行所有权，不提供跨实例租约。
 */
@Component
public class JdbcRunStore implements RunStore {
    static final String RECORD_TYPE = "agent_run";
    private static final Logger log = LoggerFactory.getLogger(JdbcRunStore.class);
    private static final long MAX_LEGACY_BYTES = 64L * 1024 * 1024;

    private final JdbcRecordStore records;
    private final Map<String, AgentRun> runs = new ConcurrentHashMap<>();

    public JdbcRunStore(JdbcRecordStore records, ObjectMapper mapper,
                        @Value("${aihub.runtime.store-dir:./data/runtime}") String legacyDirectory) {
        this.records = records;
        importLegacy(mapper, Path.of(legacyDirectory).toAbsolutePath().normalize());
        for (AgentRun run : records.list(RECORD_TYPE, AgentRun.class)) {
            normalize(run);
            runs.put(run.id, run);
        }
    }

    @Override
    public AgentRun create(String kbId, String question, String conversationId) {
        AgentRun run = new AgentRun();
        run.id = UUID.randomUUID().toString();
        run.kbId = kbId;
        run.question = question;
        run.conversationId = conversationId;
        run.startedAtMs = System.currentTimeMillis();
        run.updatedAtMs = run.startedAtMs;
        // A failed initial commit must not publish an execution that exists only in memory.
        save(run);
        return run;
    }

    @Override
    public void save(AgentRun run) {
        requireId(run.id);
        AgentRun current = runs.get(run.id);
        if (current != null && current != run) {
            throw new IllegalArgumentException("运行必须通过当前存储中的实例提交: " + run.id);
        }
        synchronized (run) {
            records.put(RECORD_TYPE, run.id, run);
        }
        runs.putIfAbsent(run.id, run);
    }

    @Override
    public AgentRun get(String id) {
        AgentRun run = runs.get(id);
        if (run == null) {
            throw new IllegalArgumentException("运行不存在: " + id);
        }
        return run;
    }

    @Override
    public List<AgentRun> list() {
        return runs.values().stream()
                .sorted(Comparator.comparingLong((AgentRun run) -> run.startedAtMs).reversed())
                .toList();
    }

    @Override
    public List<AgentRun> findUnfinished() {
        return runs.values().stream().filter(run -> !run.stateEnum().terminal()).toList();
    }

    private void importLegacy(ObjectMapper mapper, Path directory) {
        if (!Files.exists(directory)) {
            return;
        }
        if (!Files.isDirectory(directory)) {
            throw new IllegalStateException("旧运行检查点目录不可读取: " + directory);
        }
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(directory, "*.json")) {
            for (Path file : stream) {
                String name = file.getFileName().toString();
                String id = name.substring(0, name.length() - ".json".length());
                requireId(id);
                // SQL is authoritative; even a damaged stale file must not replace its checkpoint.
                if (records.find(RECORD_TYPE, id, AgentRun.class).isPresent()) {
                    continue;
                }
                if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                        || Files.size(file) > MAX_LEGACY_BYTES) {
                    throw new IllegalStateException("旧运行文件不是普通文件或超过 64MiB: " + file);
                }
                AgentRun run = mapper.readValue(Files.readString(file), AgentRun.class);
                normalize(run);
                if (!id.equals(run.id)) {
                    throw new IllegalStateException("旧运行文件名与运行 ID 不一致: " + file);
                }
                if (records.insertIfAbsent(RECORD_TYPE, id, run)) {
                    log.info("[runtime] 旧检查点已导入 PostgreSQL，原文件保留: {}", file);
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("旧运行检查点导入失败，原文件保留: " + directory, e);
        }
    }

    private static void normalize(AgentRun run) {
        requireId(run.id);
        run.stateEnum();
        run.messages = run.messages == null ? new ArrayList<>() : new ArrayList<>(run.messages);
        run.plan = run.plan == null ? null : new ArrayList<>(run.plan);
        run.pendingApprovals = run.pendingApprovals == null
                ? new ArrayList<>() : new ArrayList<>(run.pendingApprovals);
        run.pendingResults = run.pendingResults == null
                ? new LinkedHashMap<>() : new LinkedHashMap<>(run.pendingResults);
        run.toolExecutions = run.toolExecutions == null
                ? new ConcurrentHashMap<>() : new ConcurrentHashMap<>(run.toolExecutions);
        run.events = run.events == null ? new ArrayList<>() : new ArrayList<>(run.events);
    }

    private static void requireId(String id) {
        if (id == null || !id.matches("[A-Za-z0-9_-]{1,128}")) {
            throw new IllegalArgumentException("运行 ID 非法");
        }
    }
}
