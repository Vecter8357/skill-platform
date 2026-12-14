package com.melon.skill.memory;

import com.fasterxml.jackson.databind.JsonNode;
import com.melon.skill.config.MemorySettings;
import com.melon.skill.config.MemoryModelSettings;
import java.util.Set;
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
    private record Material(MemoryTraceStore.Trace trace, List<String> legacyCandidates, EvidenceAssembler.Sample sample) {}
    record Assignment(String traceId, String type, String snapshot, List<String> legacyCandidates) {}
    private record Plan(SkillSpec spec, AgentSkills.View base, List<Material> material) {}

    private final MemorySettings settings;
    private final SkillStore store;
    private final JdbcTemplate jdbc;
    private final MemoryTraceStore traces;
    private final EvidenceAssembler assembler;
    private final MemoryModelSettings settingsModel;
    private final MemoryModel model;
    private final AgentSkills skills;
    private final AtomicBoolean running = new AtomicBoolean();

    MemoryBatchProcessor(MemorySettings settings, SkillStore store, JdbcTemplate jdbc, MemoryTraceStore traces,
                         EvidenceAssembler assembler, MemoryModelSettings settingsModel, MemoryModel model, AgentSkills skills) {
        this.settings = settings;
        this.store = store;
        this.jdbc = jdbc;
        this.traces = traces;
        this.assembler = assembler;
        this.settingsModel = settingsModel;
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
        String key = digest(List.of("phase-1",MemoryModel.PROMPT,settingsModel.modelName(),legacyCandidates,traceIds,
                reprocessId==null ? "" : reprocessId,collected.stream().map(m -> m.sample().key()).toList()));
        var previous = store.get(BATCHES,key,0,BatchResult.class);
        if (previous.isPresent()) return previous.get();

        var eligible = new ArrayList<Material>();
        var omissions = new ArrayList<Omission>();
        for (var item : collected) {
            String reason = item.sample().omission();
            if (reason == null) eligible.add(item);
            else omissions.add(new Omission(item.trace().id(),item.legacyCandidates(),reason));
        }
        var plans = new ArrayList<Plan>();
        var assignments = new LinkedHashMap<String,String>();
        if (!eligible.isEmpty()) {
            var grouping = store.get("skill-classification",key,0,MemoryModel.Classification.class).orElseGet(() -> {
                var inputs = IntStream.range(0,eligible.size()).mapToObj(i -> eligible.get(i).sample().projection(i+1,false)).toList();
                var result = model.classify(inputs,skills.directory());
                store.save("skill-classification",key,0,result);
                return result;
            });
            for (var unassigned : grouping.unassigned()) {
                var item = eligible.get(unassigned.source()-1);
                omissions.add(new Omission(item.trace().id(),item.legacyCandidates(),ReportText.clean(unassigned.reason())));
            }
            var history = store.list("skill-group",Assignment.class);
            for (var group : grouping.groups()) {
                var members = group.sources().stream().map(i -> eligible.get(i-1)).toList();
                members.forEach(m -> assignments.put(m.trace().id(),group.taskType()));
                var plan = prepare(group.taskType(),members,history,selected.keySet(),key);
                if (plan==null) {
                    members.forEach(m -> omissions.add(new Omission(m.trace().id(),m.legacyCandidates(),"BOUNDARY_ONLY")));
                } else plans.add(plan);
            }
        }

        return store.transaction(() -> {
            var repeated = store.get(BATCHES,key,0,BatchResult.class);
            if (repeated.isPresent()) return repeated.get();
            for (var item : collected) {
                checkFresh(item);
                if (!traces.state(item.trace(),"ORGANIZED"))
                    throw new ResponseStatusException(HttpStatus.CONFLICT,"轨迹已更新");
                String type = assignments.get(item.trace().id());
                store.save("skill-group",item.trace().id(),0,new Assignment(item.trace().id(),type,item.sample().key(),item.legacyCandidates()));
            }
            var drafts = new ArrayList<AgentSkills.Version>();
            var legacy = new LinkedHashMap<String,List<AgentSkills.Ref>>();
            legacyCandidates.forEach(id -> legacy.put(id,new ArrayList<>()));
            for (var plan : plans) {
                plan.material().forEach(this::checkFresh);
                var source = plan.material().stream().map(m -> new AgentSkills.Source(m.trace().id(),m.trace().revision(),m.legacyCandidates())).toList();
                var result = skills.draft(plan.spec(),source,plan.material().stream().map(Material::sample).toList(),plan.base(),settingsModel.modelName());
                if (result.created()) drafts.add(result.version());
                var ref = new AgentSkills.Ref(result.version().skill().id(),result.version().skill().version());
                source.stream().flatMap(item -> item.legacyCandidates().stream()).distinct().filter(legacy::containsKey)
                        .forEach(id -> legacy.get(id).add(ref));
            }
            var result = new BatchResult(key,collected.size(),List.copyOf(drafts),legacy,List.copyOf(omissions));
            store.save(BATCHES,key,0,result);
            return result;
        });
    }

    private void checkFresh(Material item) {
        if (!assembler.get(item.trace().id()).key().equals(item.sample().key()))
            throw new ResponseStatusException(HttpStatus.CONFLICT,"归纳期间收到新材料，请重试");
    }

    private String digest(Object input) { return Digests.sha256(store.bytes(input)); }

    private Plan prepare(String type, List<Material> members, List<Assignment> history, Set<String> selected, String batch) {
        var result = new ArrayList<>(members);
        var base = skills.baseline(type);
        int budget = 380_000 - (base==null ? 0 : store.bytes(base.content()).length);
        for (var m : members) budget -= bytes(m);
        require(budget>=0,"本组材料超限，请缩小批次");
        // 不读取待审草稿的内容。按最近归类结果补充同组已收件的证据。
        for (var assignment : history) {
            if (!type.equals(assignment.type()) || selected.contains(assignment.traceId())) continue;
            var trace = traces.find(assignment.traceId());
            if (trace==null || !"ORGANIZED".equals(trace.state())) continue;
            var sample = assembler.snapshot(trace);
            if (!sample.key().equals(assignment.snapshot()) || sample.omission()!=null) continue;
            var item = new Material(trace,assignment.legacyCandidates(),sample);
            int size = bytes(item);
            if (size<=budget) {
                result.add(item);
                budget-=size;
            }
        }
        if (result.stream().noneMatch(m -> m.sample().positive() && !m.sample().decisions().isEmpty())) return null;
        String cache = digest(List.of(batch,type,base==null ? 0 : base.version(),result.stream().map(m -> m.sample().key()).toList()));
        var spec = store.get("skill-extraction",cache,0,SkillSpec.class).orElseGet(() -> {
            var roots = new LinkedHashMap<String,Integer>();
            var input = IntStream.range(0,result.size()).mapToObj(i -> {
                var sample = result.get(i).sample();
                var data = sample.projection(i+1,true);
                if (sample.rootKey()!=null) data.put("rootGroup",roots.computeIfAbsent(sample.rootKey(),r -> roots.size()+1));
                return data;
            }).toList();
            var generated = model.extract(type,input,base==null ? "" : base.content());
            require(generated!=null,"未返回 Skill 规则");
            var samples = result.stream().map(Material::sample).toList();
            generated = generated.resolveCalls(samples);
            generated.validate(type,samples);
            skills.render(generated,samples);
            store.save("skill-extraction",cache,0,generated);
            return generated;
        });
        return new Plan(spec,base,result);
    }

    private int bytes(Material m) {
        return store.bytes(m.sample().projection(9999,true)).length+24;
    }

    private List<Material> collect(Map<String,List<String>> selected, boolean historical) {
        var result = new ArrayList<Material>();
        for (var entry : selected.entrySet()) {
            var trace = traces.find(entry.getKey());
            if (trace==null || "REVOKED".equals(trace.state())) {
                if (historical) throw new ResponseStatusException(HttpStatus.NOT_FOUND,"来源轨迹不可用 "+entry.getKey());
                continue;
            }
            var sample = assembler.snapshot(trace);
            if (!historical && "UNKNOWN".equals(sample.status())) {
                traces.state(trace,"WAITING");
                continue;
            }
            result.add(new Material(trace,entry.getValue(),sample));
        }
        return result;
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
