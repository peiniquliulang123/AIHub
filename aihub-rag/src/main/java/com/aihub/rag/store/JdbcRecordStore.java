package com.aihub.rag.store;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/** SQL-backed snapshots for conversations and execution aggregates. No in-memory fallback. */
@Component
@DependsOnDatabaseInitialization
public class JdbcRecordStore {
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final TransactionTemplate tx;

    public JdbcRecordStore(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.tx = new TransactionTemplate(new DataSourceTransactionManager(Objects.requireNonNull(jdbc.getDataSource())));
    }

    public void put(String type, String id, Object value) {
        String payload = encode(value);
        tx.executeWithoutResult(ignored -> {
            // DO NOTHING does not abort a PostgreSQL transaction on a concurrent unique-key conflict.
            int inserted = jdbc.update("INSERT INTO aihub_record(record_type,record_id,payload) VALUES (?,?,?) "
                    + "ON CONFLICT DO NOTHING", type, id, payload);
            if (inserted == 0) {
                jdbc.update("UPDATE aihub_record SET payload=? WHERE record_type=? AND record_id=?", payload, type, id);
            }
        });
    }

    /** Imports preserve an existing SQL snapshot rather than overwriting it with an old file. */
    public boolean insertIfAbsent(String type, String id, Object value) {
        return jdbc.update("INSERT INTO aihub_record(record_type,record_id,payload) VALUES (?,?,?) "
                + "ON CONFLICT DO NOTHING", type, id, encode(value)) == 1;
    }

    public <T> Optional<T> find(String type, String id, Class<T> valueType) {
        return jdbc.query("SELECT payload FROM aihub_record WHERE record_type=? AND record_id=?",
                (rs, row) -> decode(rs.getString(1), valueType), type, id).stream().findFirst();
    }

    public <T> List<T> list(String type, Class<T> valueType) {
        return jdbc.query("SELECT payload FROM aihub_record WHERE record_type=? ORDER BY record_id",
                (rs, row) -> decode(rs.getString(1), valueType), type);
    }

    private String encode(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("持久化记录序列化失败", e);
        }
    }

    private <T> T decode(String json, Class<T> valueType) {
        try {
            return mapper.readValue(json, valueType);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("持久化记录无法读取: " + valueType.getSimpleName(), e);
        }
    }
}
