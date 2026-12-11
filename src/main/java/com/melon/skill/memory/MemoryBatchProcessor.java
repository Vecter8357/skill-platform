package com.melon.skill.memory;

import com.fasterxml.jackson.databind.JsonNode;
import com.melon.skill.config.MemorySettings;
import com.melon.skill.storage.SkillStore;
import com.melon.skill.support.Digests;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientException;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.IntStream;

import static com.melon.skill.support.Checks.require;
import static com.melon.skill.support.Checks.traceIdentifier;

/** 将宿主上报按实际任务类型交给模型整理，只生成待人工确认的 Skill。 */
@Component
@ConditionalOnProperty(prefix = "skill-platform.memory", name = "enabled", havingValue = "true")
final class MemoryBatchProcessor {
    private static final Logger log = LoggerFactory.getLogger(MemoryBatchProcessor.class);
    private static final String BATCHES = "agent-skill-batch";

    record Omission(String traceId, List<String> legacyCandidates, String reason) {}
    record BatchResult(String id, int sourceCount, List<AgentSkills.Version> drafts,
                       Map<String, List<AgentSkills.Ref>> legacy, List<Omission> unassigned) {}
    private record Material(MemoryTraceStore.Trace trace, List<String> legacyCandidates, Map<String, Object> input) {}

    private final MemorySettings settings;
    private final SkillStore store;
    private final JdbcTemplate jdbc;
    private final MemoryTraceStore traces;
    private final MemoryTaskInbox tasks;
    private final MemoryDecisionSummaries decisions;
    private final MemoryModel model;
    private final AgentSkills skills;
    private final AtomicBoolean running = new AtomicBoolean();

    MemoryBatchProcessor(MemorySettings settings, SkillStore store, JdbcTemplate jdbc, MemoryTraceStore traces,
                         MemoryTaskInbox tasks, MemoryDecisionSummaries decisions, MemoryModel model, AgentSkills skills) {
        this.settings = settings;
        this.store = store;
        this.jdbc = jdbc;
        this.traces = traces;
        this.tasks = tasks;
        this.decisions = decisions;
        this.model = model;
        this.skills = skills;
    }

    @Scheduled(initialDelayString = "${skill-platform.memory.schedule-ms:86400000}",
            fixedDelayString = "${skill-platform.memory.schedule-ms:86400000}")
    void scheduled() {
        if (running.get()) return;
        try {
            process(List.of());
        } catch (RestClientException | IllegalArgumentException | ResponseStatusException error) {
            log.warn("Skill 归纳批次暂未完成，待下次重试。原因类型 {}", error.getClass().getSimpleName());
        }
    }

    BatchResult process(List<String> legacyCandidates) {
        return process(legacyCandidates, List.of(), null);
    }

    BatchResult process(List<String> legacyCandidates, List<String> traceIds, String reprocessId) {
        require(legacyCandidates.isEmpty() || traceIds.isEmpty(), "历史候选与轨迹必须分批提交");
        require(traceIds.size() <= 32 && traceIds.stream().distinct().count() == traceIds.size(), "轨迹编号重复或超出批次上限");
        traceIds.forEach(com.melon.skill.support.Checks::traceIdentifier);
        if (reprocessId != null) {
            traceIdentifier(reprocessId);
            require(!traceIds.isEmpty(), "全量重处理编号需要指定轨迹");
        }
        if (!running.compareAndSet(false, true)) throw new ResponseStatusException(HttpStatus.CONFLICT, "正在归纳 Skill");
        try {
            return organize(legacyCandidates.stream().sorted().toList(), traceIds.stream().sorted().toList(), reprocessId);
        } finally {
            running.set(false);
        }
    }

    private BatchResult organize(List<String> legacyCandidates, List<String> traceIds, String reprocessId) {
        boolean historical = !legacyCandidates.isEmpty() || !traceIds.isEmpty();
        Map<String, List<String>> selected = legacyCandidates.isEmpty() ? new LinkedHashMap<>() : legacySources(legacyCandidates);
        // 指定轨迹时直接读取现存上报，不受旧状态、等待时间及完成标记限制。
        traceIds.forEach(traceId -> selected.put(traceId, List.of()));
        if (!historical) {
            traces.pending(Instant.now().minus(settings.settleDelay()), settings.batchSize())
                    .forEach(trace -> selected.put(trace.id(), List.of()));
        }
        var collected = store.transaction(() -> collect(selected, historical));
        if (collected.isEmpty()) return new BatchResult(null, 0, List.of(), Map.of(), List.of());
        var input = IntStream.range(0, collected.size()).mapToObj(i -> {
            var data = new LinkedHashMap<>(collected.get(i).input());
            data.put("index", i + 1);
            return Map.copyOf(data);
        }).toList();
        // 有重处理编号时允许同一批材料重新归纳，重试相同编号沿用已有结果。
        String batchPolicy = traceIds.isEmpty() ? "agent-skill-v1" : "agent-skill-reprocess:" + (reprocessId == null ? "" : reprocessId);
        String key = Digests.sha256(store.bytes(List.of(batchPolicy, legacyCandidates,
                collected.stream().map(item -> List.of(item.trace().id(), item.trace().revision())).toList())));
        var previous = store.get(BATCHES, key, 0, BatchResult.class);
        if (previous.isPresent()) return previous.get();
        var organized = model.organize(input, skills.latestDrafts());
        return store.transaction(() -> {
            var repeated = store.get(BATCHES, key, 0, BatchResult.class);
            if (repeated.isPresent()) return repeated.get();
            // 归纳期间收件可以继续。若原材料更新，重试批次以避免将旧结果写成最新版本。
            for (Material item : collected) {
                if (!traces.state(item.trace(), "ORGANIZED")) {
                    throw new ResponseStatusException(HttpStatus.CONFLICT, "归纳期间收到新上报，请重试");
                }
            }
            var drafts = new ArrayList<AgentSkills.Version>();
            var legacy = new LinkedHashMap<String, List<AgentSkills.Ref>>();
            legacyCandidates.forEach(id -> legacy.put(id, new ArrayList<>()));
            for (var proposal : organized.skills()) {
                var source = proposal.sources().stream().map(i -> collected.get(i - 1)).map(item ->
                        new AgentSkills.Source(item.trace().id(), item.trace().revision(), item.legacyCandidates())).toList();
                var draft = skills.draft(proposal, source);
                drafts.add(draft);
                var ref = new AgentSkills.Ref(draft.skill().id(), draft.skill().version());
                source.stream().flatMap(item -> item.legacyCandidates().stream()).distinct()
                        .forEach(id -> legacy.get(id).add(ref));
            }
            var omissions = organized.unassigned().stream().map(item -> {
                var source = collected.get(item.source() - 1);
                return new Omission(source.trace().id(), source.legacyCandidates(), item.reason());
            }).toList();
            var result = new BatchResult(key, collected.size(), List.copyOf(drafts), legacy, omissions);
            store.save(BATCHES, key, 0, result);
            return result;
        });
    }

    private List<Material> collect(Map<String, List<String>> selected, boolean historical) {
        var result = new ArrayList<Material>();
        for (var entry : selected.entrySet()) {
            var trace = traces.find(entry.getKey());
            if (trace == null || "REVOKED".equals(trace.state())) {
                if (historical) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "来源轨迹不可用 " + entry.getKey());
                continue;
            }
            var events = traces.events(trace.id()).stream().map(MemoryTraceStore.Entry::event).toList();
            if (!historical && events.stream().noneMatch(event -> event.type() == MemoryTrace.Type.TASK_COMPLETED)) {
                traces.state(trace, "WAITING");
                continue;
            }
            var input = new LinkedHashMap<String, Object>();
            input.put("reportedIntent", trace.intent());
            String taskId = events.stream().filter(event -> event.type() == MemoryTrace.Type.TASK_STARTED)
                    .map(event -> event.data().path("taskContextId").textValue())
                    .filter(java.util.Objects::nonNull).findFirst().orElse(null);
            var reports = decisions.forTrace(taskId, trace.id());
            if (taskId == null && !reports.isEmpty()) taskId = reports.getFirst().taskContextId();
            if (taskId != null) {
                tasks.find(taskId).ifPresent(task -> {
                    input.put("task", task.context().task());
                    input.put("constraints", task.context().constraints());
                });
                input.put("reports", reports.stream()
                        .map(report -> Map.of("decisions", report.decisions(), "outcome", report.outcome())).toList());
            }
            input.put("events", modelEvents(events));
            result.add(new Material(trace, entry.getValue(), input));
        }
        return result;
    }

    private Object modelEvents(List<MemoryTrace> events) {
        var observations = events.stream().map(event -> Map.of("type", event.type(), "sequence", event.sequence(),
                "data", event.data())).toList();
        if (store.bytes(observations).length <= 10_000) return observations;
        // 长轨迹以执行概况入模，完整事件保存在收件库，模型仍使用任务描述及逐条决策依据。
        var eventCounts = new LinkedHashMap<String, Integer>();
        var toolCounts = new LinkedHashMap<String, Integer>();
        events.forEach(event -> {
            eventCounts.merge(event.type().name(), 1, Integer::sum);
            if (event.type() == MemoryTrace.Type.TOOL_RESULT) {
                var tool = event.data().path("capabilityId").asText("unspecified");
                if (tool.length() <= 120 && (toolCounts.size() < 32 || toolCounts.containsKey(tool))) {
                    toolCounts.merge(tool, 1, Integer::sum);
                }
            }
        });
        return Map.of("eventCounts", eventCounts, "toolCounts", toolCounts,
                "status", events.stream().filter(event -> event.type() == MemoryTrace.Type.TASK_COMPLETED)
                        .map(event -> event.data().path("status").asText()).filter(value -> value.length() <= 120)
                        .findFirst().orElse(""));
    }

    private Map<String, List<String>> legacySources(List<String> candidateIds) {
        require(candidateIds.size() <= 12 && candidateIds.stream().distinct().count() == candidateIds.size(),
                "历史草稿编号重复或超出批次上限");
        if (!Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT COUNT(*) > 0 FROM information_schema.tables
                WHERE UPPER(table_schema)='PUBLIC' AND UPPER(table_name)='MEMORY_CANDIDATE'
                """, Boolean.class))) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "无历史草稿");
        }
        var selected = new LinkedHashMap<String, List<String>>();
        // 仅用旧草稿定位原始上报。历史候选和发布数据留在原表。
        for (String id : candidateIds) {
            traceIdentifier(id);
            var payload = jdbc.queryForList("SELECT payload FROM memory_candidate WHERE candidate_id=? AND state='CANDIDATE'",
                    String.class, id).stream().findFirst()
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "历史草稿不存在 " + id));
            JsonNode sources = store.read(payload.getBytes(StandardCharsets.UTF_8), JsonNode.class).path("evidence");
            require(sources.isArray() && !sources.isEmpty(), "历史草稿没有轨迹 " + id);
            sources.forEach(source -> {
                String traceId = source.path("traceId").textValue();
                traceIdentifier(traceId);
                selected.computeIfAbsent(traceId, ignored -> new ArrayList<>()).add(id);
            });
        }
        return selected;
    }
}
