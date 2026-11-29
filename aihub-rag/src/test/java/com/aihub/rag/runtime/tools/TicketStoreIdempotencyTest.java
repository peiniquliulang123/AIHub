package com.aihub.rag.runtime.tools;

import com.aihub.rag.support.TestDatabase;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import com.aihub.rag.runtime.ToolContext;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class TicketStoreIdempotencyTest {

    private final JdbcTemplate jdbc = TestDatabase.jdbc();
    private final TicketStore tickets = new TicketStore(jdbc);
    private final CreateTicketTool tool = new CreateTicketTool(tickets);
    private final Map<String, Object> args = Map.of("title", "检查设备", "detail", "压力异常");

    @Test
    @DisplayName("相同幂等键的并发重复创建只产生一张工单并返回相同记录")
    void concurrentCallsWithSameKeyCreateOneTicket() throws Exception {
        var executor = Executors.newFixedThreadPool(8);
        CountDownLatch ready = new CountDownLatch(8);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Map<String, Object>>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < 32; i++) {
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    assertTrue(start.await(5, TimeUnit.SECONDS));
                    // 独立对象与连接共同竞争数据库唯一键，避免只验证同一对象内的锁。
                    return new TicketStore(new JdbcTemplate(jdbc.getDataSource()))
                            .create("检查设备", "压力异常", "medium", "run/call");
                }));
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            var results = new HashSet<Map<String, Object>>();
            for (Future<Map<String, Object>> future : futures) {
                results.add(future.get(5, TimeUnit.SECONDS));
            }
            assertEquals(1, results.size());
            assertEquals(1, tickets.size());
            assertEquals(results.iterator().next(), tickets.findByIdempotencyKey("run/call").orElseThrow());
        } finally {
            start.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    @DisplayName("相同幂等键变更任一业务参数会拒绝且不覆盖原工单")
    void sameKeyWithDifferentParametersIsRejected() {
        var original = tickets.create("标题", "描述", "medium", "key");
        assertThrows(IllegalArgumentException.class, () -> tickets.create("其他", "描述", "medium", "key"));
        assertThrows(IllegalArgumentException.class, () -> tickets.create("标题", "其他", "medium", "key"));
        assertThrows(IllegalArgumentException.class, () -> tickets.create("标题", "描述", "high", "key"));
        assertEquals(1, tickets.size());
        assertEquals(original, tickets.findByIdempotencyKey("key").orElseThrow());
    }

    @Test
    @DisplayName("不同幂等键即便业务参数相同也创建不同工单")
    void differentKeysCreateIndependentTickets() {
        var first = tickets.create("标题", "描述", "medium", "first");
        var second = tickets.create("标题", "描述", "medium", "second");
        assertNotEquals(first.get("id"), second.get("id"));
        assertEquals(2, tickets.size());
    }

    @Test
    @DisplayName("重新创建存储对象后，工单和幂等凭证仍可查询，重复创建复用原结果")
    void committedTicketsSurviveFreshStoreWithoutReusingMemory() {
        var original = tickets.create("持久工单", "E203 压力异常", "high", "durable-key");
        TicketStore restarted = new TicketStore(new JdbcTemplate(jdbc.getDataSource()));
        assertEquals(original, restarted.findByIdempotencyKey("durable-key").orElseThrow());
        assertEquals(original, restarted.create("持久工单", "E203 压力异常", "high", "durable-key"));
        assertThrows(IllegalArgumentException.class,
                () -> restarted.create("其他任务", "E203 压力异常", "high", "durable-key"));
        var next = restarted.create("第二张", "", "low", "other-key");
        assertNotEquals(original.get("id"), next.get("id"));
        assertEquals(2, restarted.size());
        assertEquals(List.of(original), restarted.search("e203"));
        assertEquals(2, tickets.size(), "旧对象同样从数据库读取最新业务记录");
    }

    @Test
    @DisplayName("只读查询和恢复不补写记录并保持原执行结果格式")
    void recoveryOnlyQueriesCompletedWrites() {
        ToolContext ctx = new ToolContext("run", "kb", "key");
        assertTrue(tool.recoverResult(args, ctx).isEmpty());
        assertTrue(tickets.findByIdempotencyKey("missing").isEmpty());
        assertEquals(0, tickets.size());
        String result = tool.execute(args, ctx);
        assertEquals(result, tool.recoverResult(args, ctx).orElseThrow());
        assertEquals(result, tool.execute(args, ctx));
        assertEquals(1, tickets.size());
        assertTrue(tool.spec().sideEffect());
    }

    @Test
    @DisplayName("恢复同一幂等键时仍核对原参数且失败不会写入")
    void recoveryRejectsDifferentArguments() {
        ToolContext ctx = new ToolContext("run", "kb", "key");
        String result = tool.execute(args, ctx);
        assertThrows(IllegalArgumentException.class,
                () -> tool.recoverResult(Map.of("title", "其他任务"), ctx));
        assertEquals(1, tickets.size());
        assertEquals(result, tool.recoverResult(args, ctx).orElseThrow());
    }

    @Test
    @DisplayName("工具沿用标题描述裁剪和严重程度默认值的参数语义")
    void toolNormalizesArgumentsBeforeDeduplication() {
        ToolContext ctx = new ToolContext("run", "kb", "key");
        String first = tool.execute(Map.of("title", " 标题 "), ctx);
        String repeated = tool.execute(Map.of("title", "标题", "detail", " ", "severity", " MEDIUM "), ctx);
        assertEquals(first, repeated);
        assertEquals(first, tool.recoverResult(Map.of("title", "标题"), ctx).orElseThrow());
        var direct = tickets.create("直接调用", null, "low", "direct");
        assertEquals(direct, tickets.create("直接调用", "", "low", "direct"));
        assertEquals(2, tickets.size());
    }

    @Test
    @DisplayName("旧创建接口和空幂等键仍每次创建且不能据参数推断恢复")
    void missingKeyPreservesLegacyCreationSemantics() {
        tickets.create("标题", "", "medium");
        tickets.create("标题", "", "medium");
        tickets.create("标题", "", "medium", null);
        tickets.create("标题", "", "medium", "  ");
        ToolContext legacy = new ToolContext("run", "kb");
        assertNotEquals(tool.execute(args, legacy), tool.execute(args, legacy));
        assertTrue(tool.recoverResult(args, legacy).isEmpty());
        assertTrue(tickets.findByIdempotencyKey(null).isEmpty());
        assertTrue(tickets.findByIdempotencyKey(" ").isEmpty());
        assertEquals(6, tickets.size());
    }

    @Test
    @DisplayName("返回记录的修改不能篡改幂等记录且测试清理同步移除键映射")
    void snapshotsCannotMutateStoredResultsAndClearDropsKeys() {
        var original = tickets.create("标题", "描述", "medium", "key");
        original.put("title", "被修改");
        var queried = tickets.findByIdempotencyKey("key").orElseThrow();
        queried.put("status", "CLOSED");
        tickets.search("").get(0).put("detail", "被修改");
        var stored = tickets.create("标题", "描述", "medium", "key");
        assertEquals("标题", stored.get("title"));
        assertEquals("描述", stored.get("detail"));
        assertEquals("OPEN", stored.get("status"));
        tickets.clearForTest();
        assertTrue(tickets.findByIdempotencyKey("key").isEmpty());
        assertEquals(0, tickets.size());
        assertEquals("新标题", tickets.create("新标题", "", "low", "key").get("title"));
        assertFalse(tickets.search("新标题").isEmpty());
    }
}
