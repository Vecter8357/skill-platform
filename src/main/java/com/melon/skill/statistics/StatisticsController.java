package com.melon.skill.statistics;

import com.melon.skill.access.MemoryAccess;
import org.springframework.web.bind.annotation.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

import java.util.Map;

@RestController
@RequestMapping("/v1/skill-admin/statistics")
@ConditionalOnProperty(prefix="skill-platform.memory", name="enabled", havingValue="true")
public final class StatisticsController {
    private final MemoryAccess access; private final StatisticsQuery query;
    public StatisticsController(MemoryAccess access,StatisticsQuery query){this.access=access;this.query=query;}
    @GetMapping("/platform-calls") Map<String,Object> platform(@RequestHeader(name="Authorization",required=false) String auth){access.requireAdmin(auth);return query.platform();}
    @GetMapping("/external-model-calls") Map<String,Object> external(@RequestHeader(name="Authorization",required=false) String auth){access.requireAdmin(auth);return query.external();}
}
