package com.aihub.rag.runtime.tools;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Component;

/**
 * SQL 工单存储。业务记录和幂等键在同一个 INSERT 中提交，唯一约束负责并发去重。
 * 重新创建存储对象或重启应用后，恢复查询仍能使用已提交的业务凭证。
 */
@Component
@DependsOnDatabaseInitialization
public class TicketStore {

    private static final String COLUMNS = "id,title,detail,severity,status,created_at_ms";
    private final JdbcTemplate jdbc;

    public TicketStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private record Parameters(String title, String detail, String severity) {
        static Parameters of(String title, String detail, String severity) {
            return new Parameters(title, detail == null ? "" : detail, severity);
        }
    }

    public Map<String, Object> create(String title, String detail, String severity) {
        return create(title, detail, severity, null);
    }

    /** key 标识一次调用；不同 key 即使参数相同也允许创建独立工单。 */
    public Map<String, Object> create(String title, String detail, String severity, String idempotencyKey) {
        Parameters parameters = Parameters.of(title, detail, severity);
        String key = hasKey(idempotencyKey) ? idempotencyKey : null;
        long createdAt = System.currentTimeMillis();
        GeneratedKeyHolder generated = new GeneratedKeyHolder();
        try {
            jdbc.update(connection -> {
                PreparedStatement statement = connection.prepareStatement(
                        "INSERT INTO ticket(idempotency_key,title,detail,severity,status,created_at_ms) "
                                + "VALUES (?,?,?,?,?,?)", Statement.RETURN_GENERATED_KEYS);
                statement.setString(1, key);
                statement.setString(2, parameters.title());
                statement.setString(3, parameters.detail());
                statement.setString(4, parameters.severity());
                statement.setString(5, "OPEN");
                statement.setLong(6, createdAt);
                return statement;
            }, generated);
        } catch (DuplicateKeyException duplicate) {
            if (key == null) {
                throw duplicate;
            }
            Map<String, Object> existing = findByIdempotencyKey(key).orElseThrow(() -> duplicate);
            requireSameParameters(existing, parameters);
            return existing;
        }
        Number id = generated.getKey();
        if (id == null) {
            // 写入可能已提交，调用方应核实，不得将缺少生成键解释为确定未写入。
            throw new IllegalStateException("工单写入未返回生成 ID，请通过幂等键核实结果");
        }
        return ticket(id.longValue(), parameters.title(), parameters.detail(), parameters.severity(),
                "OPEN", createdAt);
    }

    /** 只读取已提交结果；查询不到时不补写。 */
    public Optional<Map<String, Object>> findByIdempotencyKey(String idempotencyKey) {
        if (!hasKey(idempotencyKey)) {
            return Optional.empty();
        }
        return jdbc.query("SELECT " + COLUMNS + " FROM ticket WHERE idempotency_key=?",
                (rs, row) -> ticket(rs), idempotencyKey).stream().findFirst();
    }

    public Optional<Map<String, Object>> findByIdempotencyKey(String idempotencyKey,
            String title, String detail, String severity) {
        return findByIdempotencyKey(idempotencyKey).map(existing -> {
            requireSameParameters(existing, Parameters.of(title, detail, severity));
            return existing;
        });
    }

    private static void requireSameParameters(Map<String, Object> found, Parameters requested) {
        Parameters actual = Parameters.of((String) found.get("title"), (String) found.get("detail"),
                (String) found.get("severity"));
        if (!actual.equals(requested)) {
            throw new IllegalArgumentException("幂等键已用于不同工单参数");
        }
    }

    private static boolean hasKey(String key) {
        return key != null && !key.isBlank();
    }

    private static Map<String, Object> ticket(ResultSet rs) throws SQLException {
        return ticket(rs.getLong("id"), rs.getString("title"), rs.getString("detail"),
                rs.getString("severity"), rs.getString("status"), rs.getLong("created_at_ms"));
    }

    private static Map<String, Object> ticket(long id, String title, String detail, String severity,
            String status, long createdAt) {
        Map<String, Object> ticket = new LinkedHashMap<>();
        ticket.put("id", "T-" + id);
        ticket.put("title", title);
        ticket.put("detail", detail);
        ticket.put("severity", severity);
        ticket.put("status", status);
        ticket.put("createdAtMs", createdAt);
        return ticket;
    }

    /** 保留原先按 Locale.ROOT 大小写无关的字面子串匹配语义。 */
    public List<Map<String, Object>> search(String keyword) {
        String needle = keyword == null ? "" : keyword.strip().toLowerCase(Locale.ROOT);
        return jdbc.query("SELECT " + COLUMNS + " FROM ticket", (rs, row) -> ticket(rs)).stream()
                .filter(ticket -> needle.isEmpty()
                        || ((String) ticket.get("title")).toLowerCase(Locale.ROOT).contains(needle)
                        || ((String) ticket.get("detail")).toLowerCase(Locale.ROOT).contains(needle))
                .sorted((a, b) -> ((String) a.get("id")).compareTo((String) b.get("id")))
                .toList();
    }

    public int size() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM ticket", Integer.class);
    }

    void clearForTest() {
        jdbc.execute("TRUNCATE TABLE ticket");
    }
}
