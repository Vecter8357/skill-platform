package com.melon.skill.memory;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;

/** Durable work queue. Release updates and their index requests commit in the same H2 transaction. */
/**
 * Memory 向量索引任务队列，记录待索引和待删除的经验版本。
 */
@Component
@ConditionalOnProperty(prefix = "skill-platform.memory", name = "enabled", havingValue = "true")
final class MemoryVectorQueue {
    record Job(String id, int version, long revision, boolean pending, boolean indexed) {}

    private final JdbcTemplate jdbc;
    private final String key;

    MemoryVectorQueue(JdbcTemplate jdbc, ObjectProvider<MemoryVectorIndex> index) {
        this.jdbc = jdbc;
        var enabled = index.getIfAvailable();
        this.key = enabled == null ? null : enabled.key();
        if (key == null) return;
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS memory_vector_sync (
                    index_key VARCHAR(64) NOT NULL, memory_id VARCHAR(68) NOT NULL, version INTEGER NOT NULL,
                    revision BIGINT NOT NULL, pending BOOLEAN NOT NULL, indexed BOOLEAN NOT NULL,
                    next_check TIMESTAMP NOT NULL, PRIMARY KEY (index_key,memory_id,version)
                )
                """);
        jdbc.execute("CREATE INDEX IF NOT EXISTS memory_vector_due_idx ON memory_vector_sync(index_key,next_check)");
    }

    void changed(String id) {
        if (key == null) return;
        jdbc.update("""
                UPDATE memory_vector_sync SET revision=revision+1,pending=TRUE,next_check=CURRENT_TIMESTAMP
                WHERE index_key=? AND memory_id=?
                """, key, id);
        jdbc.update("""
                INSERT INTO memory_vector_sync (index_key,memory_id,version,revision,pending,indexed,next_check)
                SELECT ?,p.memory_id,p.version,1,TRUE,FALSE,CURRENT_TIMESTAMP FROM memory_published p
                WHERE p.memory_id=? AND p.active=TRUE AND NOT EXISTS (
                    SELECT 1 FROM memory_vector_sync v WHERE v.index_key=? AND v.memory_id=p.memory_id AND v.version=p.version
                )
                """, key, id, key);
    }

    void backfill(int limit) {
        jdbc.update("""
                INSERT INTO memory_vector_sync (index_key,memory_id,version,revision,pending,indexed,next_check)
                SELECT ?,p.memory_id,p.version,1,TRUE,FALSE,CURRENT_TIMESTAMP FROM memory_published p
                WHERE p.active=TRUE AND NOT EXISTS (
                    SELECT 1 FROM memory_vector_sync v WHERE v.index_key=? AND v.memory_id=p.memory_id AND v.version=p.version
                ) ORDER BY p.memory_id,p.version LIMIT ?
                """, key, key, limit);
    }

    List<Job> due(int limit) {
        return jdbc.query("""
                SELECT v.memory_id,v.version,v.revision,v.pending,v.indexed
                FROM memory_vector_sync v LEFT JOIN memory_published p ON p.memory_id=v.memory_id AND p.version=v.version
                WHERE v.index_key=? AND v.next_check<=CURRENT_TIMESTAMP AND (v.pending OR v.indexed OR p.active)
                ORDER BY v.next_check,v.memory_id,v.version LIMIT ?
                """, (row, i) -> new Job(row.getString(1), row.getInt(2), row.getLong(3), row.getBoolean(4),
                row.getBoolean(5)), key, limit);
    }

    void reschedule(Job job, boolean pending, boolean indexed, Instant next) {
        jdbc.update("""
                UPDATE memory_vector_sync SET pending=?,indexed=?,next_check=?
                WHERE index_key=? AND memory_id=? AND version=? AND revision=?
                """, pending, indexed, Timestamp.from(next), key, job.id(), job.version(), job.revision());
    }

    void rebuild() {
        jdbc.update("""
                UPDATE memory_vector_sync SET revision=revision+1,pending=TRUE,next_check=CURRENT_TIMESTAMP
                WHERE index_key=?
                """, key);
    }

    void forgetDeleted(Job job) {
        jdbc.update("""
                DELETE FROM memory_vector_sync v WHERE index_key=? AND memory_id=? AND version=? AND revision=?
                AND NOT EXISTS (SELECT 1 FROM memory_published p WHERE p.memory_id=v.memory_id AND p.version=v.version)
                """, key, job.id(), job.version(), job.revision());
    }
}
