package com.melon.skill.workflow;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.melon.skill.storage.SkillStore;
import com.melon.skill.support.Digests;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.melon.skill.support.Checks.require;
import static com.melon.skill.workflow.SkillGraph.*;
import static com.melon.skill.workflow.SkillModels.*;

/** 从完成事件中学习可执行 DAG，按根任务对结构相同的成功样本去重。 */
/**
 * Skill 学习服务，根据完成事件校验轨迹并生成候选技能草稿。
 */
@Service
final class SkillLearning {
    private final SkillStore store;
    private final SkillRegistry registry;

    private final ObjectMapper json;

    SkillLearning(SkillStore store, SkillRegistry registry, ObjectMapper json) {
        this.store = store;
        this.registry = registry;
        this.json = json;
    }

    EventEntry accept(CompletionEvent event) {
        identifier(event.eventId());
        identifier(event.rootRequestId());
        require(event.origin() != null && Set.of("AGENT", "DAG", "SKILL").contains(event.origin()), "未知完成事件来源");
        require(event.status() != null && Set.of("COMPLETED", "FAILED", "CANCELLED", "AWAITING_APPROVAL").contains(event.status()), "未知完成事件状态");
        require(event.finishReason() != null && event.finishReason().matches("[A-Z_]{1,60}"), "非法结束原因");
        boolean eligible = eligible(event);
        if (eligible) validateEnvelope(event);
        CompletionEvent safe = eligible ? event : new CompletionEvent(event.eventId(), event.rootRequestId(), event.origin(),
                event.status(), event.finishReason(), false, null, null, null, null, null, null);
        return store.transaction(() -> store.get("event", event.eventId(), 0, EventEntry.class).map(previous -> {
            require(digest(previous.event()).equals(digest(safe)), "事件 ID 已用于其他内容");
            return previous;
        }).orElseGet(() -> {
            EventEntry entry = new EventEntry(eligible ? "PENDING" : "IGNORED", safe, null,
                    eligible ? null : "运行未满足学习成功条件");
            store.save("event", event.eventId(), 0, entry, entry.state());
            if (!eligible) finishDraftRequest(event.eventId(), "REJECTED");
            return entry;
        }));
    }

    private boolean eligible(CompletionEvent event) {
        return "COMPLETED".equals(event.status()) && event.outputValidated()
                && (("AGENT".equals(event.origin()) && "FINAL_ANSWER".equals(event.finishReason()))
                || ("DAG".equals(event.origin()) && "END_REACHED".equals(event.finishReason())));
    }

    private void validateEnvelope(CompletionEvent event) {
        slug(event.intent());
        require(event.allowedCapabilities() != null && event.allowedCapabilities().size() <= 96, "事件缺少授权能力清单");
        event.allowedCapabilities().forEach(SkillGraph::capability);
        Definition definition = build(event, "validation");
        Set<String> expected = new HashSet<>();
        compile(definition).forEach(node -> expected.add(node.id()));
        Set<String> observed = new HashSet<>();
        require(event.receipts() != null && event.receipts().size() <= 32, "缺少能力成功回执");
        for (Receipt receipt : event.receipts()) {
            require(receipt != null && receipt.successful() && observed.add(receipt.nodeId()), "执行回执包含失败或重复节点");
        }
        require(observed.equals(expected), "只有完整成功的执行路径可学习");
    }

    @Scheduled(fixedDelay = 300)
    void process() {
        for (EventEntry entry : store.byLifecycle("event", "PENDING", 16, EventEntry.class)) {
            store.transaction(() -> {
                EventEntry current = store.get("event", entry.event().eventId(), 0, EventEntry.class).orElse(null);
                if (current == null || !"PENDING".equals(current.state())) return null;
                try {
                    String fingerprint = verify(current.event());
                    String sample = fingerprint + ":" + Digests.sha256(store.bytes(current.event().rootRequestId()));
                    store.save("sample", sample, 0, fingerprint);
                    long observations = store.countByIdPrefix("sample", fingerprint + ":");
                    String id = candidateId(fingerprint);
                    if (observations >= 3 && store.get("version", id, 1, Version.class).isEmpty()) {
                        registry.save(build(current.event(), id), Status.CANDIDATE);
                    }
                    if ("PENDING".equals(draftState(current.event().eventId()))) {
                        createDraft(current.event());
                        finishDraftRequest(current.event().eventId(), "DRAFT");
                    }
                    replace(current, new EventEntry("LEARNED", current.event(), fingerprint, "独立成功样本 " + observations));
                } catch (IllegalArgumentException rejected) {
                    finishDraftRequest(current.event().eventId(), "REJECTED");
                    replace(current, new EventEntry("REJECTED", current.event(), null, rejected.getMessage()));
                }
                return null;
            });
        }
    }

    EventEntry event(String id) {
        return store.get("event", id, 0, EventEntry.class)
                .orElseThrow(() -> new IllegalArgumentException("完成事件不存在"));
    }

    List<EventEntry> list() {
        return store.list("event", EventEntry.class);
    }

    DraftRegistration requestDraft(String eventId) {
        identifier(eventId);
        return store.transaction(() -> {
            var existing = store.get("event", eventId, 0, EventEntry.class);
            if (existing.isEmpty()) {
                store.save("draft-request", eventId, 0, "PENDING");
                return new DraftRegistration("PENDING", null);
            }
            CompletionEvent source = existing.get().event();
            require(eligible(source), "只有成功运行才可记录为草稿");
            verify(source);
            Version draft = createDraft(source);
            finishDraftRequest(eventId, "DRAFT");
            return new DraftRegistration("DRAFT", registry.view(draft));
        });
    }

    private Version createDraft(CompletionEvent source) {
        String id = "draft-" + Digests.sha256(store.bytes(source.eventId())).substring(0, 20);
        return store.get("version", id, 1, Version.class).orElseGet(() -> registry.save(build(source, id), Status.DRAFT));
    }

    private String draftState(String eventId) {
        return store.get("draft-request", eventId, 0, String.class).orElse("");
    }

    private void finishDraftRequest(String eventId, String state) {
        if ("PENDING".equals(draftState(eventId))) store.save("draft-request", eventId, 0, state);
    }

    private void replace(EventEntry before, EventEntry after) {
        store.save("event", before.event().eventId(), 0, after, after.state());
    }

    private String verify(CompletionEvent event) {
        var definition = build(event, "validation");
        var approved = registry.inspect(definition, registry::activeDefinition, false);
        require(approved.permissions().stream().allMatch(permission -> event.allowedCapabilities().contains(permission.capability())),
                "流程引用了运行未获授权的能力");
        return digest(Map.of("intent", event.intent(), "input", definition.inputSchema(), "output", definition.outputSchema(),
                "nodes", compile(definition), "result", definition.workflow().output()));
    }

    private String digest(Object value) {
        try {
            return Digests.sha256(store.bytes(canonical(json.valueToTree(value))));
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("无法计算流程指纹", invalid);
        }
    }

    private static String candidateId(String fingerprint) {
        return "skill-" + fingerprint.substring(0, 20);
    }

    private static Definition build(CompletionEvent event, String id) {
        return new Definition(id, 1, event.intent(), event.inputSchema(), event.outputSchema(), event.workflow());
    }

    static void identifier(String id) {
        require(id != null && id.matches("[A-Za-z0-9][A-Za-z0-9_.:-]{0,99}"), "请求或事件 ID 无效");
    }

    record DraftRegistration(String state, SkillView skill) {}
}
