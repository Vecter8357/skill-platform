package com.melon.skill.statistics;

import com.melon.skill.config.StatisticsSettings;
import com.melon.skill.storage.SkillStore;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.scheduling.annotation.Scheduled;
import jakarta.annotation.PreDestroy;

/**
 * Lightweight, bounded-detail event collector.  Events are deliberately stored
 * separately for inbound platform calls and outbound model calls so the two
 * counters cannot be confused in the management UI.
 */
@Component
public final class StatisticsCollector {
    static final String PLATFORM = "platform-call";
    static final String EXTERNAL = "external-model-call";
    private final StatisticsSettings settings;
    private final SkillStore store;
    private final ArrayBlockingQueue<Object> queue = new ArrayBlockingQueue<>(4096);
    private final AtomicLong dropped = new AtomicLong();

    public StatisticsCollector(StatisticsSettings settings, SkillStore store) {
        this.settings = settings;
        this.store = store;
    }

    public void platform(String requestId, String turnId, String channel, String operation,
                         String owner, String outcome, long durationMillis) {
        if (!settings.platformEnabled()) return;
        String id = UUID.randomUUID().toString();
        offer(new PlatformCallEvent(id, turnId, clean(channel), clean(operation), clean(owner),
                clean(outcome), Math.max(0, durationMillis), Instant.now()));
    }

    public String external(String requestId, String turnId, String source, String purpose,
                           String provider, String model, String outcome, long durationMillis,
                           Integer inputItems, Long inputTokens, Long outputTokens, Long totalTokens) {
        String attemptId = UUID.randomUUID().toString();
        if (settings.externalEnabled()) {
            offer(new ExternalModelCallEvent(attemptId, requestId, turnId,
                    clean(source), clean(purpose), clean(provider), clean(model), clean(outcome),
                    Math.max(0, durationMillis), inputItems, inputTokens, outputTokens, totalTokens, Instant.now()));
        }
        return attemptId;
    }

    private static String clean(String value) {
        if (value == null) return null;
        return value.length() <= 120 ? value : value.substring(0, 120);
    }

    private void offer(Object event) { if (!queue.offer(event)) dropped.incrementAndGet(); }

    @Scheduled(fixedDelayString="${skill-platform.statistics.flush-interval-seconds:30}000")
    public void flush() {
        if (queue.isEmpty()) return;
        store.transaction(() -> {
            Object event;
            while ((event = queue.poll()) != null) {
                if (event instanceof PlatformCallEvent call) store.save(PLATFORM, call.requestId(), 0, call);
                else if (event instanceof ExternalModelCallEvent call) store.save(EXTERNAL, call.attemptId(), 0, call);
            }
            return null;
        });
    }

    @PreDestroy public void shutdown() { flush(); }
    public long droppedEvents() { return dropped.get(); }
}
