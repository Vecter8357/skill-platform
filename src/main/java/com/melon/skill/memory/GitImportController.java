package com.melon.skill.memory;

import com.melon.skill.access.MemoryAccess;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import java.util.Map;

@RestController
@RequestMapping("/v1/skill-admin/git")
@ConditionalOnProperty(prefix="skill-platform.memory", name="enabled", havingValue="true")
final class GitImportController {
    private final MemoryAccess access;
    private final GitImport imports;
    GitImportController(MemoryAccess access,GitImport imports) { this.access=access; this.imports=imports; }

    @PostMapping("/scan")
    GitImport.Scan scan(@RequestHeader(name="Authorization",required=false) String auth,@RequestBody GitSource.Request input) {
        access.requireAdmin(auth);
        return imports.scan(input);
    }

    @PostMapping("/import")
    ResponseEntity<?> submit(@RequestHeader(name="Authorization",required=false) String auth,@RequestBody GitImport.Submit input) {
        access.requireAdmin(auth);
        var result=imports.submit(input);
        if(result.created()==0 && result.unchanged()==0 && !result.failures().isEmpty()) {
            var first=result.failures().getFirst();
            return ResponseEntity.status(first.status()).body(Map.of(
                    "error",first.id()+" · "+first.path()+" · "+first.reason(),"failures",result.failures()));
        }
        return ResponseEntity.ok(result);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    Map<String,String> invalid(IllegalArgumentException e) {
        return Map.of("error",e.getCause()==null && e.getMessage()!=null ? e.getMessage() : "Git 参数无效");
    }

    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<?> status(ResponseStatusException e) {
        return ResponseEntity.status(e.getStatusCode()).body(Map.of("error",String.valueOf(e.getReason())));
    }
}
