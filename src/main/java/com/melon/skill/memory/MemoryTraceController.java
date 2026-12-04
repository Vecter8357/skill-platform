package com.melon.skill.memory;

import com.fasterxml.jackson.databind.JsonNode;
import com.melon.skill.access.MemoryAccess;
import com.melon.skill.storage.SkillStore;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;

import static com.melon.skill.support.Checks.require;
import static com.melon.skill.support.Checks.traceIdentifier;

@RestController
@RequestMapping("/v1")
@ConditionalOnProperty(prefix = "skill-platform.memory", name = "enabled", havingValue = "true")
final class MemoryTraceController {
    private final MemoryAccess access;
    private final MemoryTraceStore traces;

    private final SkillStore store;
    private final MemoryTaskInbox taskInbox;
    private final MemoryDecisionSummaries decisions;

    MemoryTraceController(MemoryAccess access, MemoryTraceStore traces, SkillStore store, MemoryTaskInbox taskInbox,
                          MemoryDecisionSummaries decisions) {
        this.access = access;
        this.traces = traces;
        this.store = store;
        this.taskInbox = taskInbox;
        this.decisions = decisions;
    }

    @PostMapping("/events/task-context")
    ResponseEntity<MemoryTaskInbox.Receipt> task(@RequestHeader(name = "Authorization", required = false) String authorization,
                                                HttpServletRequest request) throws IOException {
        access.ingestion(authorization);
        JsonNode data = store.read(body(request, 8192), JsonNode.class);
        return ResponseEntity.accepted().body(taskInbox.accept(authorization, MemoryTaskContext.read(data)));
    }

    @GetMapping("/events/task-context/{id}")
    MemoryTaskContext taskContext(@RequestHeader(name = "Authorization", required = false) String authorization,
                                  @PathVariable String id) {
        if (!access.admin(authorization) && access.ingestion(authorization) != MemoryAccess.Role.HOST) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        return context(id);
    }

    @GetMapping("/memory-admin/task-contexts/{id}")
    MemoryTaskContext adminContext(@RequestHeader(name = "Authorization", required = false) String authorization,
                                   @PathVariable String id) {
        access.requireAdmin(authorization);
        return context(id);
    }

    @PostMapping("/events/decision-summary")
    ResponseEntity<MemoryDecisionSummaries.Receipt> decisionSummary(
            @RequestHeader(name = "Authorization", required = false) String authorization,
            HttpServletRequest request) throws IOException {
        access.ingestion(authorization);
        return ResponseEntity.accepted().body(decisions.accept(authorization, store.read(body(request, 8192), JsonNode.class)));
    }

    @GetMapping("/memory-admin/task-contexts/{taskId}/decision-summaries/{reportId}")
    MemoryDecisionSummaries.Review decisionSummary(
            @RequestHeader(name = "Authorization", required = false) String authorization,
            @PathVariable String taskId, @PathVariable String reportId) {
        access.requireAdmin(authorization);
        return decisions.review(taskId, reportId);
    }

    private MemoryTaskContext context(String id) {
        traceIdentifier(id);
        return taskInbox.find(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND)).context();
    }

    @PostMapping("/events/trace")
    ResponseEntity<Void> submit(@RequestHeader(name = "Authorization", required = false) String authorization,
                                HttpServletRequest request) throws IOException {
        var role = access.ingestion(authorization);
        MemoryTrace event = store.read(body(request, 16_384), MemoryTrace.class);
        require(event != null, "缺少轨迹事件");
        traces.accept(event, role);
        return ResponseEntity.accepted().build();
    }

    @GetMapping("/memory-admin/traces/{id}")
    List<MemoryTraceStore.Entry> trace(@RequestHeader(name = "Authorization", required = false) String authorization,
                                      @PathVariable String id) {
        access.requireAdmin(authorization);
        traceIdentifier(id);
        return traces.events(id);
    }

    @PostMapping("/events/experience-completed")
    ResponseEntity<Void> submitBatch(@RequestHeader(name = "Authorization", required = false) String authorization,
                                     HttpServletRequest request) throws IOException {
        var role = access.ingestion(authorization);
        MemoryTrace[] events = store.read(body(request, 524_288), MemoryTrace[].class);
        require(events != null, "缺少轨迹批次");
        traces.acceptAll(Arrays.asList(events), role);
        return ResponseEntity.accepted().build();
    }

    @PostMapping("/memory-admin/traces/{id}/revoke")
    void revoke(@RequestHeader(name = "Authorization", required = false) String authorization, @PathVariable String id) {
        access.requireAdmin(authorization);
        traceIdentifier(id);
        if (traces.find(id) == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        traces.revoke(id);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ResponseEntity<Void> invalid() {
        return ResponseEntity.badRequest().build();
    }

    private static byte[] body(HttpServletRequest request, int limit) throws IOException {
        if (request.getContentLengthLong() > limit) throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE);
        byte[] data = request.getInputStream().readNBytes(limit + 1);
        if (data.length > limit) throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE);
        return data;
    }
}
