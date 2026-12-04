package com.melon.skill.memory;

import com.melon.skill.workflow.SkillModels;

import java.util.List;
import java.util.Map;
import java.util.Set;

final class MemoryRecords {
    private MemoryRecords() {}

    record CapabilityRef(String id, int version) {}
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
                  List<Step> steps, List<String> skillRunIds, String inputDigest, MemoryTaskEvidence taskEvidence) {
        Sample {
            skillRunIds = skillRunIds == null ? List.of() : List.copyOf(skillRunIds);
        }
    }
    record Rule(String condition, String action, List<String> evidence) {}
    record Draft(Boolean safe, String summary, List<Rule> rules, String validation, String fallback) {}
    record Candidate(String id, String group, String intent, SkillModels.Ref skill, Set<CapabilityRef> capabilities,
                     List<Sample> evidence, Draft draft) {
        Set<MemoryTaskContext.Code> requiredConstraints() {
            MemoryTaskEvidence task = evidence.getFirst().taskEvidence();
            return task == null ? Set.of() : task.required();
        }
    }
}
