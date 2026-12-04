package com.melon.skill.memory;

import com.melon.skill.access.MemoryAccess;
import com.melon.skill.storage.SkillStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.task.TaskExecutor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

import static com.melon.skill.support.Checks.require;
import static com.melon.skill.support.Checks.traceIdentifier;

@RestController
@RequestMapping("/v1")
@ConditionalOnProperty(prefix = "skill-platform.memory", name = "enabled", havingValue = "true")
final class MemoryController {
    private final MemoryAccess access;
    private final MemoryWorkStore work;
    private final MemoryPublished published;
    private final MemoryBatchProcessor batch;
    private final TaskExecutor executor;
    private final MemoryTraceStore traces;
    private final SkillStore store;
    private final MemorySimilaritySearch similarity;
    private final ObjectProvider<MemoryVectorWorker> vectorWorker;

    MemoryController(MemoryAccess access, MemoryWorkStore work, MemoryPublished published, MemoryBatchProcessor batch,
                     @Qualifier("applicationTaskExecutor") TaskExecutor executor, MemoryTraceStore traces, SkillStore store,
                     MemorySimilaritySearch similarity, ObjectProvider<MemoryVectorWorker> vectorWorker) {
        this.access = access;
        this.work = work;
        this.published = published;
        this.batch = batch;
        this.executor = executor;
        this.traces = traces;
        this.store = store;
        this.similarity = similarity;
        this.vectorWorker = vectorWorker;
    }

    @PostMapping("/memory-admin/batches")
    ResponseEntity<Void> process(@RequestHeader(name = "Authorization", required = false) String auth) {
        access.requireAdmin(auth);
        executor.execute(batch::process);
        return ResponseEntity.accepted().build();
    }

    @GetMapping("/memory-admin/batches")
    java.util.Map<String, Object> status(@RequestHeader(name = "Authorization", required = false) String auth) {
        access.requireAdmin(auth);
        return java.util.Map.of("running", batch.busy(), "traces", traces.counts());
    }

    @GetMapping("/memory-admin/candidates")
    List<MemoryRecords.Candidate> candidates(@RequestHeader(name = "Authorization", required = false) String auth) {
        access.requireAdmin(auth);
        return work.candidates();
    }

    @PostMapping("/memory-admin/candidates/{id}/publish")
    MemoryPublished.View publish(@RequestHeader(name = "Authorization", required = false) String auth,
                                 @PathVariable String id, @RequestBody MemoryPublished.Review review) {
        access.requireAdmin(auth);
        return published.publish(id, review);
    }

    @PostMapping("/memory-admin/candidates/{id}/replay")
    MemoryReplay.Report replay(@RequestHeader(name = "Authorization", required = false) String auth,
                               @PathVariable String id, @RequestBody List<MemoryReplay.Case> cases) {
        access.requireAdmin(auth);
        return published.evaluate(id, cases);
    }

    @PostMapping("/memory-admin/memories/{id}/versions/{version}/disable")
    void disable(@RequestHeader(name = "Authorization", required = false) String auth,
                 @PathVariable String id, @PathVariable int version) {
        access.requireAdmin(auth);
        published.disable(id, version);
    }

    @PostMapping("/memory-admin/memories/{id}/versions/{version}/activate")
    MemoryPublished.View activate(@RequestHeader(name = "Authorization", required = false) String auth,
                                  @PathVariable String id, @PathVariable int version) {
        access.requireAdmin(auth);
        return published.activate(id, version);
    }

    @PostMapping("/memories/search")
    List<MemoryPublished.View> search(@RequestHeader(name = "Authorization", required = false) String auth,
                                      @RequestBody MemoryPublished.Search request) {
        access.requireReader(auth);
        return published.search(request);
    }

    @GetMapping("/memories/{id}/versions/{version}")
    MemoryPublished.View get(@RequestHeader(name = "Authorization", required = false) String auth,
                             @PathVariable String id, @PathVariable int version) {
        access.requireReader(auth);
        return published.get(id, version);
    }

    @PostMapping("/memories/search-similar")
    List<MemorySimilaritySearch.Match> searchSimilar(@RequestHeader(name = "Authorization", required = false) String auth,
                                                     @RequestBody MemorySimilaritySearch.Request request) {
        access.requireReader(auth);
        return similarity.search(request);
    }

    @PostMapping("/memory-admin/vector-index/rebuild")
    ResponseEntity<Void> rebuildVectorIndex(@RequestHeader(name = "Authorization", required = false) String auth) {
        access.requireAdmin(auth);
        var worker = vectorWorker.getIfAvailable();
        if (worker == null) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Skill Memory 向量检索未启用");
        worker.requestRebuild();
        return ResponseEntity.accepted().build();
    }

    @PostMapping("/memory-feedback")
    ResponseEntity<Void> feedback(@RequestHeader(name = "Authorization", required = false) String auth,
                                  @RequestBody Feedback request) {
        boolean correction = "SOURCE_INVALIDATED".equals(request.kind());
        if (correction) access.requireAdmin(auth);
        else if (access.ingestion(auth) != MemoryAccess.Role.HOST) {
            throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.FORBIDDEN);
        }
        for (String id : new String[]{request.eventId(), request.traceId(), request.memoryId(), request.validator()}) {
            traceIdentifier(id);
        }
        require(request.version() > 0 && request.outcome() != null
                        && java.util.Set.of("PASSED", "FAILED", "UNVERIFIED").contains(request.outcome()),
                "无效的经验反馈");
        require(request.kind() == null || "OUTCOME".equals(request.kind()) || correction, "未知的反馈类型");
        store.transaction(() -> {
            var previous = store.get("memory-feedback", request.eventId(), 0, Feedback.class);
            if (previous.isPresent()) {
                if (!previous.get().equals(request)) {
                    throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.CONFLICT);
                }
                return null;
            }
            if (correction) {
                require("FAILED".equals(request.outcome())
                        && published.hasEvidence(request.memoryId(), request.version(), request.traceId()),
                        "纠正必须关联已发布版本的来源证据");
                traces.revoke(request.traceId());
            } else published.requireRelease(request.memoryId(), request.version());
            store.save("memory-feedback", request.eventId(), 0, request);
            return null;
        });
        return ResponseEntity.accepted().build();
    }

    record Feedback(String eventId, String traceId, String memoryId, int version, String validator, String outcome, String kind) {}

    @ExceptionHandler(IllegalArgumentException.class)
    ResponseEntity<Void> invalid() {
        return ResponseEntity.badRequest().build();
    }
}
