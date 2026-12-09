package com.melon.skill.memory;

import com.melon.skill.access.MemoryAccess;
import com.melon.skill.config.MemorySettings;
import com.melon.skill.storage.SkillStore;
import com.melon.skill.workflow.SharedEmbeddingClient;
import com.melon.skill.workflow.SkillRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
/**
 * Memory 数据管理控制器，提供数据盘点和按类别清理能力。
 */

@RestController
@RequestMapping("/v1/data-admin")
final class DataAdminController {
    private enum Category {
        FEEDBACK("feedback", "经验反馈", "memory-feedback"),
        MEMORIES("memories", "已发布经验", "memory_published", FEEDBACK),
        CANDIDATES("candidates", "经验候选与回放", "memory_candidate", MEMORIES),
        SAMPLES("samples", "经验样本", "memory_sample", CANDIDATES),
        DECISIONS("decisions", "决策摘要", "memory-decision-summary"),
        TRACES("traces", "运行轨迹", "memory_trace_inbox", SAMPLES),
        TASKS("tasks", "任务上报", "memory-task-context", DECISIONS, TRACES),
        RUNS("runs", "执行记录", "run", SAMPLES),
        SKILLS("skills", "Skill 版本", "version", RUNS),
        EVENTS("events", "学习事件", "event"),
        EMBEDDINGS("embeddings", "匹配缓存", "skill-embedding"),
        CAPABILITIES("capabilities", "能力状态覆盖", "capability-state");

        final String key;
        final String label;
        final String source;
        final List<Category> dependencies;

        Category(String key, String label, String source, Category... dependencies) {
            this.key = key;
            this.label = label;
            this.source = source;
            this.dependencies = List.of(dependencies);
        }

        void collect(Set<Category> result) {
            if (result.contains(this)) return;
            dependencies.forEach(category -> category.collect(result));
            result.add(this);
        }
    }

    record Item(String key, String label, long count, List<String> related) {}
    record Inventory(List<Item> categories, long pendingVectorDeletes) {}
    record Deleted(int deletedRows, long pendingVectorDeletes) {}

    private final JdbcTemplate jdbc;
    private final SkillStore store;
    private final SkillRegistry registry;
    private final SharedEmbeddingClient embeddings;
    private final MemorySettings settings;
    private final ObjectProvider<MemoryBatchProcessor> batch;

    DataAdminController(JdbcTemplate jdbc, SkillStore store, SkillRegistry registry, SharedEmbeddingClient embeddings,
                        MemorySettings settings, ObjectProvider<MemoryBatchProcessor> batch) {
        this.jdbc = jdbc;
        this.store = store;
        this.registry = registry;
        this.embeddings = embeddings;
        this.settings = settings;
        this.batch = batch;
    }

    @GetMapping
    Inventory inventory(@RequestHeader(name = "Authorization", required = false) String auth) {
        MemoryAccess.requireAdmin(auth, settings);
        Set<String> tables = tables();
        return new Inventory(Arrays.stream(Category.values()).map(category -> {
            Set<Category> related = new LinkedHashSet<>();
            category.collect(related);
            related.remove(category);
            long count = category.source.startsWith("memory_")
                    ? countTable(tables, category.source)
                    : jdbc.queryForObject("SELECT COUNT(*) FROM skill_documents WHERE category=?", Long.class, category.source);
            if (category == Category.CANDIDATES) count += jdbc.queryForObject("""
                    SELECT COUNT(*) FROM skill_documents WHERE category IN ('memory-replay-report','memory-evaluation')
                    """, Long.class);
            return new Item(category.key, category.label, count, related.stream().map(item -> item.label).toList());
        }).toList(), pendingVectorDeletes(tables));
    }

    @DeleteMapping("/{key}")
    Deleted delete(@RequestHeader(name = "Authorization", required = false) String auth, @PathVariable String key) {
        MemoryAccess.requireAdmin(auth, settings);
        Set<Category> categories = new LinkedHashSet<>();
        boolean all = "all".equals(key);
        if (all) {
            for (Category category : Category.values()) category.collect(categories);
        } else {
            Arrays.stream(Category.values()).filter(category -> category.key.equals(key)).findFirst()
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "数据类别不存在"))
                    .collect(categories);
        }
        synchronized (store) {
            Deleted result = store.transaction(() -> clear(categories, all));
            if (categories.contains(Category.SKILLS)) registry.refreshActiveLatest();
            if (categories.contains(Category.EMBEDDINGS)) embeddings.clearCache();
            return result;
        }
    }

    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<Map<String, String>> error(ResponseStatusException error) {
        return ResponseEntity.status(error.getStatusCode()).body(Map.of("error", error.getReason()));
    }

    private Deleted clear(Set<Category> categories, boolean all) {
        if (categories.contains(Category.RUNS) && Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM skill_documents WHERE category='run' AND lifecycle='RUNNING')
                """, Boolean.class))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "有 Skill 正在执行，请在执行结束后删除");
        }
        var processor = batch.getIfAvailable();
        if ((categories.contains(Category.SAMPLES) || categories.contains(Category.CANDIDATES))
                && processor != null && processor.busy()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "经验批次正在处理，请在批次结束后删除");
        }
        Set<String> tables = tables();
        int deleted = 0;
        for (Category category : categories) {
            deleted += switch (category) {
                case FEEDBACK, SKILLS, EMBEDDINGS, CAPABILITIES -> documents(category.source);
                case EVENTS -> documents("event", "draft-request", "sample");
                case RUNS -> documents("run", "request");
                case TASKS -> documents("memory-task-context", "memory-task-report", "memory-task-binding");
                case TRACES -> documents("memory-task-binding") + rows(tables, "memory_trace_event", "memory_trace_inbox");
                case DECISIONS -> documents(category.source) + rows(tables, "memory_decision_index");
                case SAMPLES -> rows(tables, "memory_run_evidence", "memory_sample_evidence", "memory_sample");
                case CANDIDATES -> documents("memory-replay-report", "memory-evaluation") + rows(tables, "memory_candidate");
                case MEMORIES -> deleteMemories(tables);
            };
        }
        if (all) deleted += jdbc.update("DELETE FROM skill_documents WHERE category<>'settings'");
        return new Deleted(deleted, pendingVectorDeletes(tables));
    }

    private int deleteMemories(Set<String> tables) {
        if (tables.contains("memory_vector_sync") && tables.contains("memory_published")) {
            jdbc.update("""
                    UPDATE memory_vector_sync v SET revision=revision+1,pending=TRUE,next_check=CURRENT_TIMESTAMP
                    WHERE EXISTS (SELECT 1 FROM memory_published p WHERE p.memory_id=v.memory_id AND p.version=v.version)
                    """);
        }
        return rows(tables, "memory_published");
    }

    private Set<String> tables() {
        return Set.copyOf(jdbc.queryForList("""
                SELECT LOWER(table_name) FROM information_schema.tables WHERE UPPER(table_schema)='PUBLIC'
                """, String.class));
    }

    private long countTable(Set<String> tables, String name) {
        return tables.contains(name) ? jdbc.queryForObject("SELECT COUNT(*) FROM " + name, Long.class) : 0;
    }

    private long pendingVectorDeletes(Set<String> tables) {
        if (!tables.contains("memory_vector_sync") || !tables.contains("memory_published")) return 0;
        return jdbc.queryForObject("""
                SELECT COUNT(*) FROM memory_vector_sync v WHERE v.pending AND NOT EXISTS
                    (SELECT 1 FROM memory_published p WHERE p.memory_id=v.memory_id AND p.version=v.version)
                """, Long.class);
    }

    private int documents(String... categories) {
        int deleted = 0;
        for (String category : categories) deleted += jdbc.update("DELETE FROM skill_documents WHERE category=?", category);
        return deleted;
    }

    private int rows(Set<String> tables, String... names) {
        int deleted = 0;
        for (String name : names) if (tables.contains(name)) deleted += jdbc.update("DELETE FROM " + name);
        return deleted;
    }
}
