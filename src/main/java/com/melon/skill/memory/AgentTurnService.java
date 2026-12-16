package com.melon.skill.memory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.melon.skill.access.MemoryAccess;
import com.melon.skill.storage.SkillStore;
import com.melon.skill.support.Digests;
import com.melon.skill.statistics.StatisticsCollector;
import com.melon.skill.retrieval.QueryAnalyzer;
import com.melon.skill.retrieval.QueryUnderstanding;
import com.melon.skill.config.KnowledgeSettings;
import com.melon.skill.retrieval.EmbeddingProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import java.util.concurrent.Executor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;

import static com.melon.skill.memory.MemoryTaskContext.fields;
import static com.melon.skill.support.Checks.require;
import static com.melon.skill.support.Checks.traceIdentifier;

@Service
@ConditionalOnProperty(prefix = "skill-platform.memory", name = "enabled", havingValue = "true")
public final class AgentTurnService {
    static final String TURNS = "agent-turn";
    private static final String KEYS = "agent-turn-key";
    private static final Set<String> STATES = Set.of("COMPLETED", "FAILED", "CANCELLED", "AWAITING_APPROVAL");

    record Turn(String id, String owner, String channel, String context, String root, String intent,
                String agentType, String agentVersion, String requestHash, Instant opened, String decision,
                AgentSkills.Ref skill, String finishHash, String status, String adoption, Instant finished, boolean preview) {
        Turn match(String result, AgentSkills.Ref ref) {
            return new Turn(id, owner, channel, context, root, intent, agentType, agentVersion, requestHash, opened,
                    result, ref, finishHash, status, adoption, finished, preview);
        }
    }

    private final SkillStore store;
    private final MemoryTaskInbox tasks;
    private final MemoryTraceStore traces;
    private final MemoryDecisionSummaries decisions;
    private final SceneDelivery delivery;
    private final ObjectMapper json;
    private final EvidenceAssembler assembler;
    private final StatisticsCollector statistics;
    private final QueryAnalyzer analyzer;
    private final KnowledgeSettings knowledge;
    private final EmbeddingProvider embeddings;
    private final Executor remoteExecutor;
    private final Map<String,CompletableFuture<SceneDelivery.Session>> retrievalInFlight = new ConcurrentHashMap<>();

    AgentTurnService(SkillStore store, MemoryTaskInbox tasks, MemoryTraceStore traces,
                     MemoryDecisionSummaries decisions, SceneDelivery delivery, ObjectMapper json,
                     EvidenceAssembler assembler, StatisticsCollector statistics, QueryAnalyzer analyzer,
                     KnowledgeSettings knowledge, EmbeddingProvider embeddings,
                     @Qualifier("knowledgeRemoteExecutor") Executor remoteExecutor) {
        this.assembler = assembler;
        this.statistics = statistics;
        this.analyzer = analyzer;
        this.knowledge = knowledge;
        this.embeddings = embeddings;
        this.remoteExecutor = remoteExecutor;
        this.store = store;
        this.tasks = tasks;
        this.traces = traces;
        this.decisions = decisions;
        this.delivery=delivery;
        this.json = json;
    }

    public Object execute(String operation, String auth, String channel, JsonNode body) {
        require(body != null && body.isObject() && store.bytes(body).length <= 32768, "需要 32 KiB 以内的 JSON 对象");
        long started = System.nanoTime();
        String outcome = "SUCCESS";
        String requestId = body.path("requestKey").asText(body.path("turnId").asText(null));
        try {
            return switch (operation) {
                case "begin" -> begin(auth, channel, body, requestId);
                case "finish" -> store.transaction(() -> finish(auth, body));
                case "status" -> {
                    fields(body, Set.of("turnId", "requestKey"));
                    require(body.has("turnId") != body.has("requestKey"), "提供 turnId 或 requestKey 之一");
                    yield receipt(lookup(auth, body));
                }
                case "skill" -> store.transaction(()->{
                    fields(body,Set.of("turnId","targets"));
                    require(body.has("turnId"),"需要 turnId");
                    return delivery.read(lookup(auth,body),body);
                });
                default -> throw missing();
            };
        } catch (RuntimeException error) {
            outcome = "ERROR";
            throw error;
        } finally {
            String turnId = body.path("turnId").asText(null);
            if (!"MCP".equals(channel)) statistics.platform(requestId, turnId, channel, operation,
                    MemoryAccess.owner(auth), outcome, (System.nanoTime() - started) / 1_000_000);
        }
    }

    private static String id(JsonNode data, String name, String fallback) {
        if (!data.has(name)) return fallback;
        String value = data.get(name).textValue();
        traceIdentifier(value);
        ReportText.input(value, 120);
        return value;
    }

    private static String requestKey(String owner, String value) {
        traceIdentifier(value);
        return Digests.sha256((owner + "\n" + value).getBytes(StandardCharsets.UTF_8));
    }

    private String hash(JsonNode payload) {
        return Digests.sha256(store.bytes(canonical(payload)));
    }

    private Object canonical(JsonNode n) {
        if (n.isObject()) {
            Map<String,Object> result = new TreeMap<>();
            n.fields().forEachRemaining(e -> result.put(e.getKey(), canonical(e.getValue())));
            return result;
        }
        if (n.isArray()) {
            List<Object> result = new ArrayList<>();
            n.forEach(v -> result.add(canonical(v)));
            return result;
        }
        return n;
    }

    private Turn lookup(String auth, JsonNode data) {
        String owner = MemoryAccess.owner(auth);
        String key = data.has("turnId") ? id(data, "turnId", null) :
                store.get(KEYS, requestKey(owner, id(data, "requestKey", null)), 0, String.class).orElseThrow(AgentTurnService::missing);
        return store.get(TURNS, key, 0, Turn.class).filter(t -> t.owner().equals(owner)).orElseThrow(AgentTurnService::missing);
    }

    private ObjectNode begin(String auth, String channel, JsonNode body, String requestId) {
        fields(body, Set.of("requestKey","summary","intent","constraints","rootRequestId","agentType","agentVersion","taskProfile","delivery"));
        require("PREVIEW".equals(body.path("delivery").textValue()), "仅支持 PREVIEW 摘要模式");
        String summary = ReportText.input(body.path("summary").textValue(), 240);
        String owner = MemoryAccess.owner(auth);
        String key = requestKey(owner, id(body, "requestKey", UUID.randomUUID().toString()));
        String intent = id(body, "intent", "agent-task");
        var constraints = body.has("constraints") ? MemoryTaskContext.readConstraints(body.get("constraints")) :
                List.<MemoryTaskContext.Constraint>of();
        for (var constraint : constraints) {
            require(!"business".equals(constraint.id()),"business 是独立业务验收项，不能用作约束编号");
            ReportText.input(constraint.id(),120);
        }
        String digest = hash(body);
        Turn turn = store.transaction(() -> openTurn(auth,channel,body,summary,owner,key,intent,constraints,digest));

        if(turn.finished()!=null)return receipt(turn);
        SceneDelivery.Session preparedSession = null;
        if ("PENDING".equals(turn.decision())) preparedSession = prepared(turn,summary,requestId);
        final String turnKey = turn.id();
        final SceneDelivery.Session sessionToCommit = preparedSession;
        try {
            return store.transaction(() -> {
                Turn latest = store.get(TURNS,turnKey,0,Turn.class).orElseThrow(AgentTurnService::missing);
                if(latest.finished()!=null)return receipt(latest);
                ObjectNode overview=delivery.begin(latest,sessionToCommit);
                if("PENDING".equals(latest.decision())){
                    boolean empty=overview.get("items").isEmpty();
                    latest=latest.match(empty?"NO_MATCH":"MATCH",delivery.session(latest.id()).representative());
                    store.save(TURNS,latest.id(),0,latest,"OPEN");
                }
                return receipt(latest).setAll(overview);
            });
        } finally {
            retrievalInFlight.remove(turnKey);
        }
    }

    private Turn openTurn(String auth,String channel,JsonNode body,String summary,String owner,String key,String intent,
                         List<MemoryTaskContext.Constraint> constraints,String digest) {
        var previous = store.get(KEYS, key, 0, String.class);
        if (previous.isPresent()) {
            var saved = store.get(TURNS, previous.get(), 0, Turn.class).orElseThrow(AgentTurnService::missing);
            if (!saved.requestHash().equals(digest)) throw conflict();
            return saved;
        } else {
            String tid = "turn." + UUID.randomUUID();
            var task = new MemoryTaskContext(1, tid, intent, new MemoryTaskContext.Task(summary, null), constraints);
            String context = tasks.accept(auth, task).taskContextId();
            String root = id(body, "rootRequestId", tid);
            Turn opened = new Turn(tid, owner, channel, context, root, intent,
                    id(body, "agentType", "unknown"), id(body, "agentVersion", "unknown"), digest,
                    Instant.now(), "PENDING", null, null, null, null, null, true);
            var data = json.createObjectNode().put("taskContextId", context);
            if (body.has("taskProfile")) {
                var profile = body.get("taskProfile");
                fields(profile, Set.of("operation","deliverable","sourceKind"));
                profile.fieldNames().forEachRemaining(name -> id(profile, name, null));
                data.set("taskProfile", profile);
            }
            event(auth, opened, 1, MemoryTrace.Type.TASK_STARTED, data);
            store.save(KEYS, key, 0, tid);
            store.save(TURNS, tid, 0, opened, "OPEN");
            return opened;
        }
    }

    private SceneDelivery.Session prepared(Turn turn,String summary,String requestId) {
        CompletableFuture<SceneDelivery.Session> created=new CompletableFuture<>();
        CompletableFuture<SceneDelivery.Session> existing=retrievalInFlight.putIfAbsent(turn.id(),created);
        if(existing!=null)return existing.join();
        try {
            var persisted=store.get(SceneDelivery.CATEGORY,turn.id(),0,SceneDelivery.Session.class);
            if(persisted.isPresent()){created.complete(persisted.get());return persisted.get();}
            boolean firstAttempt=knowledge.isEnabled()&&delivery.candidateCount()>6&&store.transaction(()->{
                if(store.get("turn-query-attempt",turn.id(),0,Boolean.class).isPresent())return false;
                store.save("turn-query-attempt",turn.id(),0,Boolean.TRUE);return true;
            });
            QueryUnderstanding query=QueryUnderstanding.empty();float[] vector=null;
            if(firstAttempt){
                var queryFuture=CompletableFuture.supplyAsync(()->analyzer.analyze(summary,requestId,turn.id()),remoteExecutor);
                var vectorFuture=CompletableFuture.supplyAsync(()->embeddings.embed(List.of(summary),requestId,turn.id(),"online-retrieval"),remoteExecutor);
                query=queryFuture.join();var embedded=vectorFuture.join();if(!embedded.isEmpty())vector=embedded.getFirst();
            }
            SceneDelivery.Session value=delivery.prepare(turn.intent(),summary,query,vector,knowledge.isActive()&&firstAttempt,requestId,turn.id());
            created.complete(value);return value;
        }catch(RuntimeException error){created.completeExceptionally(error);retrievalInFlight.remove(turn.id(),created);throw error;}
    }

    static final String READS="turn-skill-read";
    record ReadCounts(int firstPages,int continuations) {}

    private ObjectNode finish(String auth, JsonNode body) {
        fields(body, Set.of("turnId","status","outcome","action","basis","decisions","adoptions","verification","calls"));
        Turn turn = lookup(auth, body);
        String digest = hash(body);
        if (turn.finished() != null) {
            if (!digest.equals(turn.finishHash())) throw conflict();
            return receipt(turn);
        }
        String status = id(body, "status", "");
        require(STATES.contains(status), "无效的运行状态");
        String outcome = ReportText.input(body.path("outcome").textValue(), 160);
        var session=delivery.finish(turn.id(),body);
        var usageValues=session.adoptions().values();
        String usage=session.representative()==null?"NOT_OFFERED":usageValues.contains("APPLIED")?"APPLIED":
                usageValues.contains("PARTIAL")?"PARTIAL":usageValues.contains("SKIPPED")?"SKIPPED":"UNKNOWN";
        int seq = 2;
        Set<String> calls = new HashSet<>();
        if (body.has("calls")) {
            var entries = body.get("calls");
            require(entries.isArray() && entries.size() <= 32, "最多附带 32 个工具观察");
            for (JsonNode call : entries) {
                fields(call, Set.of("toolCallId","capabilityId","capabilityVersion","successful","observation","respondsTo"));
                String ref = id(call, "toolCallId", null);
                require(ref != null && id(call, "capabilityId", null) != null && call.path("successful").isBoolean(),
                        "工具观察需要调用标识、能力和结果");
                if (call.has("capabilityVersion")) require(call.get("capabilityVersion").isIntegralNumber()
                        && call.get("capabilityVersion").canConvertToInt() && call.get("capabilityVersion").asInt() > 0, "能力版本无效");
                id(call, "observation", null);
                if (call.has("respondsTo")) require(calls.contains(id(call, "respondsTo", null)), "缺少被关联的前序调用");
                require(calls.add(ref), "工具调用标识重复");
                event(auth, turn, seq++, MemoryTrace.Type.TOOL_RESULT, call);
            }
        }
        var end = json.createObjectNode().put("status", status).put("outcome", outcome).put("adoption", usage);
        if (body.has("verification")) {
            var v = body.get("verification");
            fields(v, Set.of("validator","evidenceRef","checks"));
            require(id(v,"validator",null) != null && id(v,"evidenceRef",null) != null, "缺少检查器或引用");
            validateChecks(v.path("checks"));
            end.set("verification", v);
        }
        event(auth, turn, seq, MemoryTrace.Type.TASK_COMPLETED, end);
        require(!(body.has("decisions") && (body.has("action") || body.has("basis"))), "请勿重复提交决策");
        JsonNode items = body.get("decisions");
        if (body.has("action") || body.has("basis")) {
            items = json.createArrayNode().add(json.createObjectNode().put("action", body.path("action").textValue())
                    .put("basis", body.path("basis").textValue()));
        }
        if (items != null) {
            require(items.isArray() && !items.isEmpty() && items.size()<=6, "需要 1 至 6 条实际决策");
            for (var item : items) {
                ReportText.input(item.path("action").textValue(), 120);
                ReportText.input(item.path("basis").textValue(), 160);
            }
            var report = json.createObjectNode().put("schemaVersion",1).put("reportId",turn.id())
                    .put("taskContextId",turn.context()).put("traceId",turn.id()).put("outcome",outcome);
            report.set("decisions", items);
            decisions.accept(auth, report);
        }
        Turn saved = new Turn(turn.id(), turn.owner(), turn.channel(), turn.context(), turn.root(), turn.intent(),
                turn.agentType(), turn.agentVersion(), turn.requestHash(), turn.opened(), turn.decision(), session.representative(),
                digest, status, usage, Instant.now(), turn.preview());
        store.save(TURNS, saved.id(), 0, saved, "RECEIVED");
        require(!assembler.get(saved.id()).reasons().contains("INVALID_LINK"), "决策引用的工具调用不存在或不唯一");
        return receipt(saved);
    }

    static void validateChecks(JsonNode checks) {
        require(checks.isArray() && !checks.isEmpty() && checks.size() <= 32, "需要 1 至 32 个检查项");
        var ids = new HashSet<String>();
        for (var check : checks) {
            fields(check, Set.of("id","result"));
            require(id(check,"id",null) != null && ids.add(check.get("id").asText())
                    && Set.of("PASS","FAIL","UNKNOWN").contains(check.path("result").asText()), "检查项无效或重复");
        }
    }

    private void event(String auth, Turn turn, int seq, MemoryTrace.Type type, JsonNode data) {
        traces.accept(new MemoryTrace(turn.id()+"."+seq, turn.id(), turn.root(), "platform-turn", seq, type, turn.intent(), data),
                auth, turn.channel(), true);
    }

    private ObjectNode receipt(Turn t) {
        var result = json.createObjectNode().put("turnId",t.id()).put("taskContextId",t.context())
                .put("receipt",t.finished() == null ? "OPEN" : "RECEIVED").put("decision",t.decision());
        if (t.preview()) result.put("delivery","PREVIEW");

        if (t.finished() != null) {
            var sample = assembler.get(t.id());
            store.get(SceneDelivery.CATEGORY,t.id(),0,SceneDelivery.Session.class)
                    .ifPresent(state->result.set("adoptions",json.valueToTree(state.adoptions())));
            result.put("status",t.status()).put("adoption",t.adoption()).put("coverage",sample.completeness())
                    .put("verification",sample.verdict()).put("extractable",sample.omission()==null && sample.positive() && !sample.decisions().isEmpty());
            result.set("missingEvidence",json.valueToTree(sample.reasons()));
        }
        return result;
    }

    private static ResponseStatusException conflict() {
        return new ResponseStatusException(HttpStatus.CONFLICT,"同一请求键或轮次已有不同内容");
    }
    static ResponseStatusException missing() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND,"轮次或绑定的 Skill 不可用");
    }
}
