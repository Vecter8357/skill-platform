package com.melon.skill.memory;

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

    MemoryTraceController(MemoryAccess access, MemoryTraceStore traces, SkillStore store) {
        this.access = access;
        this.traces = traces;
        this.store = store;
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
