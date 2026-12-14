package com.melon.skill.memory;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@ConditionalOnProperty(prefix = "skill-platform.memory", name = "enabled", havingValue = "true")
final class TurnController {
    private final AgentTurnService turns;

    TurnController(AgentTurnService turns) { this.turns = turns; }

    @PostMapping("/v1/turns/{operation}")
    Object execute(@PathVariable String operation, @RequestBody JsonNode body,
                   @RequestHeader(name = "Authorization", required = false) String auth,
                   @RequestHeader(name = "X-Skill-Client", required = false) String client) {
        return turns.execute(operation, auth, "python".equals(client) ? "PYTHON" : "HTTP", body);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    Map<String, String> invalid(IllegalArgumentException error) {
        return Map.of("error", error.getMessage() == null ? "无效请求" : error.getMessage());
    }
}
