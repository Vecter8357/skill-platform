package com.melon.skill.memory;

import com.melon.skill.workflow.SkillModels;

import java.util.List;
import java.util.Map;
import java.util.Set;
/**
 * Memory 领域记录类型集合，集中定义候选经验、样本、规则和能力引用的数据结构。
 */

public final class MemoryRecords {
    private MemoryRecords() {}

    public record CapabilityRef(String id, int version) {}
    record Step(String label, int round, String tool, int version, boolean successful,
                Map<String, String> inputs, Map<String, String> outputs, Map<String, String> bindings,
                String toolCallId, String invocationId, String skillRunId, String nodePath) {
        Step labelled(String name) {
            return new Step(name, round, tool, version, successful, inputs, outputs, bindings,
                    toolCallId, invocationId, skillRunId, nodePath);
        }

        Map<String, Object> modelData() {
            return Map.of("label", label, "round", round, "tool", tool, "version", version,
                    "successful", successful, "inputs", inputs, "outputs", outputs, "bindings", bindings);
        }
    }
    record Sample(String group, String root, String traceId, int traceRevision, String intent, SkillModels.Ref skill,
                  List<Step> steps, List<String> skillRunIds, String inputDigest, MemoryTaskEvidence taskEvidence,
                  String sourceModel) {
        Sample {
            skillRunIds = skillRunIds == null ? List.of() : List.copyOf(skillRunIds);
        }
    }
    record Rule(String condition, String action, List<String> evidence) {}
    record Draft(Boolean safe, String summary, List<Rule> rules, String validation, String fallback) {}
    // A revision points to one complete observed path. Its public text is rendered by the platform.
    record Revision(String parentId, String model, String policy, String memoryText, String memoryDigest) {}
    record Candidate(String id, String group, String intent, SkillModels.Ref skill, Set<CapabilityRef> capabilities,
                     List<Sample> evidence, Draft draft, Revision revision) {
        Set<MemoryTaskContext.Code> requiredConstraints() {
            MemoryTaskEvidence task = evidence.getFirst().taskEvidence();
            return task == null ? Set.of() : task.required();
        }
    }
}
