package com.aihub.rag.store;

import java.util.List;
import java.util.Optional;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** SQL-backed snapshots for conversations and execution aggregates. No in-memory fallback. */
@Component
@DependsOnDatabaseInitialization
public class JdbcRecordStore {
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    public JdbcRecordStore(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    public void put(String type, String id, Object value) {
        String payload = encode(value);
        jdbc.update("INSERT INTO aihub_record(record_type,record_id,payload) VALUES (?,?,?) "
                + "ON DUPLICATE KEY UPDATE payload=?", type, id, payload, payload);
    }

    /** Imports preserve an existing SQL snapshot rather than overwriting it with an old file. */
    public boolean insertIfAbsent(String type, String id, Object value) {
        try {
            jdbc.update("INSERT INTO aihub_record(record_type,record_id,payload) VALUES (?,?,?)",
                    type, id, encode(value));
            return true;
        } catch (DuplicateKeyException exists) {
            return false;
        }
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
