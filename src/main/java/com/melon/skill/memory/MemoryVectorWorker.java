package com.melon.skill.memory;

import com.melon.skill.config.MemoryVectorSettings;
import com.melon.skill.storage.SkillStore;
import io.qdrant.client.grpc.Common;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Set;

import static com.melon.skill.memory.MemoryVectorIndex.pointId;
/**
 * Memory 向量后台任务，定期消费队列并将已发布经验同步到向量库。
 */

@Component
@ConditionalOnProperty(prefix = "skill-platform.memory", name = "enabled", havingValue = "true")
@ConditionalOnProperty(prefix = "skill-platform.memory.vector-store", name = "provider", havingValue = "qdrant")
final class MemoryVectorWorker {
    private static final Logger log = LoggerFactory.getLogger(MemoryVectorWorker.class);
    private static final int BATCH_SIZE = 12;
    private final MemoryVectorIndex index;
    private final MemoryVectorQueue queue;
    private final MemoryPublished published;
    private final SkillStore store;
    private final MemoryVectorSettings settings;

    MemoryVectorWorker(MemoryVectorIndex index, MemoryVectorQueue queue, MemoryPublished published,
                       SkillStore store, MemoryVectorSettings settings) {
        this.index = index;
        this.queue = queue;
        this.published = published;
        this.store = store;
        this.settings = settings;
    }

    @Scheduled(initialDelayString = "${skill-platform.memory.vector-store.poll-ms:2000}",
            fixedDelayString = "${skill-platform.memory.vector-store.poll-ms:2000}")
    void reconcile() {
        store.transaction(() -> {
            if (index.consumeCreatedCollection()) queue.rebuild();
            queue.backfill(BATCH_SIZE);
            return null;
        });
        var jobs = queue.due(BATCH_SIZE);
        // H2 can report an indexed release after its point was lost during a Qdrant restore.
        // Check the existing points in one request before deciding which releases need writing.
        var checkIds = jobs.stream().filter(job -> job.indexed() && !job.pending())
                .map(job -> pointId(job.id(), job.version())).toList();
        Set<Common.PointId> existing;
        try {
            existing = index.existingPoints(checkIds);
        } catch (MemoryVectorIndex.Unavailable unavailable) {
            var retryAt = Instant.now().plus(settings.retryDelay());
            for (var job : jobs) queue.reschedule(job, job.pending(), job.indexed(), retryAt);
            log.warn("Skill Memory 索引核对稍后重试：{}", unavailable.getMessage());
            return;
        }
        for (var job : jobs) {
            try {
                // Consult current H2 state again for older jobs, including source revocation and contract changes.
                var view = published.indexable(job.id(), job.version());
                if (view.isPresent()) {
                    if (job.pending() || !existing.contains(pointId(job.id(), job.version()))) index.upsert(view.get());
                } else if (job.pending() || job.indexed()) {
                    index.delete(job.id(), job.version());
                }
                if (view.isEmpty()) queue.forgetDeleted(job);
                queue.reschedule(job, false, view.isPresent(), Instant.now().plus(settings.recheck()));
            } catch (MemoryVectorIndex.Unavailable unavailable) {
                queue.reschedule(job, true, job.indexed(), Instant.now().plus(settings.retryDelay()));
                log.warn("Skill Memory 索引任务稍后重试：{}", unavailable.getMessage());
                if (Thread.currentThread().isInterrupted()) return;
            }
        }
    }

    void requestRebuild() {
        store.transaction(() -> {
            queue.rebuild();
            return null;
        });
    }
}
