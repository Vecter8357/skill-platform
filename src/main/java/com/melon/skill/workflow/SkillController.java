package com.melon.skill.workflow;

import com.fasterxml.jackson.databind.JsonNode;
import com.melon.skill.access.MemoryAccess;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.util.List;
import java.util.Map;

import static com.melon.skill.workflow.SkillModels.*;
/**
 * Skill HTTP 控制器，提供技能注册、版本切换、匹配、执行和审批接口。
 */

@RestController
@RequestMapping("/v1")
final class SkillController {
    private final SkillRegistry registry;
    private final SkillLearning learning;
    private final SkillMatcher matcher;
    private final SkillRuns runs;
    private final SkillPackages packages;
    private final SkillCapabilities capabilities;
    private final ObjectProvider<MemoryAccess> memoryAccess;

    SkillController(SkillRegistry registry, SkillLearning learning, SkillMatcher matcher, SkillRuns runs,
                    SkillPackages packages, SkillCapabilities capabilities, ObjectProvider<MemoryAccess> memoryAccess) {
        this.registry = registry;
        this.learning = learning;
        this.matcher = matcher;
        this.runs = runs;
        this.packages = packages;
        this.capabilities = capabilities;
        this.memoryAccess = memoryAccess;
    }

    @GetMapping("/skills")
    List<SkillView> skills(@RequestHeader(name = "Authorization", required = false) String auth) {
        return owner(auth) == null ? registry.list() : registry.list().stream()
                .filter(view -> view.status() == Status.ACTIVE).toList();
    }

    @GetMapping("/skills/{id}/versions/{version}")
    SkillView skill(@PathVariable String id, @PathVariable int version,
                    @RequestHeader(name = "Authorization", required = false) String auth) {
        Version candidate = registry.get(new Ref(id, version));
        if (owner(auth) != null && candidate.status() != Status.ACTIVE) throw hidden();
        return registry.view(candidate);
    }

    @GetMapping("/events")
    List<EventEntry> events() { return learning.list(); }

    @PostMapping("/events/run-completed")
    ResponseEntity<EventEntry> completion(@RequestBody CompletionEvent event) {
        return ResponseEntity.accepted().body(learning.accept(event));
    }

    @PostMapping("/skills/drafts")
    ResponseEntity<SkillLearning.DraftRegistration> draft(@RequestBody DraftRequest request) {
        var draft = learning.requestDraft(request.eventId());
        return "PENDING".equals(draft.state()) ? ResponseEntity.accepted().body(draft) : ResponseEntity.ok(draft);
    }

    @PostMapping("/skills/{id}/versions/{version}/publish")
    SkillView publish(@PathVariable String id, @PathVariable int version) { return registry.publish(new Ref(id, version)); }

    @PostMapping("/skills/{id}/versions/{version}/disable")
    SkillView disable(@PathVariable String id, @PathVariable int version) { return registry.disable(new Ref(id, version)); }

    @PostMapping("/skills/{id}/versions/{version}/revise")
    SkillView revise(@PathVariable String id, @PathVariable int version, @RequestBody Definition definition) {
        return registry.revise(new Ref(id, version), definition);
    }

    @PutMapping("/skills/{id}/versions/{version}/automatic")
    SkillView automatic(@PathVariable String id, @PathVariable int version, @RequestBody Switch request) {
        return registry.setAuto(new Ref(id, version), request.enabled());
    }

    @PostMapping("/skills/match")
    List<Match> match(@RequestBody MatchRequest request) { return matcher.match(request.intent(), request.input()); }

    @GetMapping("/skill-runs")
    List<RunView> runs() { return runs.list(); }

    @GetMapping("/skill-runs/{id}")
    RunView run(@PathVariable String id, @RequestHeader(name = "Authorization", required = false) String auth) {
        var run = runs.get(id);
        String owner = owner(auth);
        if (owner != null && !owner.equals(run.owner)) throw hidden();
        return RunView.of(run);
    }

    @PostMapping("/skill-runs")
    ResponseEntity<RunView> execute(@RequestBody ExecutionRequest request,
                                    @RequestHeader(name = "Authorization", required = false) String auth) {
        return ResponseEntity.accepted().body(runs.enqueue(request, owner(auth)));
    }

    @PostMapping("/skill-runs/{id}/approvals")
    RunView approve(@PathVariable String id, @RequestBody ApprovalRequest request) {
        return runs.approve(id, request.digest(), request.confirmed());
    }

    @GetMapping("/capabilities/{id}")
    Capability capability(@PathVariable String id) { return capabilities.find(id); }

    @PutMapping("/capabilities/{id}/state")
    Capability capabilityState(@PathVariable String id, @RequestBody Switch request) {
        return capabilities.setEnabled(id, request.enabled());
    }

    @GetMapping("/signing-key")
    SkillPackages.PublicSigningKey signingKey() { return packages.publicKey(); }

    @GetMapping(value = "/skills/{id}/versions/{version}/export", produces = "application/zip")
    ResponseEntity<byte[]> export(@PathVariable String id, @PathVariable int version) {
        return ResponseEntity.ok().contentType(MediaType.parseMediaType("application/zip"))
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename("skill.zip").build().toString())
                .body(packages.export(new Ref(id, version)));
    }

    @PostMapping(value = "/skill-imports", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    SkillPackages.ImportResult importZip(@RequestParam("file") MultipartFile file) throws IOException {
        return packages.importZip(file.getBytes());
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ResponseEntity<Map<String, String>> invalid(IllegalArgumentException error) {
        return ResponseEntity.badRequest().body(Map.of("error", error.getMessage() == null ? "请求无效" : error.getMessage()));
    }

    record DraftRequest(String eventId) {}
    record Switch(boolean enabled) {}
    record MatchRequest(String intent, JsonNode input) {}
    record ApprovalRequest(String digest, boolean confirmed) {}

    private String owner(String auth) {
        MemoryAccess access = memoryAccess.getIfAvailable();
        if (access == null || access.admin(auth)) return null;
        return MemoryAccess.owner(auth);
    }

    private static ResponseStatusException hidden() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "记录不可用");
    }
}
