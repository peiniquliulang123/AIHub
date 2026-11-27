package com.aihub.gateway.usage;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.InitializingBean;

import jakarta.annotation.PostConstruct;

/**
 * JSONL 异步落盘实现：单线程后台批量写入，请求路径零阻塞。
 *
 * <p>设计要点：
 * <ul>
 *   <li>计量失败绝不影响主链路——写盘异常仅记日志</li>
 *   <li>攒批 + 定时 flush（3s 或 64 条触发），降低小 IO 次数</li>
 *   <li>部署阶段把 sink 换成 ClickHouse JDBC 批量写入即可，接口不变</li>
 * </ul>
 */
public class JsonlUsageRecorder implements UsageRecorder, InitializingBean, DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(JsonlUsageRecorder.class);
    private static final int BATCH_SIZE = 64;
    private static final long FLUSH_INTERVAL_MS = 3000;

    private final Path path;
    private final ObjectMapper objectMapper;
    private final LinkedBlockingQueue<UsageEvent> queue = new LinkedBlockingQueue<>();
    private ExecutorService worker;

    public JsonlUsageRecorder(Path path, ObjectMapper objectMapper) {
        this.path = path;
        this.objectMapper = objectMapper;
    }

    @Override
    public void afterPropertiesSet() {
        try {
            if (path.getParent() != null) {
                Files.createDirectories(path.getParent());
            }
        } catch (IOException e) {
            log.warn("usage 落盘目录创建失败: {}", path, e);
        }
        worker = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "usage-recorder");
            t.setDaemon(true);
            return t;
        });
        worker.submit(this::loop);
    }

    private void loop() {
        while (!Thread.currentThread().isInterrupted()) {
            try {
                UsageEvent first = queue.poll(FLUSH_INTERVAL_MS, TimeUnit.MILLISECONDS);
                if (first == null) {
                    continue;
                }
                List<UsageEvent> batch = new ArrayList<>();
                batch.add(first);
                queue.drainTo(batch, BATCH_SIZE - 1);
                flushBatch(batch);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception e) {
                log.warn("usage 批量写盘失败（丢弃本批 {} 条）: {}", queue.size(), e.getMessage());
            }
        }
    }

    private void flushBatch(List<UsageEvent> batch) {
        try (BufferedWriter writer = Files.newBufferedWriter(path, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
            for (UsageEvent event : batch) {
                writer.write(objectMapper.writeValueAsString(event));
                writer.newLine();
            }
        } catch (IOException e) {
            log.warn("usage 写盘失败: {}", e.getMessage());
        }
    }

    @Override
    public void record(UsageEvent event) {
        if (worker == null) {
            return;
        }
        queue.offer(event);
    }

    @PostConstruct
    @Override
    public void destroy() {
        if (worker != null) {
            worker.shutdownNow();
        }
    }
}
