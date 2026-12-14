package com.melon.skill.memory;

import com.melon.skill.storage.SkillStore;
import java.nio.charset.StandardCharsets;
import java.util.*;

import static com.melon.skill.support.Checks.require;

/** 归纳模型只能引用批内来源，可信程度、业务根数和真实轨迹由服务端解析。 */
record SkillSpec(String taskType, String title, String description, String operation, String deliverable,
                 String appliesWhen, List<String> excludeWhen, List<String> requiredInputs,
                 List<String> requiredCapabilities, List<Rule> rules, List<String> acceptance,
                 String output, List<String> conflicts) {
    record Rule(String id, String when, String action, String check, String fallback, List<Reference> evidence) {}
    record Reference(int source, List<Integer> decisions, List<String> calls) {}
    record Support(String ruleId, String level, int roots, int unknownRoots, int verifiedRoots, int counterexamples) {}
    record Review(SkillSpec spec, List<String> snapshots, List<Support> support, List<String> conflicts,
                  List<String> changes, String modelVersion, String promptVersion, int baseline, String createdAt) {}

    // 模型只接触来源内部编号。审核视图引用可回查的真实调用。
    SkillSpec resolveCalls(List<EvidenceAssembler.Sample> samples) {
        require(rules!=null,"缺少规则");
        var resolved = new ArrayList<Rule>();
        for (var rule : rules) {
            require(rule!=null && rule.evidence()!=null,"缺少规则证据");
            var evidence = new ArrayList<Reference>();
            for (var ref : rule.evidence()) {
                require(ref!=null && ref.source()>0 && ref.source()<=samples.size() && ref.calls()!=null,"无效的来源或调用");
                var names = new HashMap<String,String>();
                samples.get(ref.source()-1).localCalls().forEach((real,alias) -> names.put(alias,real));
                require(ref.calls().stream().allMatch(names::containsKey),"调用编号不属于该来源");
                evidence.add(new Reference(ref.source(),ref.decisions(),ref.calls().stream().map(names::get).toList()));
            }
            resolved.add(new Rule(rule.id(),rule.when(),rule.action(),rule.check(),rule.fallback(),evidence));
        }
        return new SkillSpec(taskType,title,description,operation,deliverable,appliesWhen,excludeWhen,
                requiredInputs,requiredCapabilities,resolved,acceptance,output,conflicts);
    }

    List<Support> validate(String type, List<EvidenceAssembler.Sample> samples) {
        require(AgentSkills.validType(taskType) && taskType.equals(type), "归纳任务类型不一致");
        for (var text : new String[]{title,description,operation,deliverable,appliesWhen,output}) checkText(text);
        checkList(excludeWhen,false);
        checkList(requiredInputs,true);
        checkList(requiredCapabilities,false);
        checkList(acceptance,true);
        checkList(conflicts,false);
        require(rules!=null && !rules.isEmpty() && rules.size()<=24, "需要 1 到 24 条规则");
        Set<String> ids = new HashSet<>();
        List<Support> result = new ArrayList<>();
        for (Rule rule : rules) {
            require(rule!=null && AgentSkills.validType(rule.id()) && ids.add(rule.id()), "规则标识无效或重复");
            for (var text : new String[]{rule.when(),rule.action(),rule.check(),rule.fallback()}) checkText(text);
            require(rule.evidence()!=null && !rule.evidence().isEmpty(), "规则缺少证据");
            Set<Integer> sources = new HashSet<>();
            Set<String> roots = new HashSet<>(), verified = new HashSet<>();
            int unknown=0, negatives=0;
            boolean hasVerified = false;
            for (Reference ref : rule.evidence()) {
                require(ref!=null && ref.source()>0 && ref.source()<=samples.size() && sources.add(ref.source()),
                        "来源无效或重复");
                var sample = samples.get(ref.source()-1);
                require(ref.decisions()!=null && ref.calls()!=null && (!ref.decisions().isEmpty() || !ref.calls().isEmpty()),
                        "引用必须定位到决策或调用");
                for (Integer i : ref.decisions())
                    require(i!=null && i>0 && i<=sample.decisions().size(), "决策编号不存在");
                for (String call : ref.calls())
                    require(call!=null && sample.tools().stream().filter(t -> call.equals(t.call())).count()==1, "工具调用不存在或有歧义");
                if (!sample.positive()) {
                    negatives++;
                    continue;
                }
                require(!ref.decisions().isEmpty(), "引用正向规则需要具体决策");
                hasVerified |= "VERIFIED".equals(sample.verdict());
                if (sample.rootKey()==null) unknown++;
                else {
                    roots.add(sample.rootKey());
                    if ("VERIFIED".equals(sample.verdict())) verified.add(sample.rootKey());
                }
            }
            require(roots.size()+unknown>0, "失败材料只能用于边界或反例");
            result.add(new Support(rule.id(),hasVerified ? "VERIFIED" : "OBSERVED",
                    roots.size(),unknown,verified.size(),negatives));
        }
        return result;
    }

    List<String> detectConflicts(List<EvidenceAssembler.Sample> samples) {
        var issues = new LinkedHashSet<>(conflicts);
        var actions = new HashMap<String,String>();
        for (var rule : rules) {
            String key = rule.when().replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
            String prev = actions.putIfAbsent(key, rule.action());
            if (prev!=null && !prev.equals(rule.action())) issues.add("相同条件出现不同动作，请细化分支 "+rule.id());
        }
        for (String field : List.of("operation","deliverable")) {
            if (samples.stream().map(s -> s.profile().get(field)).filter(Objects::nonNull).distinct().count()>1)
                issues.add("来源的 "+field+" 不一致，需拆分");
        }
        return List.copyOf(issues);
    }

    private static void checkText(String s) {
        require(s!=null && !s.isBlank() && s.length()<=600 && !s.contains("\n") && !s.contains("\r")
                && s.strip().equals(ReportText.clean(s)) && !s.startsWith("#"), "规则文本缺失、过长或包含敏感内容");
    }
    private static void checkList(List<String> values, boolean required) {
        require(values!=null && (!required || !values.isEmpty()) && values.size()<=32, "规则列表格式无效");
        values.forEach(SkillSpec::checkText);
    }
}

final class SkillMarkdownRenderer {
    private SkillMarkdownRenderer() {}
    static String render(SkillSpec s, SkillStore store) {
        var md = new StringBuilder("---\nname: ").append(s.taskType()).append("\ndescription: ")
                .append(new String(store.bytes(s.description()), StandardCharsets.UTF_8))
                .append("\n---\n# ").append(s.title()).append("\n\n## 适用条件\n\n").append(s.appliesWhen())
                .append("\n\n目标为").append(s.deliverable()).append("。操作范围为").append(s.operation()).append("。\n");
        section(md, "不适用场景",s.excludeWhen());
        section(md, "必要输入",s.requiredInputs());
        section(md, "所需能力",s.requiredCapabilities());
        md.append("\n## 操作与条件分支\n");
        for (var r : s.rules()) {
            md.append("\n### ").append(r.when()).append("\n\n").append(r.action())
                    .append("\n\n- 核对结果　").append(r.check()).append("\n- 回退　").append(r.fallback()).append('\n');
        }
        section(md, "验收标准",s.acceptance());
        return md.append("\n## 输出要求\n\n").append(s.output()).append('\n').toString();
    }
    private static void section(StringBuilder md,String title,List<String> lines) {
        if (lines.isEmpty()) return;
        md.append("\n## ").append(title).append("\n\n");
        lines.forEach(line -> md.append("- ").append(line).append('\n'));
    }
}
