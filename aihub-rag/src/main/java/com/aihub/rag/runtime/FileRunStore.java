package com.aihub.rag.runtime;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 文件快照式运行存储：一个 run 一个 JSON 文件。
 *
 * <p>写入顺序：写 {@code <id>.json.tmp} → 原子替换 {@code <id>.json}。
 * 崩溃时最坏情况是丢掉「最后一个未完成步骤」，而不是写出半截 JSON。
 *
 * <p><b>这是快照，不是 WAL</b>：没有逐事件 fsync，也没有多实例租约。
 * 它提供的保证是「进程重启后能读到最后一个已提交检查点」，不是「任何崩溃点都不丢事件」。
 */
@Component
public class FileRunStore implements RunStore {

    private static final Logger log = LoggerFactory.getLogger(FileRunStore.class);

    private final ObjectMapper mapper;
    private final Path dir;
    private final Map<String, AgentRun> runs = new ConcurrentHashMap<>();

    public FileRunStore(ObjectMapper mapper,
                        @Value("${aihub.runtime.store-dir:./data/runtime}") String storeDir) {
        this.mapper = mapper;
        this.dir = Paths.get(storeDir);
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            throw new IllegalStateException("无法创建运行存储目录: " + dir, e);
        }
        loadAll();
    }

    private void loadAll() {
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, "*.json")) {
            for (Path file : stream) {
                try {
                    AgentRun run = mapper.readValue(Files.readString(file), AgentRun.class);
                    if (run.id != null) {
                        run.toolExecutions = run.toolExecutions == null ? new ConcurrentHashMap<>()
                                : new ConcurrentHashMap<>(run.toolExecutions);
                        runs.put(run.id, run);
                    }
                } catch (Exception e) {
                    // 单文件损坏不应阻止服务启动；保留文件供人工排查。
                    log.warn("[runtime] 跳过损坏的运行文件 {}: {}", file.getFileName(), e.getMessage());
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("读取运行存储目录失败: " + dir, e);
        }
        if (!runs.isEmpty()) {
            log.info("[runtime] 已加载 {} 条运行记录: dir={}", runs.size(), dir.toAbsolutePath());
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
        run.state = RunState.QUEUED.name();
        runs.put(run.id, run);
        save(run);
        return run;
    }

    @Override
    public void save(AgentRun run) {
        byte[] payload;
        try {
            payload = mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(run);
        } catch (IOException e) {
            throw new IllegalStateException("运行记录序列化失败: " + run.id, e);
        }
        Path target = dir.resolve(run.id + ".json");
        Path tmp = dir.resolve(run.id + ".json.tmp");
        synchronized (run) {
            try {
                Files.write(tmp, payload);
                try {
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING,
                            StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
                }
            } catch (IOException e) {
                throw new UncheckedIOException("运行记录落盘失败: " + target, e);
            }
        }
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
        List<AgentRun> out = new ArrayList<>(runs.values());
        out.sort(Comparator.comparingLong((AgentRun r) -> r.startedAtMs).reversed());
        return out;
    }

    @Override
    public List<AgentRun> findUnfinished() {
        return runs.values().stream()
                .filter(r -> {
                    RunState s = r.stateEnum();
                    // 部分审批可能已执行写操作，不能把 WAITING_APPROVAL 排除在意图核查之外。
                    return !s.terminal();
                })
                .toList();
    }

    /** 仅测试使用：清空内存与磁盘。 */
    void clearForTest() {
        runs.clear();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, "*.json*")) {
            for (Path file : stream) {
                Files.deleteIfExists(file);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
