package com.melon.skill.memory;

import com.fasterxml.jackson.databind.JsonNode;
import com.melon.skill.access.AgentAccessFilter;
import com.melon.skill.storage.SkillStore;
import com.melon.skill.support.Digests;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.*;

import static com.melon.skill.support.Checks.require;

/** 收件修订是证据的边界。对外模型只传投影，不传宿主原始 data 或内部身份。 */
@Component
@ConditionalOnProperty(prefix = "skill-platform.memory", name = "enabled", havingValue = "true")
final class EvidenceAssembler {
    static final String POLICY = "evidence-2";
    static final String SNAPSHOTS = "trace-evidence";
    private static final String REVIEWS = "evidence-review";
    private static final int EVENT_BUDGET = 10_000;

    record Review(int revision, int version, String verdict, String evidenceRef, String reason,
                  JsonNode checks, String reviewer, Instant reviewedAt) {}
    record Decision(String action, String basis, String toolCallId) {}
    record Observation(String call, String capability, Integer version, Boolean successful,
                       String observation, String respondsTo, int sequence, int producer) {}
    record Sample(String key, String traceId, int revision, String rootKey, String channel, String agentType,
                  String agentVersion, String intent, String summary, List<MemoryTaskContext.Constraint> constraints,
                  Map<String,String> profile, String status, String outcome, List<Decision> decisions,
                  List<Observation> tools, int eventCount, int toolCount, int failures, int recovered,
                  boolean truncated, boolean compressed, String completeness, String verdict, List<String> reasons,
                  String usage, AgentSkills.Ref matched, Review review, String policy) {
        boolean positive() { return verdict.equals("VERIFIED") || verdict.equals("UNVERIFIED"); }
        String omission() {
            if (summary.isBlank() || summary.equals("处理本轮 Agent 任务。")) return "MISSING_TASK";
            if (verdict.equals("INCOMPLETE") || verdict.equals("REVIEW")) return verdict;
            if (reasons.contains("EVIDENCE_TOO_LARGE")) return "EVIDENCE_TOO_LARGE";
            if (decisions.isEmpty() && (positive() || failures == 0 && outcome.isBlank())) return "MISSING_DECISION";
            if (outcome.isBlank() && positive()) return "MISSING_OUTCOME";
            return null;
        }

        Map<String,String> localCalls() {
            var names = new LinkedHashMap<String,String>();
            for (var tool : tools) {
                if (tool.call()!=null) names.putIfAbsent(tool.call(),"call-"+(names.size()+1));
            }
            return names;
        }

        Map<String,Object> projection(int index, boolean detailed) {
            Map<String,Object> data = new LinkedHashMap<>();
            data.put("index",index);
            data.put("summary",summary);
            data.put("intent",intent);
            data.put("profile",profile);
            data.put("constraints",constraints.stream().map(c -> c.level()+"."+c.code()).toList());
            data.put("status",status);
            data.put("outcome",outcome);
            data.put("verdict",verdict);
            data.put("usage",usage == null ? "UNKNOWN" : usage);
            if (detailed) {
                var names = localCalls();
                data.put("decisions",decisions.stream().map(d ->
                        new Decision(d.action(),d.basis(),names.get(d.toolCallId()))).toList());
                data.put("tools",tools.stream().map(t -> new Observation(names.get(t.call()),t.capability(),
                        t.version(),t.successful(),t.observation(),names.get(t.respondsTo()),t.sequence(),t.producer())).toList());
                data.put("recovered",recovered);
                data.put("truncated",truncated || compressed);
                data.put("failures",failures);
                data.put("reasons",reasons);
            }
            return data;
        }
    }

    private final AgentAccessFilter access;
    private final MemoryTaskInbox tasks;
    private final MemoryTraceStore traces;
    private final MemoryDecisionSummaries summaries;
    private final SkillStore store;

    EvidenceAssembler(MemoryTaskInbox tasks, MemoryTraceStore traces, MemoryDecisionSummaries summaries, SkillStore store,
                      AgentAccessFilter access) {
        this.access = access;
        this.tasks = tasks;
        this.traces = traces;
        this.summaries = summaries;
        this.store = store;
    }

    private MemoryTraceStore.Trace trace(String id) {
        var trace = traces.find(id);
        if (trace == null || "REVOKED".equals(trace.state())) throw new ResponseStatusException(HttpStatus.NOT_FOUND,"来源不可用");
        return trace;
    }

    Sample get(String id) {
        return store.transaction(() -> snapshot(trace(id)));
    }

    Sample review(String id, JsonNode body) {
        MemoryTaskContext.fields(body, Set.of("revision","reviewVersion","verdict","evidenceRef","reason","checks","reviewer"));
        return store.transaction(() -> {
            var t = trace(id);
            Sample current = snapshot(t);
            int previous = current.review() == null ? 0 : current.review().version();
            if (!body.path("revision").isIntegralNumber() || body.path("revision").asLong() != t.revision()
                    || (body.has("reviewVersion") && !body.path("reviewVersion").isIntegralNumber())
                    || body.path("reviewVersion").asLong(0) != previous)
                throw new ResponseStatusException(HttpStatus.CONFLICT,"来源或复核版本已改变，请刷新");
            String verdict = body.path("verdict").asText();
            require(Set.of("VERIFIED","FAILED","REVIEW").contains(verdict), "无效的复核结论");
            var checks = body.path("checks");
            if ("VERIFIED".equals(verdict)) {
                require("COMPLETED".equals(current.status()) && !current.reasons().contains("INVALID_LINK")
                        && !current.reasons().contains("AMBIGUOUS_EVENTS"), "未完成或证据引用不可靠");
                AgentTurnService.validateChecks(checks);
                Set<String> passed = new HashSet<>();
                checks.forEach(c -> {
                    require("PASS".equals(c.path("result").asText()), "存在未通过的检查");
                    passed.add(c.path("id").asText());
                });
                require(passed.contains("business"), "需要业务验收项 business");
                for (var c : current.constraints()) {
                    if (c.level() == MemoryTaskContext.Level.REQUIRED)
                        require(passed.contains("business".equals(c.id()) ? "constraint.business" : c.id()),"未覆盖全部硬性约束");
                }
            } else if (body.has("checks")) AgentTurnService.validateChecks(checks);
            var review = new Review(t.revision(), previous+1, verdict,
                    ReportText.input(body.path("evidenceRef").textValue(),120), ReportText.input(body.path("reason").textValue(),240),
                    body.get("checks"), ReportText.input(body.path("reviewer").textValue(),64), Instant.now());
            store.save(REVIEWS, id+"."+t.revision(), review.version(), review);
            store.save(REVIEWS, id, 0, review);
            traces.requeue(t);
            return snapshot(t);
        });
    }

    Sample snapshot(MemoryTraceStore.Trace t) {
        return snapshot(t,true);
    }

    Sample inspect(MemoryTraceStore.Trace t) {
        return snapshot(t,false);
    }

    private Sample snapshot(MemoryTraceStore.Trace t, boolean persist) {
        var review = store.get(REVIEWS,t.id(),0,Review.class).filter(v -> v.revision()==t.revision()).orElse(null);
        String key = Digests.sha256(store.bytes(List.of(POLICY,t.id(),t.revision(),review == null ? 0 : review.version())));
        return store.get(SNAPSHOTS,key,0,Sample.class).orElseGet(() -> {
            var sample = assemble(t, key, review);
            if (persist) store.save(SNAPSHOTS,key,0,sample);
            return sample;
        });
    }

    private Sample assemble(MemoryTraceStore.Trace t, String key, Review review) {
        var events = traces.events(t.id()).stream().map(MemoryTraceStore.Entry::event).toList();
        var starts = events.stream().filter(e -> e.type()==MemoryTrace.Type.TASK_STARTED).toList();
        var ends = events.stream().filter(e -> e.type()==MemoryTrace.Type.TASK_COMPLETED).toList();
        var reasons = new LinkedHashSet<String>();
        if (starts.size()>1 || ends.size()>1) reasons.add("AMBIGUOUS_EVENTS");
        var empty = com.fasterxml.jackson.databind.node.MissingNode.getInstance();
        JsonNode start = starts.isEmpty() ? empty : starts.getFirst().data();
        JsonNode end = ends.isEmpty() ? empty : ends.getFirst().data();
        String status = end.path("status").asText("UNKNOWN");
        String context = start.path("taskContextId").textValue();
        String owner = traces.owner(t.id());
        var reports = summaries.forTrace(context,t.id()).stream().filter(r -> owner == null
                || tasks.find(r.taskContextId()).filter(task -> owner.equals(task.owner())).isPresent()).toList();
        if (context == null && !reports.isEmpty()) {
            context = reports.getFirst().taskContextId();
            if (reports.stream().map(MemoryDecisionSummaries.Summary::taskContextId).distinct().count()>1)
                reasons.add("AMBIGUOUS_EVENTS");
        }
        var task = context == null ? null : tasks.find(context).orElse(null);
        String title = task == null ? "" : ReportText.clean(task.context().task().summary());
        var constraints = task == null ? List.<MemoryTaskContext.Constraint>of() : task.context().constraints();
        var profile = new TreeMap<String,String>();
        for (String name : List.of("operation","deliverable","sourceKind")) {
            String value = identifier(start.path("taskProfile").path(name));
            if (value != null) profile.put(name,value);
        }
        String outcome = ReportText.clean(end.path("outcome").textValue());
        var decisions = new LinkedHashSet<Decision>();
        for (var report : reports) {
            if (outcome.isBlank()) outcome = ReportText.clean(report.outcome());
            for (var d : report.decisions()) {
                var action = ReportText.clean(d.action());
                String basis = ReportText.clean(d.basis());
                if (ReportText.placeholder(action) || basis.isBlank()) {
                    reasons.add("PLACEHOLDER");
                    continue;
                }
                decisions.add(new Decision(action, basis, d.toolCallId()));
            }
        }
        // 从单句简报只抽取明确写出的条件与动作，无法分段时保留结果而不猜测过程。
        if (decisions.isEmpty()) {
            var parts = outcome.split("[，,。]",3);
            if (parts.length==3 && parts[0].matches("^(因|当|发现|遇到|由于|文本|原表).+")
                    && parts[1].matches("^(改用|改为|重新|回看|核对|切换|读取|检查|使用|通过).+") && !parts[2].isBlank()) {
                decisions.add(new Decision(parts[1],parts[0],null));
                reasons.add("EXTRACTED_FROM_OUTCOME");
            }
        }
        if (decisions.isEmpty()) reasons.add("MISSING_DECISION");
        var all = new ArrayList<Observation>();
        var producers = new LinkedHashMap<String,Integer>();
        var calls = new HashMap<String,Observation>();
        var ambiguous = new HashSet<String>();
        for (var e : events) {
            if (e.type()!=MemoryTrace.Type.TOOL_RESULT) continue;
            JsonNode data = e.data();
            String call = identifier(data.path("toolCallId"));
            var tool = new Observation(call,identifier(data.path("capabilityId")),
                    data.path("capabilityVersion").canConvertToInt() ? data.get("capabilityVersion").intValue() : null,
                    data.path("successful").isBoolean() ? data.get("successful").booleanValue() : null,
                    identifier(data.path("observation")), identifier(data.path("respondsTo")),
                    e.sequence(),producers.computeIfAbsent(e.producerId(), p -> producers.size()+1));
            if (call != null && calls.put(call,tool) != null) ambiguous.add(call);
            all.add(tool);
        }
        var important = new LinkedHashSet<Observation>();
        for (var d : decisions) {
            if (d.toolCallId()==null) continue;
            if (!calls.containsKey(d.toolCallId()) || ambiguous.contains(d.toolCallId())) reasons.add("INVALID_LINK");
            else important.add(calls.get(d.toolCallId()));
        }
        int failures = 0, recovered = 0;
        for (var tool : all) {
            if (Boolean.FALSE.equals(tool.successful())) failures++;
            if (tool.respondsTo()!=null) {
                var prior = calls.get(tool.respondsTo());
                if (prior == null || ambiguous.contains(tool.respondsTo()) || prior == tool
                        || prior.producer()==tool.producer() && prior.sequence()>=tool.sequence()) {
                    reasons.add("INVALID_LINK");
                    continue;
                }
                important.add(prior);
                important.add(tool);
                if (Boolean.FALSE.equals(prior.successful()) && Boolean.TRUE.equals(tool.successful())) recovered++;
            }
        }
        if (all.isEmpty()) reasons.add("NO_TOOL_EVENTS");
        if (end.path("truncated").asBoolean()) reasons.add("CLIENT_TRUNCATED");
        if (store.bytes(important).length > EVENT_BUDGET || store.bytes(decisions).length > EVENT_BUDGET)
            reasons.add("EVIDENCE_TOO_LARGE");
        var selected = new LinkedHashSet<>(important);
        all.stream().filter(v -> Boolean.FALSE.equals(v.successful())).forEach(selected::add);
        selected.addAll(all);
        var compact = new ArrayList<Observation>();
        int remaining = EVENT_BUDGET - 2;
        for (var tool : selected) {
            remaining -= store.bytes(tool).length + 1;
            if (remaining < 0) break;
            compact.add(tool);
        }
        compact.sort(Comparator.comparingInt(Observation::producer).thenComparingInt(Observation::sequence));
        boolean compressed = compact.size()<all.size() || events.size()>compact.size()+2
                && store.bytes(events).length>EVENT_BUDGET;
        if (compressed) reasons.add("COMPRESSED");
        if (end.has("verification") || end.has("validated")) reasons.add("HOST_CLAIM");
        if (end.path("verification").path("checks").isArray()) {
            for (var check : end.path("verification").path("checks"))
                if ("FAIL".equals(check.path("result").asText())) reasons.add("HOST_CHECK_FAILED");
        }
        if (review == null) reasons.add("NO_INDEPENDENT_CHECK");
        String verdict = VerificationPolicy.verdict(status, reasons, review);
        var turn = store.get(AgentTurnService.TURNS,t.id(),0,AgentTurnService.Turn.class).orElse(null);
        String root = null;
        if (task != null && task.owner().equals(owner) && access.authorizedOwner(owner) && !t.root().equals(t.id()))
            root = Digests.sha256(store.bytes(List.of(task.owner(),t.root())));
        if (root == null) reasons.add("UNKNOWN_INDEPENDENCE");
        return new Sample(key,t.id(),t.revision(),root,traces.channel(t.id()),turn == null ? "unknown" : turn.agentType(),
                turn == null ? "unknown" : turn.agentVersion(),ReportText.clean(t.intent()),title,constraints,profile,status,
                outcome,List.copyOf(decisions),compact,events.size(),all.size(),failures,recovered,end.path("truncated").asBoolean(),
                compressed,decisions.isEmpty() ? "RESULT_ONLY" : all.isEmpty() ? "SUMMARY" : "TRACE",verdict,List.copyOf(reasons),
                turn == null ? null : turn.adoption(),turn == null ? null : turn.skill(),review,POLICY);
    }

    private static String identifier(JsonNode value) {
        String s = value.textValue();
        return s != null && s.matches("[a-zA-Z0-9][a-zA-Z0-9._:-]{0,119}") && s.equals(ReportText.clean(s)) ? s : null;
    }
}

final class VerificationPolicy {
    private VerificationPolicy() {}
    static String verdict(String status, Set<String> reasons, EvidenceAssembler.Review review) {
        if (!Set.of("COMPLETED","FAILED").contains(status)) return "INCOMPLETE";
        if (reasons.contains("AMBIGUOUS_EVENTS") || reasons.contains("INVALID_LINK")) return "REVIEW";
        if (review != null) return review.verdict();
        if ("FAILED".equals(status)) return "FAILED";
        return reasons.contains("HOST_CHECK_FAILED") ? "REVIEW" : "UNVERIFIED";
    }
}
