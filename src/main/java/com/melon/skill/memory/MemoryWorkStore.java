package com.melon.skill.memory;

import com.melon.skill.storage.SkillStore;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static com.melon.skill.memory.MemoryRecords.*;
/**
 * Memory 工作状态存储，负责临时任务和批处理状态的 JSON 序列化与持久化。
 */

@Component
@ConditionalOnProperty(prefix = "skill-platform.memory", name = "enabled", havingValue = "true")
final class MemoryWorkStore {
    private final JdbcTemplate jdbc;
    private final SkillStore store;

    MemoryWorkStore(JdbcTemplate jdbc, SkillStore store) {
        this.jdbc = jdbc;
        this.store = store;
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS memory_sample (
                    group_id VARCHAR(64) NOT NULL, root_id VARCHAR(120) NOT NULL, trace_id VARCHAR(120) NOT NULL,
                    trace_revision INTEGER NOT NULL, payload CLOB NOT NULL,
                    PRIMARY KEY (group_id,root_id)
                )
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS memory_sample_evidence (
                    group_id VARCHAR(64) NOT NULL, root_id VARCHAR(120) NOT NULL, trace_id VARCHAR(120) NOT NULL,
                    trace_revision INTEGER NOT NULL, payload CLOB NOT NULL,
                    PRIMARY KEY (group_id,root_id,trace_id,trace_revision)
                )
                """);
        jdbc.execute("""
                INSERT INTO memory_sample_evidence (group_id,root_id,trace_id,trace_revision,payload)
                SELECT s.group_id,s.root_id,s.trace_id,s.trace_revision,s.payload FROM memory_sample s
                WHERE NOT EXISTS (SELECT 1 FROM memory_sample_evidence e WHERE e.group_id=s.group_id
                    AND e.root_id=s.root_id AND e.trace_id=s.trace_id AND e.trace_revision=s.trace_revision)
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS memory_run_evidence (
                    scope VARCHAR(5) NOT NULL, run_id VARCHAR(120) NOT NULL, root_id VARCHAR(120) NOT NULL,
                    group_id VARCHAR(64) NOT NULL, PRIMARY KEY(scope,run_id)
                )
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS memory_candidate (
                    candidate_id VARCHAR(68) PRIMARY KEY, group_id VARCHAR(64) NOT NULL, state VARCHAR(16) NOT NULL,
                    payload CLOB, created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL
                )
                """);
    }

    boolean sample(Sample sample) {
        String scope = sample.skill() == null ? "TASK" : "SKILL";
        for (String runId : sample.skillRunIds()) {
            List<Boolean> binding = jdbc.query("""
                    SELECT root_id=? AND group_id=? FROM memory_run_evidence WHERE scope=? AND run_id=?
                    """, (row, index) -> row.getBoolean(1), sample.root(), sample.group(), scope, runId);
            if (!binding.isEmpty() && !binding.getFirst()) return false;
        }
        for (String runId : sample.skillRunIds()) {
            jdbc.update("""
                    MERGE INTO memory_run_evidence (scope,run_id,root_id,group_id) KEY(scope,run_id) VALUES(?,?,?,?)
                    """, scope, runId, sample.root(), sample.group());
        }
        String payload = asJson(sample);
        if (!current(sample)) jdbc.update("""
                INSERT INTO memory_sample_evidence (group_id,root_id,trace_id,trace_revision,payload) VALUES(?,?,?,?,?)
                """, sample.group(), sample.root(), sample.traceId(), sample.traceRevision(), payload);
        // evidence 留存发布使用的快照，sample 只保留每个根任务的一份有效聚合样本。
        if (Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT COUNT(*) > 0 FROM memory_sample s JOIN memory_trace_inbox i ON i.trace_id=s.trace_id
                WHERE s.group_id=? AND s.root_id=? AND i.state<>'REVOKED'
                """, Boolean.class, sample.group(), sample.root()))) return true;
        jdbc.update("""
                MERGE INTO memory_sample (group_id,root_id,trace_id,trace_revision,payload)
                KEY(group_id,root_id) VALUES(?,?,?,?,?)
                """, sample.group(), sample.root(), sample.traceId(), sample.traceRevision(), payload);
        return true;
    }

    List<String> readyGroups(int minimum) {
        return jdbc.queryForList("""
                SELECT s.group_id FROM memory_sample s JOIN memory_trace_inbox i
                ON i.trace_id=s.trace_id AND i.state<>'REVOKED'
                GROUP BY s.group_id HAVING COUNT(*)>=? ORDER BY s.group_id
                """, String.class, minimum);
    }

    List<Sample> currentSamples(String group, int limit) {
        return jdbc.query("""
                SELECT s.payload FROM memory_sample s JOIN memory_trace_inbox i
                ON i.trace_id=s.trace_id AND i.state<>'REVOKED'
                WHERE s.group_id=? ORDER BY i.updated_at DESC, s.root_id LIMIT ?
                """, (row, index) -> read(row.getString(1), Sample.class), group, limit);
    }

    boolean attempted(String id) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT COUNT(*) > 0 FROM memory_candidate WHERE candidate_id=?",
                Boolean.class, id));
    }

    void candidate(String id, String group, Candidate candidate) {
        jdbc.update("INSERT INTO memory_candidate (candidate_id,group_id,state,payload) VALUES (?,?,?,?)",
                id, group, candidate == null ? "REJECTED" : "CANDIDATE", candidate == null ? null : asJson(candidate));
    }

    List<Candidate> candidates() {
        return jdbc.query("SELECT payload FROM memory_candidate WHERE state='CANDIDATE' ORDER BY created_at DESC LIMIT 100",
                (row, index) -> read(row.getString(1), Candidate.class));
    }

    Candidate get(String id) {
        return jdbc.query("SELECT payload FROM memory_candidate WHERE candidate_id=? AND state='CANDIDATE'",
                (row, index) -> read(row.getString(1), Candidate.class), id).stream().findFirst().orElse(null);
    }

    boolean current(Sample sample) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT COUNT(*) > 0 FROM memory_sample_evidence s JOIN memory_trace_inbox i
                ON i.trace_id=s.trace_id AND i.state<>'REVOKED'
                WHERE s.group_id=? AND s.root_id=? AND s.trace_id=? AND s.trace_revision=?
                """, Boolean.class, sample.group(), sample.root(), sample.traceId(), sample.traceRevision()));
    }

    private String asJson(Object body) {
        return new String(store.bytes(body), StandardCharsets.UTF_8);
    }

    private <T> T read(String body, Class<T> type) {
        return store.read(body.getBytes(StandardCharsets.UTF_8), type);
    }
}
