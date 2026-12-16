package com.melon.skill.storage;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

@Component
/** 版本化 JSON 记录与任务队列的 H2 存储。业务模块决定记录的类别与状态。 */
/**
 * Skill 元数据持久化服务，提供事务、版本、生命周期和 JSON 数据访问能力。
 */
public final class SkillStore {
    private final ObjectMapper json;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;

    SkillStore(ObjectMapper json, JdbcTemplate jdbc, TransactionTemplate transactions) {
        this.json = json;
        this.jdbc = jdbc;
        this.transactions = transactions;
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS skill_documents (
                    category VARCHAR(32) NOT NULL,
                    document_id VARCHAR(180) NOT NULL,
                    revision INTEGER NOT NULL,
                    payload CLOB NOT NULL,
                    lifecycle VARCHAR(32),
                    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL,
                    PRIMARY KEY (category, document_id, revision)
                )
                """);
        jdbc.execute("CREATE INDEX IF NOT EXISTS skill_stage_idx ON skill_documents(category, lifecycle, created_at)");
    }

    public synchronized <T> T transaction(Supplier<T> work) {
        return transactions.execute(status -> work.get());
    }

    public <T> Optional<T> get(String category, String id, int revision, Class<T> type) {
        return jdbc.query("""
                        SELECT payload FROM skill_documents WHERE category=? AND document_id=? AND revision=?
                        """, (row, number) -> decode(row.getString(1), type), category, id, revision)
                .stream().findFirst();
    }

    public <T> List<T> revisions(String category, String id, Class<T> type) {
        return jdbc.query("""
                        SELECT payload FROM skill_documents WHERE category=? AND document_id=? ORDER BY revision DESC
                        """, (row, number) -> decode(row.getString(1), type), category, id);
    }

    public <T> List<T> list(String category, Class<T> type) {
        return jdbc.query("""
                        SELECT payload FROM skill_documents WHERE category=? ORDER BY created_at DESC, document_id
                        """, (row, number) -> decode(row.getString(1), type), category);
    }

    public <T> List<T> page(String category, int offset, int limit, Class<T> type) {
        return jdbc.query("""
                        SELECT payload FROM skill_documents WHERE category=?
                        ORDER BY created_at DESC, document_id LIMIT ? OFFSET ?
                        """, (row, number) -> decode(row.getString(1), type), category, limit, offset);
    }

    public <T> List<T> byLifecycle(String category, String stage, int limit, Class<T> type) {
        return jdbc.query("""
                        SELECT payload FROM skill_documents WHERE category=? AND lifecycle=? ORDER BY created_at, document_id LIMIT ?
                        """, (row, number) -> decode(row.getString(1), type), category, stage, limit);
    }

    public long countByIdPrefix(String category, String prefix) {
        Long count = jdbc.queryForObject("SELECT COUNT(*) FROM skill_documents WHERE category=? AND document_id LIKE ?",
                Long.class, category, prefix + "%");
        return count == null ? 0 : count;
    }

    public void save(String category, String id, int revision, Object body) {
        save(category, id, revision, body, null);
    }

    public void save(String category, String id, int revision, Object body, String lifecycle) {
        jdbc.update("""
                MERGE INTO skill_documents (category, document_id, revision, payload, lifecycle)
                    KEY(category, document_id, revision) VALUES (?, ?, ?, ?, ?)
                """, category, id, revision, encode(body), lifecycle);
    }

    public byte[] bytes(Object value) {
        try {
            return json.writeValueAsBytes(value);
        } catch (Exception error) {
            throw new IllegalStateException("JSON 编码失败", error);
        }
    }

    /** Exposes the configured local data source to bounded infrastructure components. */
    public JdbcTemplate jdbc() { return jdbc; }

    public <T> T read(byte[] value, Class<T> type) {
        try {
            return json.readValue(value, type);
        } catch (Exception error) {
            throw new IllegalArgumentException("JSON 格式无效", error);
        }
    }

    private String encode(Object value) {
        return new String(bytes(value), java.nio.charset.StandardCharsets.UTF_8);
    }

    private <T> T decode(String value, Class<T> type) {
        return read(value.getBytes(java.nio.charset.StandardCharsets.UTF_8), type);
    }
}
