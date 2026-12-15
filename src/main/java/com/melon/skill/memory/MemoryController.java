package com.melon.skill.memory;

import com.melon.skill.access.MemoryAccess;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.RestClientException;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

/** 管理台操作。Agent 只通过轮次接口展开目录。 */
@RestController
@RequestMapping("/v1")
@ConditionalOnProperty(prefix = "skill-platform.memory", name = "enabled", havingValue = "true")
public final class MemoryController {
    record Batch(List<String> legacyCandidates, List<String> traceIds, String reprocessId) {}
    record Confirmation(boolean confirmed, String reviewKey, String reviewer, List<AgentSkills.RuleApproval> rules,boolean dependenciesConfirmed) {}

    private final MemoryAccess access;
    private final AgentSkills skills;
    private final MemoryBatchProcessor batch;

    MemoryController(MemoryAccess access, AgentSkills skills,
                     MemoryBatchProcessor batch) {
        this.access = access;
        this.skills = skills;
        this.batch = batch;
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

    record Revoke(boolean confirmed,String reviewKey,String reviewer,String reason) {}

    @PostMapping("/skill-admin/versions/{id}/{version}/revoke")
    AgentSkills.Version revoke(@RequestHeader(name="Authorization",required=false) String auth,
                               @PathVariable String id,@PathVariable int version,@RequestBody Revoke revoke) {
        access.requireAdmin(auth);
        return skills.revoke(id,version,revoke);
    }

    @GetMapping("/skill-admin/versions/{id}/{version}/asset")
    java.util.Map<String,String> asset(@RequestHeader(name="Authorization",required=false) String auth,
                                       @PathVariable String id,@PathVariable int version,@RequestParam String path) {
        access.requireAdmin(auth);
        return java.util.Map.of("text",skills.assetText(skills.version(id,version),path));
    }

    record Edit(String reviewKey,String usageScenario) {}

    @PostMapping("/skill-admin/versions/{id}/{version}/scenario")
    AgentSkills.Version scenario(@RequestHeader(name = "Authorization", required = false) String auth,
                                 @PathVariable String id,@PathVariable int version,@RequestBody Edit edit) {
        access.requireAdmin(auth);
        return skills.editScenario(id,version,edit.reviewKey(),edit.usageScenario());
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

    @ExceptionHandler(ResponseStatusException.class)
    org.springframework.http.ResponseEntity<?> status(ResponseStatusException e) {
        return org.springframework.http.ResponseEntity.status(e.getStatusCode())
                .body(java.util.Map.of("error",String.valueOf(e.getReason())));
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
