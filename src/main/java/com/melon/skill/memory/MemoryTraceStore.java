package com.melon.skill.memory;

import com.melon.skill.access.MemoryAccess;
import com.melon.skill.storage.SkillStore;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;

import static com.melon.skill.support.Checks.require;
/**
 * Memory 轨迹持久化服务，负责事件幂等写入、顺序校验和按轨迹读取。
 */

@Component
@ConditionalOnProperty(prefix = "skill-platform.memory", name = "enabled", havingValue = "true")
public final class MemoryTraceStore {
    record Entry(String role, MemoryTrace event) {}
    record Trace(String id, String root, String intent, int revision, String state, Instant updated) {}

    private final JdbcTemplate jdbc;
    private final SkillStore store;
    private final MemoryTaskInbox tasks;

    MemoryTraceStore(JdbcTemplate jdbc, SkillStore store, MemoryTaskInbox tasks) {
        this.jdbc = jdbc;
        this.store = store;
        this.tasks = tasks;
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS memory_trace_inbox (
                    trace_id VARCHAR(120) PRIMARY KEY, root_id VARCHAR(120) NOT NULL, intent VARCHAR(120) NOT NULL,
                    revision INTEGER NOT NULL, state VARCHAR(32) NOT NULL,
                    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
                )
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS memory_trace_event (
                    actor VARCHAR(128) NOT NULL, event_id VARCHAR(120) NOT NULL,
                    trace_id VARCHAR(120) NOT NULL REFERENCES memory_trace_inbox(trace_id),
                    seq INTEGER NOT NULL, role VARCHAR(12) NOT NULL, payload CLOB NOT NULL,
                    PRIMARY KEY (actor, event_id), UNIQUE(trace_id, actor, seq)
                )
                """);
        jdbc.execute("CREATE INDEX IF NOT EXISTS memory_inbox_state_idx ON memory_trace_inbox(state, updated_at)");
        jdbc.execute("CREATE INDEX IF NOT EXISTS memory_inbox_root_idx ON memory_trace_inbox(root_id, updated_at)");
    }

    public void accept(MemoryTrace event, MemoryAccess.Role role) {
        event.validate(role);
        String actor = role + ":" + event.producerId();
        store.transaction(() -> {
            List<String> previous = jdbc.queryForList("SELECT payload FROM memory_trace_event WHERE actor=? AND event_id=?",
                    String.class, actor, event.eventId());
            if (!previous.isEmpty()) {
                if (!decode(previous.getFirst()).equals(event)) throw conflict();
                return null;
            }
            Trace trace = find(event.traceId());
            if (trace == null) {
                jdbc.update("INSERT INTO memory_trace_inbox (trace_id, root_id, intent, revision, state) VALUES (?,?,?,0,'PENDING')",
                        event.traceId(), event.rootRequestId(), event.intent());
            } else if (!trace.root().equals(event.rootRequestId()) || !trace.intent().equals(event.intent())) {
                throw conflict();
            }
            if (trace != null && "REVOKED".equals(trace.state())) throw conflict();
            if (Boolean.TRUE.equals(jdbc.queryForObject(
                    "SELECT COUNT(*) > 0 FROM memory_trace_event WHERE trace_id=? AND actor=? AND seq=?",
                    Boolean.class, event.traceId(), actor, event.sequence()))) throw conflict();
            if (event.type() == MemoryTrace.Type.TASK_STARTED && event.data().has("taskContextId")) {
                tasks.bind(event.data().path("taskContextId").textValue(), event.rootRequestId(), event.intent());
            }
            Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM memory_trace_event WHERE trace_id=?", Integer.class, event.traceId());
            require(count != null && count < 1024, "任务轨迹事件超出上限");
            jdbc.update("INSERT INTO memory_trace_event (actor,event_id,trace_id,seq,role,payload) VALUES (?,?,?,?,?,?)",
                    actor, event.eventId(), event.traceId(), event.sequence(), role.name(),
                    new String(store.bytes(event), StandardCharsets.UTF_8));
            // 脚本的本地超时等观测只供审计，平台运行回执决定样本有效性。
            if (event.type() != MemoryTrace.Type.SKILL_OBSERVATION) jdbc.update("""
                    UPDATE memory_trace_inbox SET revision=revision+1, state='PENDING', updated_at=CURRENT_TIMESTAMP WHERE trace_id=?
                    """, event.traceId());
            return null;
        });
    }

    public void acceptAll(List<MemoryTrace> events) {
        require(events != null && !events.isEmpty() && events.size() <= 128, "轨迹批次超出范围");
        store.transaction(() -> {
            for (MemoryTrace event : events) {
                require(event != null, "缺少轨迹事件");
                accept(event, MemoryAccess.roleFor(event.type()));
            }
            return null;
        });
    }

    boolean revoke(String id) {
        return store.transaction(() -> jdbc.update("""
                UPDATE memory_trace_inbox SET revision=revision+1, state='REVOKED', updated_at=CURRENT_TIMESTAMP
                WHERE trace_id=? AND state <> 'REVOKED'
                """, id) == 1);
    }

    List<java.util.Map<String, Object>> counts() {
        return jdbc.queryForList("SELECT state, COUNT(*) AS count FROM memory_trace_inbox GROUP BY state ORDER BY state");
    }

    Trace find(String id) {
        return jdbc.query("SELECT trace_id,root_id,intent,revision,state,updated_at FROM memory_trace_inbox WHERE trace_id=?",
                (row, index) -> trace(row), id)
                .stream().findFirst().orElse(null);
    }

    List<Trace> recent(int offset, int limit) {
        return jdbc.query("""
                SELECT trace_id,root_id,intent,revision,state,updated_at FROM memory_trace_inbox
                ORDER BY updated_at DESC, trace_id LIMIT ? OFFSET ?
                """, (row, index) -> trace(row), limit, offset);
    }

    List<Trace> forTask(String taskId) {
        return tasks.root(taskId).map(rootId -> jdbc.query("""
                SELECT t.trace_id,t.root_id,t.intent,t.revision,t.state,t.updated_at,e.payload FROM memory_trace_inbox t
                JOIN memory_trace_event e ON e.trace_id=t.trace_id AND e.role='HOST' AND e.seq=1
                WHERE t.root_id=? ORDER BY t.updated_at DESC,t.trace_id
                """, (row, index) -> {
            var start = decode(row.getString(7));
            return start.type() == MemoryTrace.Type.TASK_STARTED && taskId.equals(start.data().path("taskContextId").textValue())
                    ? trace(row) : null;
        }, rootId).stream().filter(java.util.Objects::nonNull).distinct().toList()).orElseGet(List::of);
    }

    List<Trace> pending(Instant cutoff, int limit) {
        return jdbc.query("""
                SELECT trace_id,root_id,intent,revision,state,updated_at FROM memory_trace_inbox
                WHERE state IN ('PENDING','WAITING','RETRY') AND updated_at<=?
                ORDER BY CASE WHEN state='WAITING' THEN 1 ELSE 0 END, updated_at, trace_id LIMIT ?
                """, (row, index) -> trace(row), java.sql.Timestamp.from(cutoff), limit);
    }

    boolean state(Trace trace, String state) {
        return jdbc.update("UPDATE memory_trace_inbox SET state=? WHERE trace_id=? AND revision=?",
                state, trace.id(), trace.revision()) == 1;
    }

    List<Entry> events(String id) {
        return jdbc.query("SELECT role,payload FROM memory_trace_event WHERE trace_id=? ORDER BY actor,seq",
                (row, index) -> new Entry(row.getString(1), decode(row.getString(2))), id);
    }

    private MemoryTrace decode(String value) {
        return store.read(value.getBytes(StandardCharsets.UTF_8), MemoryTrace.class);
    }

    private static Trace trace(ResultSet row) throws SQLException {
        return new Trace(row.getString(1), row.getString(2), row.getString(3), row.getInt(4),
                row.getString(5), row.getTimestamp(6).toInstant());
    }

    private static ResponseStatusException conflict() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "轨迹标识或序号冲突");
    }
}
