package com.melon.skill.memory;

import com.fasterxml.jackson.databind.JsonNode;
import com.melon.skill.access.MemoryAccess;
import com.melon.skill.storage.SkillStore;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;


/** 管理员可查看冻结证据、复核业务结果并统计覆盖率。不会调用模型。 */
@RestController
@RequestMapping("/v1")
@ConditionalOnProperty(prefix = "skill-platform.memory", name = "enabled", havingValue = "true")
final class StageOneController {
    private final MemoryAccess access;
    private final EvidenceAssembler evidence;
    private final AgentSkills skills;
    private final SkillStore store;
    private final MemoryTraceStore traces;
    private final JdbcTemplate jdbc;

    StageOneController(MemoryAccess access, EvidenceAssembler evidence, AgentSkills skills,
                       SkillStore store, MemoryTraceStore traces, JdbcTemplate jdbc) {
        this.access=access;
        this.evidence=evidence;
        this.skills=skills;
        this.store=store;
        this.traces=traces;
        this.jdbc=jdbc;
    }

    @GetMapping("/memory-admin/traces/{id}/evidence")
    EvidenceAssembler.Sample evidence(@PathVariable String id,
           @RequestHeader(name="Authorization", required=false) String auth) {
        access.requireAdmin(auth);
        return evidence.get(id);
    }

    @PostMapping("/memory-admin/traces/{id}/reviews")
    EvidenceAssembler.Sample review(@PathVariable String id, @RequestBody JsonNode body,
           @RequestHeader(name="Authorization", required=false) String auth) {
        access.requireAdmin(auth);
        return evidence.review(id,body);
    }

    @GetMapping("/skill-admin/versions/{id}/{version}/review")
    AgentSkills.Details details(@PathVariable String id, @PathVariable int version,
           @RequestHeader(name="Authorization", required=false) String auth) {
        access.requireAdmin(auth);
        return skills.details(id,version);
    }

    @PostMapping("/skill-admin/versions/{id}/{version}/reject")
    AgentSkills.Approval reject(@PathVariable String id, @PathVariable int version, @RequestBody JsonNode body,
           @RequestHeader(name="Authorization", required=false) String auth) {
        access.requireAdmin(auth);
        return skills.reject(id,version,body.path("reason").textValue(),body.path("reviewKey").textValue());
    }

    private static <T> Map<String,Long> count(List<T> values, Function<T,String> field) {
        return values.stream().collect(Collectors.groupingBy(v -> Objects.toString(field.apply(v),"UNKNOWN"),
                TreeMap::new,Collectors.counting()));
    }

    private static Map<String,Object> coverage(List<EvidenceAssembler.Sample> samples) {
        var closed = samples.stream().filter(s -> !"UNKNOWN".equals(s.status())).toList();
        var roots = samples.stream().map(EvidenceAssembler.Sample::rootKey).filter(Objects::nonNull).toList();
        var result = new LinkedHashMap<String,Object>();
        result.put("registered",samples.size());
        result.put("closed",closed.size());
        result.put("decisions",closed.stream().filter(s -> !s.decisions().isEmpty()).count());
        result.put("extractable",closed.stream().filter(s -> s.omission()==null && s.positive() && !s.decisions().isEmpty()).count());
        result.put("reviewed",closed.stream().filter(s -> s.review()!=null).count());
        result.put("verified",closed.stream().filter(s -> "VERIFIED".equals(s.verdict())).count());
        result.put("knownRoots",roots.stream().distinct().count());
        result.put("repeated",roots.size()-roots.stream().distinct().count());
        result.put("unknownRoots",samples.size()-roots.size());
        result.put("matched",closed.stream().filter(s -> s.matched()!=null).count());
        result.put("adoption",count(closed.stream().filter(s -> s.matched()!=null).toList(),EvidenceAssembler.Sample::usage));
        return result;
    }

    @GetMapping("/skill-admin/overview")
    Map<String,Object> overview(@RequestHeader(name="Authorization", required=false) String auth) {
        access.requireAdmin(auth);
        List<EvidenceAssembler.Sample> samples = new ArrayList<>();
        for (int offset=0; ;offset+=100) {
            var page = traces.recent(offset,100);
            page.stream().filter(t -> !"REVOKED".equals(t.state())).forEach(t -> samples.add(evidence.inspect(t)));
            if (page.size()<100) break;
        }
        var versions = skills.versions();
        var reviews = store.list(AgentSkills.REVIEWS,SkillSpec.Review.class);
        var approvals = store.list(AgentSkills.DECISIONS,AgentSkills.Approval.class);
        var calls = store.list("model-usage",MemoryModel.Usage.class);
        var groups = samples.stream().collect(Collectors.groupingBy(s -> s.agentType()+" / "+s.agentVersion()+" / "+s.channel(),
                TreeMap::new,Collectors.toList()));
        var stats = new LinkedHashMap<String,Object>();
        stats.put("coverage",coverage(samples));
        stats.put("reportedRootIds", jdbc.queryForObject(
                "SELECT COUNT(DISTINCT root_id) FROM memory_trace_inbox WHERE state<>'REVOKED'",Long.class));
        stats.put("omissions",count(samples.stream().filter(s -> s.omission()!=null).toList(),EvidenceAssembler.Sample::omission));
        record Observation(String id,String usage,boolean verified) {}
        var observations = new ArrayList<Observation>();
        for (var sample:samples) {
            if ("UNKNOWN".equals(sample.status())) continue;
            boolean verified="VERIFIED".equals(sample.verdict());
            var state=store.get(SceneDelivery.CATEGORY,sample.traceId(),0,SceneDelivery.Session.class).orElse(null);
            if(state==null) {
                if(sample.matched()!=null)observations.add(new Observation(sample.matched().id()+" v"+sample.matched().version(),sample.usage(),verified));
            } else {
                var seen=new HashSet<String>();
                for(var n:state.refs().values())if(n.kind().equals("SKILL") && seen.add(n.id()))
                    observations.add(new Observation(n.id()+" v"+n.version(),state.adoptions().getOrDefault(n.id(),"UNKNOWN"),verified));
            }
        }
        var usage=new TreeMap<String,Object>();
        observations.stream().collect(Collectors.groupingBy(Observation::id)).forEach((id,rows)->usage.put(id,
                Map.of("closed",rows.size(),"adoption",count(rows,Observation::usage),"verified",rows.stream().filter(Observation::verified).count())));
        stats.put("skillUsage",usage);
        var byHost = new TreeMap<String,Object>();
        groups.forEach((host,group) -> byHost.put(host,coverage(group)));
        stats.put("byHost",byHost);
        var delivery=new TreeMap<String,long[]>();
        for(var turn:store.list(AgentTurnService.TURNS,AgentTurnService.Turn.class)) {
            if(!turn.preview())continue;
            var state=store.get(SceneDelivery.CATEGORY,turn.id(),0,SceneDelivery.Session.class).orElse(null);
            if(state==null&&turn.skill()==null)continue;
            var row=delivery.computeIfAbsent(turn.agentType()+" / "+turn.agentVersion()+" / "+turn.channel(),k->new long[6]);
            if(state!=null){
                row[0]+=state.refs().values().stream().filter(n->n.kind().equals("SKILL")).map(SceneDelivery.Node::id).distinct().count();
                row[1]+=state.first().size();
                row[2]+=state.pages().size();
                row[3]+=state.first().stream().filter(id->"SKIPPED".equals(state.adoptions().get(id))).count();
                row[4]+=state.refs().values().stream().filter(n->n.kind().equals("GROUP")).map(SceneDelivery.Node::id).distinct().count();
                row[5]+=state.expanded().size();
            }else{
                row[0]++;
                var counts=store.get(AgentTurnService.READS,turn.id(),0,AgentTurnService.ReadCounts.class).orElse(null);
                if(counts!=null) {
                    row[1]+=counts.firstPages();
                    row[2]+=counts.continuations();
                    if("SKIPPED".equals(turn.adoption()))row[3]++;
                }
            }
        }
        var preview=new TreeMap<String,Object>();
        delivery.forEach((host,v)->preview.put(host,Map.of("offered",v[0],"firstPages",v[1],"continuations",v[2],
                "readThenSkipped",v[3],"groups",v[4],"expanded",v[5])));
        stats.put("preview",preview);
        stats.put("completeness",count(samples,EvidenceAssembler.Sample::completeness));
        stats.put("verdicts",count(samples,EvidenceAssembler.Sample::verdict));
        stats.put("status",count(samples,EvidenceAssembler.Sample::status));
        stats.put("versions",count(versions,v -> v.status().name()));
        stats.put("byType",count(versions,v -> v.skill().taskType()));
        stats.put("singleSource",reviews.stream().filter(r -> r.snapshots().size()==1).count());
        stats.put("structured",reviews.size());
        stats.put("withConflicts",reviews.stream().filter(r -> !r.conflicts().isEmpty()).count());
        stats.put("approval",count(approvals,AgentSkills.Approval::result));
        stats.put("rejections",approvals.stream().filter(a -> a.result().equals("REJECTED")).limit(20).toList());
        stats.put("unassigned",store.page("agent-skill-batch",0,20,MemoryBatchProcessor.BatchResult.class)
                .stream().flatMap(b -> b.unassigned().stream()).limit(100).toList());
        stats.put("model",Map.of("calls",calls.size(),"errors",calls.stream().filter(u -> !u.successful()).count(),
                "versions",count(calls,u -> u.model()+" / "+u.prompt()),
                "avgMillis",calls.stream().mapToLong(MemoryModel.Usage::durationMillis).average().orElse(0),
                "tokenReports",calls.stream().filter(u -> u.tokens()!=null).count(),
                "tokens",calls.stream().map(MemoryModel.Usage::tokens).filter(Objects::nonNull).mapToLong(Long::longValue).sum()));
        stats.put("daily",jdbc.queryForList("""
                SELECT CAST(created_at AS DATE) AS day_key,
                    SUM(CASE WHEN revision=1 THEN 1 ELSE 0 END) AS new_count,
                    SUM(CASE WHEN revision>1 THEN 1 ELSE 0 END) AS update_count
                FROM skill_documents WHERE category='agent-skill'
                GROUP BY CAST(created_at AS DATE) ORDER BY day_key DESC LIMIT 30
                """));
        stats.put("eventBytes",jdbc.queryForObject("SELECT COALESCE(SUM(OCTET_LENGTH(payload)),0) FROM memory_trace_event",Long.class));
        return stats;
    }

    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    Map<String,String> invalid(IllegalArgumentException error) {
        return Map.of("error",Objects.toString(error.getMessage(),"无效请求"));
    }
}
