package com.melon.skill.memory;

import com.melon.skill.access.MemoryAccess;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.RestClientException;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

/** 一个 Skill 目录，公开读取与人工发布分别授权。 */
@RestController
@RequestMapping("/v1")
@ConditionalOnProperty(prefix = "skill-platform.memory", name = "enabled", havingValue = "true")
public final class MemoryController {
    public record Match(String intent, String query, String taskContextId) {}
    record Batch(List<String> legacyCandidates, List<String> traceIds, String reprocessId) {}
    record Confirmation(boolean confirmed, String reviewKey, String reviewer, List<AgentSkills.RuleApproval> rules) {}

    private final MemoryAccess access;
    private final AgentSkills skills;
    private final MemoryTaskInbox tasks;
    private final MemoryBatchProcessor batch;
    private final MemoryModel model;

    MemoryController(MemoryAccess access, AgentSkills skills, MemoryTaskInbox tasks,
                     MemoryBatchProcessor batch, MemoryModel model) {
        this.access = access;
        this.skills = skills;
        this.tasks = tasks;
        this.batch = batch;
        this.model = model;
    }

    @GetMapping("/skills")
    public List<AgentSkills.View> catalog() { return skills.catalog(); }

    @GetMapping("/skills/{id}/versions/{version}")
    public AgentSkills.View get(@PathVariable String id, @PathVariable int version) { return skills.published(id, version); }

    @GetMapping(value = "/skills/{id}/versions/{version}/content", produces = "text/markdown;charset=UTF-8")
    String content(@PathVariable String id, @PathVariable int version) { return get(id, version).content(); }

    @PostMapping("/skills/match")
    public List<AgentSkills.View> match(@RequestBody Match request,
                                      @RequestHeader(name = "Authorization", required = false) String auth) {
        var catalog = skills.catalog();
        if (catalog.isEmpty()) return List.of();
        var exact = catalog.stream().filter(item -> item.taskType().equals(request.intent())).toList();
        if (!exact.isEmpty()) return exact;
        String query = request.query();
        if ((query == null || query.isBlank()) && request.taskContextId() != null) {
            query = tasks.find(request.taskContextId()).filter(item -> item.owner().equals(MemoryAccess.owner(auth)))
                    .map(item -> item.context().task().summary()).orElse(null);
        }
        if (query == null || query.isBlank()) return List.of();
        String taskType = model.match(query, catalog);
        return catalog.stream().filter(item -> item.taskType().equals(taskType)).toList();
    }

    @GetMapping("/skill-admin/versions")
    List<AgentSkills.Version> versions(@RequestHeader(name = "Authorization", required = false) String auth) {
        access.requireAdmin(auth);
        return skills.versions();
    }

    @PostMapping("/skill-admin/batches")
    MemoryBatchProcessor.BatchResult process(@RequestHeader(name = "Authorization", required = false) String auth,
                                            @RequestBody(required = false) Batch request) {
        access.requireAdmin(auth);
        if (request == null) return batch.process(List.of());
        return batch.process(request.legacyCandidates() == null ? List.of() : request.legacyCandidates(),
                request.traceIds() == null ? List.of() : request.traceIds(), request.reprocessId());
    }

    @PostMapping("/skill-admin/versions/{id}/{version}/publish")
    AgentSkills.View publish(@RequestHeader(name = "Authorization", required = false) String auth,
                             @PathVariable String id, @PathVariable int version, @RequestBody Confirmation confirmation) {
        access.requireAdmin(auth);
        if (confirmation == null || !confirmation.confirmed()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "需要管理员明确确认发布");
        }
        return skills.publish(id, version, confirmation);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    java.util.Map<String, String> invalid(IllegalArgumentException error) {
        return java.util.Map.of("error", error.getMessage() == null ? "请求无效" : error.getMessage());
    }

    @ExceptionHandler(RestClientException.class)
    @ResponseStatus(HttpStatus.SERVICE_UNAVAILABLE)
    java.util.Map<String, String> modelUnavailable() {
        return java.util.Map.of("error", "模型服务暂不可用");
    }
}
