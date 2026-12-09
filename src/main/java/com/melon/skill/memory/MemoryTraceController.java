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
/**
 * Memory 轨迹控制器，接收事件并提供按权限查询轨迹和任务上下文的接口。
 */

@RestController
@RequestMapping("/v1")
@ConditionalOnProperty(prefix = "skill-platform.memory", name = "enabled", havingValue = "true")
final class MemoryTraceController {
    private static final int PAGE_SIZE = 25;

    record Page<T>(List<T> items, Integer nextOffset) {}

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
        JsonNode data = store.read(body(request, 8192), JsonNode.class);
        return ResponseEntity.accepted().body(taskInbox.accept(authorization, MemoryTaskContext.read(data)));
    }

    @GetMapping("/events/task-context/{id}")
    MemoryTaskContext taskContext(@PathVariable String id) {
        return context(id);
    }

    @GetMapping("/memory-admin/task-contexts/{id}")
    MemoryTaskContext adminContext(@RequestHeader(name = "Authorization", required = false) String authorization,
                                   @PathVariable String id) {
        access.requireAdmin(authorization);
        return context(id);
    }

    @GetMapping("/memory-admin/task-contexts")
    Page<MemoryTaskInbox.AdminTask> recentTasks(@RequestHeader(name = "Authorization", required = false) String authorization,
                                                @RequestParam(defaultValue = "0") int offset) {
        access.requireAdmin(authorization);
        require(offset >= 0 && offset <= Integer.MAX_VALUE - PAGE_SIZE, "分页位置无效");
        return page(taskInbox.recent(offset, PAGE_SIZE + 1), offset);
    }

    @GetMapping("/memory-admin/task-contexts/{id}/traces")
    List<MemoryTraceStore.Trace> taskTraces(@RequestHeader(name = "Authorization", required = false) String authorization,
                                           @PathVariable String id) {
        access.requireAdmin(authorization);
        context(id);
        return traces.forTask(id);
    }

    @PostMapping("/events/decision-summary")
    ResponseEntity<MemoryDecisionSummaries.Receipt> decisionSummary(
            @RequestHeader(name = "Authorization", required = false) String authorization,
            HttpServletRequest request) throws IOException {
        return ResponseEntity.accepted().body(decisions.accept(authorization, store.read(body(request, 8192), JsonNode.class)));
    }

    @GetMapping("/memory-admin/task-contexts/{taskId}/decision-summaries/{reportId}")
    MemoryDecisionSummaries.Review decisionSummary(
            @RequestHeader(name = "Authorization", required = false) String authorization,
            @PathVariable String taskId, @PathVariable String reportId) {
        access.requireAdmin(authorization);
        return decisions.review(taskId, reportId);
    }

    @GetMapping("/memory-admin/task-contexts/{taskId}/decision-summaries")
    Page<MemoryDecisionSummaries.Summary> decisionSummaries(
            @RequestHeader(name = "Authorization", required = false) String authorization,
            @PathVariable String taskId, @RequestParam(defaultValue = "0") int offset) {
        access.requireAdmin(authorization);
        context(taskId);
        require(offset >= 0 && offset <= Integer.MAX_VALUE - PAGE_SIZE, "分页位置无效");
        return page(decisions.list(taskId, offset, PAGE_SIZE + 1), offset);
    }

    private MemoryTaskContext context(String id) {
        traceIdentifier(id);
        return taskInbox.find(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND)).context();
    }

    @PostMapping("/events/trace")
    ResponseEntity<Void> submit(HttpServletRequest request) throws IOException {
        MemoryTrace event = store.read(body(request, 16_384), MemoryTrace.class);
        require(event != null, "缺少轨迹事件");
        traces.accept(event, MemoryAccess.roleFor(event.type()));
        return ResponseEntity.accepted().build();
    }

    @GetMapping("/memory-admin/traces/{id}")
    List<MemoryTraceStore.Entry> trace(@RequestHeader(name = "Authorization", required = false) String authorization,
                                      @PathVariable String id) {
        access.requireAdmin(authorization);
        traceIdentifier(id);
        return traces.events(id);
    }

    @GetMapping("/memory-admin/traces")
    Page<MemoryTraceStore.Trace> recentTraces(@RequestHeader(name = "Authorization", required = false) String authorization,
                                             @RequestParam(defaultValue = "0") int offset) {
        access.requireAdmin(authorization);
        require(offset >= 0 && offset <= Integer.MAX_VALUE - PAGE_SIZE, "分页位置无效");
        return page(traces.recent(offset, PAGE_SIZE + 1), offset);
    }

    @PostMapping("/events/experience-completed")
    ResponseEntity<Void> submitBatch(HttpServletRequest request) throws IOException {
        MemoryTrace[] events = store.read(body(request, 524_288), MemoryTrace[].class);
        require(events != null, "缺少轨迹批次");
        traces.acceptAll(Arrays.asList(events));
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

    private static <T> Page<T> page(List<T> items, int offset) {
        return items.size() > PAGE_SIZE ? new Page<>(items.subList(0, PAGE_SIZE), offset + PAGE_SIZE)
                : new Page<>(items, null);
    }

    private static byte[] body(HttpServletRequest request, int limit) throws IOException {
        if (request.getContentLengthLong() > limit) throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE);
        byte[] data = request.getInputStream().readNBytes(limit + 1);
        if (data.length > limit) throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE);
        return data;
    }
}
