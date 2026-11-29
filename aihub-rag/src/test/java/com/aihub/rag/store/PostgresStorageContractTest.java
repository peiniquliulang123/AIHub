package com.aihub.rag.store;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import com.aihub.rag.kb.Chunk;
import com.aihub.rag.kb.DocumentStatus;
import com.aihub.rag.runtime.tools.TicketStore;
import com.aihub.rag.search.JdbcVectorStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

/** Runs against real PostgreSQL, in a temporary schema; H2 cannot prove driver/transaction behavior. */
@EnabledIfEnvironmentVariable(named = "AIHUB_TEST_POSTGRES_URL", matches = ".+")
class PostgresStorageContractTest {
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private JdbcTemplate admin;
    private JdbcTemplate jdbc;
    private String schema;

    @BeforeEach
    void isolatedSchema() {
        DriverManagerDataSource source = source();
        admin = new JdbcTemplate(source);
        schema = "aihub_contract_" + UUID.randomUUID().toString().replace("-", "");
        admin.execute("CREATE SCHEMA " + schema);
        Properties properties = new Properties();
        properties.setProperty("currentSchema", schema);
        source.setConnectionProperties(properties);
        new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(source);
        jdbc = new JdbcTemplate(source);
    }

    @AfterEach
    void removeSchema() {
        if (admin != null && schema != null) { admin.execute("DROP SCHEMA " + schema + " CASCADE"); }
    }

    @Test
    void duplicateKeysKeepTheTransactionUsableAndBinarySourcesRoundTrip() {
        JdbcRecordStore records = new JdbcRecordStore(jdbc, mapper);
        TicketStore tickets = new TicketStore(jdbc);
        TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(jdbc.getDataSource()));
        tx.executeWithoutResult(ignored -> {
            assertThat(records.insertIfAbsent("probe", "snapshot", Map.of("value", "旧值"))).isTrue();
            assertThat(records.insertIfAbsent("probe", "snapshot", Map.of("value", "错误覆盖"))).isFalse();
            records.put("probe", "snapshot", Map.of("value", "中文新值"));
            Map<String, Object> first = tickets.create("持久工单", "压力异常", "high", "stable-call");
            assertThat(tickets.create("持久工单", "压力异常", "high", "stable-call")).isEqualTo(first);
            // A caught unique violation would leave PostgreSQL's transaction aborted here.
            assertThat(jdbc.queryForObject("SELECT 1", Integer.class)).isEqualTo(1);
        });
        JdbcTemplate fresh = new JdbcTemplate(jdbc.getDataSource());
        assertThat(new JdbcRecordStore(fresh, mapper).find("probe", "snapshot", Map.class).orElseThrow())
                .containsEntry("value", "中文新值");
        assertThat(new TicketStore(fresh).findByIdempotencyKey("stable-call")).isPresent();

        JdbcRagStore store = new JdbcRagStore(jdbc);
        String kb = store.createKb("二进制与中文").id();
        String doc = store.createDoc(kb, "source.pdf").id();
        store.saveSource(doc, new RagStore.DocumentSource(false, new byte[] {0, 1, -1, 10}));
        byte[] replacement = {0, -128, 127, 42, 0};
        store.saveSource(doc, new RagStore.DocumentSource(false, replacement));
        assertThat(new JdbcRagStore(fresh).source(doc).orElseThrow().content()).isEqualTo(replacement);
        assertThat(new JdbcRagStore(fresh).source(doc).orElseThrow().text()).isFalse();
    }

    @Test
    void concurrentTicketRetriesDeduplicateAndFailedChunkReplacementRollsBack() throws Exception {
        var executor = Executors.newFixedThreadPool(8);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Map<String, Object>>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < 24; i++) {
                futures.add(executor.submit(() -> {
                    assertThat(start.await(10, TimeUnit.SECONDS)).isTrue();
                    return new TicketStore(new JdbcTemplate(jdbc.getDataSource()))
                            .create("并发创建", "独立连接竞争唯一键", "medium", "one-call");
                }));
            }
            start.countDown();
            var results = new HashSet<Map<String, Object>>();
            for (var future : futures) { results.add(future.get(15, TimeUnit.SECONDS)); }
            assertThat(results).hasSize(1);
            assertThat(new TicketStore(jdbc).size()).isEqualTo(1);
        } finally {
            start.countDown();
            executor.shutdownNow();
        }

        JdbcRagStore store = new JdbcRagStore(jdbc);
        JdbcVectorStore vectors = new JdbcVectorStore(jdbc, mapper);
        String kb = store.createKb("回滚").id();
        String doc = store.createDoc(kb, "source.md").id();
        store.replaceDocChunks(List.of(new Chunk("original", doc, kb, "section", "原文")));
        vectors.replaceDoc(kb, doc, Map.of("original", new float[] {1, 0}));
        store.updateDocStatus(doc, DocumentStatus.READY);
        long revision = store.revision(kb);
        assertThatThrownBy(() -> store.replaceDocChunks(List.of(new Chunk("duplicate", doc, kb, "s", "a"),
                new Chunk("duplicate", doc, kb, "s", "b")))).isInstanceOf(RuntimeException.class);
        assertThat(store.chunksOfDoc(doc)).extracting(Chunk::id).containsExactly("original");
        assertThat(vectors.search(kb, new float[] {1, 0}, 5)).extracting(hit -> hit.id()).containsExactly("original");
        assertThat(store.revision(kb)).isEqualTo(revision);
    }

    private DriverManagerDataSource source() {
        return new DriverManagerDataSource(System.getenv("AIHUB_TEST_POSTGRES_URL"),
                System.getenv().getOrDefault("AIHUB_TEST_POSTGRES_USER", "aihub"),
                System.getenv().getOrDefault("AIHUB_TEST_POSTGRES_PASSWORD", ""));
    }
}
