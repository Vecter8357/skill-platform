package com.melon.skill.memory;

import com.melon.skill.access.MemoryAccess;
import com.melon.skill.storage.SkillStore;
import com.melon.skill.support.Digests;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import static com.melon.skill.support.Checks.traceIdentifier;
import java.util.UUID;
/**
 * 任务上下文接收服务，校验宿主上报内容并生成幂等回执。
 */

@Component
@ConditionalOnProperty(prefix = "skill-platform.memory", name = "enabled", havingValue = "true")
public final class MemoryTaskInbox {
    public record Receipt(String taskContextId, String status) {}
    record Submission(String taskContextId, String owner, MemoryTaskContext context) {}
    record AdminTask(String taskContextId, MemoryTaskContext context) {}
    private final SkillStore store;

    MemoryTaskInbox(SkillStore store) { this.store = store; }

    public Receipt accept(String authorization, MemoryTaskContext context) {
        String owner = MemoryAccess.owner(authorization);
        String reportKey = owner + ":" + Digests.sha256(context.reportId().getBytes(StandardCharsets.UTF_8));
        return store.transaction(() -> {
            var previous = store.get("memory-task-report", reportKey, 0, String.class).flatMap(this::find);
            if (previous.isPresent()) {
                if (!previous.get().context().equals(context)) {
                    throw new ResponseStatusException(HttpStatus.CONFLICT, "任务报告已绑定其他内容");
                }
                return receipt(previous.get().taskContextId());
            }
            String id = UUID.randomUUID().toString();
            store.save("memory-task-context", id, 0, new Submission(id, owner, context), "RECEIVED");
            store.save("memory-task-report", reportKey, 0, id);
            return receipt(id);
        });
    }

    Optional<Submission> find(String id) {
        return store.get("memory-task-context", id, 0, Submission.class);
    }

    Set<MemoryTaskContext.Code> requiredForSearch(String id, String intent, String authorization) {
        traceIdentifier(id);
        var task = find(id).filter(item -> item.owner().equals(MemoryAccess.owner(authorization)))
                .filter(item -> intent == null || intent.equals(item.context().intent()))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "任务上下文不可用"));
        return task.context().constraints().stream().filter(item -> item.level() == MemoryTaskContext.Level.REQUIRED)
                .map(MemoryTaskContext.Constraint::code).collect(Collectors.toUnmodifiableSet());
    }

    List<AdminTask> recent(int offset, int limit) {
        return store.page("memory-task-context", offset, limit, Submission.class).stream()
                .map(item -> new AdminTask(item.taskContextId(), item.context())).toList();
    }

    Optional<String> root(String id) {
        return store.get("memory-task-binding", id, 0, String.class);
    }

    void bind(String id, String rootId, String intent) {
        var context = find(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "任务上下文不存在"));
        if (!context.context().intent().equals(intent)
                || root(id).filter(root -> !root.equals(rootId)).isPresent()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "任务上下文已用于其他任务或意图不符");
        }
        // Called inside the same transaction that accepts TASK_STARTED.
        store.save("memory-task-binding", id, 0, rootId);
    }

    private static Receipt receipt(String id) { return new Receipt(id, "RECEIVED"); }
}
