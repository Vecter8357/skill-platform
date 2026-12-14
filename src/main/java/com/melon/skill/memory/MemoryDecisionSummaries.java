package com.melon.skill.memory;

import com.fasterxml.jackson.databind.JsonNode;
import com.melon.skill.access.MemoryAccess;
import com.melon.skill.storage.SkillStore;
import com.melon.skill.support.Digests;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static com.melon.skill.memory.MemoryTaskContext.fields;
import static com.melon.skill.memory.MemoryTaskContext.requireReportText;
import static com.melon.skill.support.Checks.require;
import static com.melon.skill.support.Checks.traceIdentifier;

/** Agent-authored notes for review. Host evidence retains its own lifecycle and authority. */
/**
 * 决策摘要存储服务，接收宿主上报的决策并建立可检索的摘要索引。
 */
@Component
@ConditionalOnProperty(prefix = "skill-platform.memory", name = "enabled", havingValue = "true")
public final class MemoryDecisionSummaries {
    private static final String CATEGORY = "memory-decision-summary";
    record Decision(String action, String basis, String toolCallId) {}
    record Summary(int schemaVersion, String taskContextId, String reportId, String traceId,
                   List<Decision> decisions, String outcome) {}
    public record Receipt(String taskContextId, String reportId, String status) {}
    private record IndexedSummary(String key, Summary summary, Timestamp receivedAt) {}

    private final SkillStore store;
    private final MemoryTaskInbox tasks;
    private final MemoryTraceStore traces;
    private final JdbcTemplate jdbc;

    MemoryDecisionSummaries(SkillStore store, MemoryTaskInbox tasks, MemoryTraceStore traces, JdbcTemplate jdbc) {
        this.store = store;
        this.tasks = tasks;
        this.traces = traces;
        this.jdbc = jdbc;
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS memory_decision_index (
                    document_id VARCHAR(64) PRIMARY KEY, task_context_id VARCHAR(120) NOT NULL, received_at TIMESTAMP NOT NULL
                )
                """);
        jdbc.execute("CREATE INDEX IF NOT EXISTS memory_decision_task_idx ON memory_decision_index(task_context_id,received_at)");
        jdbc.execute("ALTER TABLE memory_decision_index ADD COLUMN IF NOT EXISTS trace_id VARCHAR(120)");
        jdbc.execute("CREATE INDEX IF NOT EXISTS memory_decision_trace_idx ON memory_decision_index(task_context_id,trace_id,received_at)");
        // Bind reports accepted before the admin list was added to the task they belong to.
        store.transaction(() -> {
            for (var row : jdbc.query("""
                    SELECT s.document_id,s.payload,s.created_at FROM skill_documents s
                    WHERE s.category=? AND s.revision=0 AND NOT EXISTS (
                        SELECT 1 FROM memory_decision_index i WHERE i.document_id=s.document_id
                    )
                    """, (rs, n) -> new IndexedSummary(rs.getString(1), decode(rs.getString(2)), rs.getTimestamp(3)), CATEGORY)) {
                index(row.key(), row.summary(), row.receivedAt());
            }
            for (var row : jdbc.query("""
                    SELECT i.document_id,s.payload,i.received_at FROM memory_decision_index i
                    JOIN skill_documents s ON s.document_id=i.document_id
                    WHERE s.category=? AND s.revision=0 AND i.trace_id IS NULL
                    """, (rs, n) -> new IndexedSummary(rs.getString(1), decode(rs.getString(2)), rs.getTimestamp(3)), CATEGORY)) {
                jdbc.update("UPDATE memory_decision_index SET trace_id=? WHERE document_id=?",
                        traceIndexValue(row.summary()), row.key());
            }
            return null;
        });
    }

    public Receipt accept(String authorization, JsonNode data) {
        Summary summary = read(data);
        return store.transaction(() -> {
            var task = tasks.find(summary.taskContextId()).orElseThrow(MemoryDecisionSummaries::missing);
            if (!task.owner().equals(MemoryAccess.owner(authorization))) throw missing();
            if (summary.traceId() != null) traces.requireOwner(summary.traceId(), task.owner());
            String key = key(summary.taskContextId(), summary.reportId());
            var prev = store.get(CATEGORY, key, 0, Summary.class);
            if (prev.isPresent() && !prev.get().equals(summary)) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "决策摘要报告 ID 已用于其他内容");
            }
            if (prev.isEmpty()) {
                store.save(CATEGORY, key, 0, summary);
                index(key, summary, Timestamp.from(Instant.now()));
                if (summary.traceId() != null) traces.changed(summary.traceId());
                else traces.forTask(summary.taskContextId()).forEach(t -> traces.changed(t.id()));
            }
            return new Receipt(summary.taskContextId(), summary.reportId(), "RECEIVED");
        });
    }

    List<Summary> list(String taskId, int offset, int limit) {
        return jdbc.query("""
                SELECT s.payload FROM memory_decision_index i JOIN skill_documents s ON s.document_id=i.document_id
                WHERE i.task_context_id=? AND s.category=? AND s.revision=0
                ORDER BY i.received_at DESC,i.document_id LIMIT ? OFFSET ?
                """, (row, n) -> decode(row.getString(1)), taskId, CATEGORY, limit, offset);
    }

    private void index(String key, Summary summary, Timestamp receivedAt) {
        jdbc.update("INSERT INTO memory_decision_index (document_id,task_context_id,received_at,trace_id) VALUES (?,?,?,?)",
                key, summary.taskContextId(), receivedAt, traceIndexValue(summary));
    }

    private static String traceIndexValue(Summary summary) {
        // 空字符串表示上报时未关联轨迹，NULL 留给旧索引的迁移。
        return summary.traceId() == null ? "" : summary.traceId();
    }

    // 未指定轨迹的旧摘要仅在任务唯一对应一次尝试时可用。
    List<Summary> forTrace(String taskId, String traceId) {
        var reports = jdbc.query("""
                SELECT s.payload FROM memory_decision_index i JOIN skill_documents s ON s.document_id=i.document_id
                WHERE ((i.trace_id=? AND (? IS NULL OR i.task_context_id=?)) OR (i.trace_id='' AND i.task_context_id=?))
                    AND s.category=? AND s.revision=0
                ORDER BY i.received_at DESC,i.document_id
                """, (row, n) -> decode(row.getString(1)), traceId, taskId, taskId, taskId, CATEGORY);
        if (reports.stream().anyMatch(r -> r.traceId()==null) && traces.forTask(taskId).size()!=1)
            return reports.stream().filter(r -> r.traceId()!=null).toList();
        return reports;
    }

    private Summary decode(String value) {
        return store.read(value.getBytes(StandardCharsets.UTF_8), Summary.class);
    }
    Summary get(String taskId, String reportId) {
        traceIdentifier(taskId);
        traceIdentifier(reportId);
        return store.get(CATEGORY, key(taskId, reportId), 0, Summary.class)
                .orElseThrow(MemoryDecisionSummaries::missing);
    }

    private static Summary read(JsonNode data) {
        fields(data, Set.of("schemaVersion", "taskContextId", "reportId", "traceId", "decisions", "outcome"));
        require(data.path("schemaVersion").isIntegralNumber() && data.path("schemaVersion").canConvertToInt()
                && data.path("schemaVersion").intValue() == 1, "不支持的决策摘要版本");
        String taskId = data.path("taskContextId").textValue(), report = data.path("reportId").textValue();
        traceIdentifier(taskId);
        traceIdentifier(report);
        String trace = optionalId(data, "traceId");
        JsonNode decisions = data.path("decisions");
        require(decisions.isArray() && decisions.size() >= 1 && decisions.size() <= 6, "需要 1 至 6 条可观察决策");
        var items = new ArrayList<Decision>();
        for (JsonNode item : decisions) {
            fields(item, Set.of("action", "basis", "toolCallId"));
            items.add(new Decision(requireReportText(item.path("action").textValue(), 120),
                    requireReportText(item.path("basis").textValue(), 160), optionalId(item, "toolCallId")));
        }
        return new Summary(1, taskId, report, trace, List.copyOf(items), requireReportText(data.path("outcome").textValue(), 160));
    }

    private static String optionalId(JsonNode data, String field) {
        if (!data.has(field)) return null;
        String value = data.path(field).textValue();
        traceIdentifier(value);
        return value;
    }

    private static String key(String taskId, String reportId) {
        return Digests.sha256((taskId + "\n" + reportId).getBytes(StandardCharsets.UTF_8));
    }

    private static ResponseStatusException missing() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "决策摘要或所属任务不可用");
    }
}
