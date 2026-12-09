package com.melon.skill.workflow;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.melon.skill.support.Checks.traceIdentifier;
/**
 * Skill 领域模型集合，定义工作流、能力、匹配、执行和审批过程的数据结构。
 */

public final class SkillModels {
    private SkillModels() {}

    public enum Effect { READ_ONLY, WRITE, DELETE, EXTERNAL }
    public enum Kind { CAPABILITY, SKILL }
    public enum Status { DRAFT, CANDIDATE, ACTIVE, DISABLED }
    public enum RunStatus { QUEUED, RUNNING, AWAITING_APPROVAL, COMPLETED, FAILED }

    public record Node(String id, Kind kind, String target, int version, Effect effect, List<String> after,
                Map<String, String> bindings, String when) {}
    record Workflow(List<Node> nodes, Map<String, String> output) {}
    public record Definition(String id, int version, String intent, JsonNode inputSchema,
                      JsonNode outputSchema, Workflow workflow) {}
    public record Ref(String id, int version) {}
    public record Capability(String id, int version, Effect effect, boolean enabled,
                      JsonNode inputSchema, JsonNode outputSchema) {}
    record Invocation(String idempotencyKey, int version, Effect effect, JsonNode input, boolean approved) {}

    record CompletionEvent(String eventId, String rootRequestId, String origin, String status,
                           String finishReason, boolean outputValidated, String intent,
                           Set<String> allowedCapabilities, JsonNode inputSchema, JsonNode outputSchema,
                           Workflow workflow, List<Receipt> receipts) {}
    record Receipt(String nodeId, boolean successful) {}
    record EventEntry(String state, CompletionEvent event, String fingerprint, String detail) {}
    public record SkillView(Definition definition, Status status, boolean executable, boolean readOnly, boolean autoEnabled,
                     int automaticFailures, String blockedReason) {}
    public record Version(Definition definition, Status status, boolean autoEnabled, int automaticFailures) {}
    public record Match(String id, int version, double score, String decision, String intent) {}
    /** 平台在接单时固定的外部任务关联字段。 */
    public record TraceBinding(String traceId, String rootRequestId, String invocationId) {
        void validate() {
            traceIdentifier(traceId);
            traceIdentifier(rootRequestId);
            traceIdentifier(invocationId);
        }
    }
    public record ExecutionRequest(String id, int version, String requestId, String intent, JsonNode input,
                            boolean automatic, TraceBinding trace) {
        public ExecutionRequest(String id, int version, String requestId, String intent, JsonNode input, boolean automatic) {
            this(id, version, requestId, intent, input, automatic, null);
        }
    }
    public record Approval(String node, String capability, Effect effect, String digest, JsonNode input, java.time.Instant expiresAt) {}

    /** 内部持久化记录。HTTP 接口通过 RunView 暴露运行结果。 */
    public static final class Run {
        public String id;
        public Ref skill;
        public String requestId;
        public String requestDigest;
        public String owner;
        public TraceBinding traceBinding;
        public boolean automatic;
        public boolean hasDispatched;
        public String intent;
        public RunStatus status;
        public JsonNode input;
        public JsonNode output;
        public String failure;
        public Approval approval;
        public String approvedDigest;
        public java.time.Instant approvedUntil;
        public Map<String, JsonNode> checkpoints = new LinkedHashMap<>();
    }

    public record RunView(String id, Ref skill, boolean automatic, RunStatus status, JsonNode output,
                   String failure, Approval approval) {
        public static RunView of(Run run) {
            return new RunView(run.id, run.skill, run.automatic, run.status, run.output,
                    run.failure, run.approval);
        }
    }
}
