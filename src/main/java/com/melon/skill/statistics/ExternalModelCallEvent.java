package com.melon.skill.statistics;

import java.time.Instant;

/** A single request attempt sent by the platform to a model provider. */
public record ExternalModelCallEvent(String attemptId, String requestId, String turnId,
                                     String source, String purpose, String provider, String model,
                                     String outcome, long durationMillis, Integer inputItems,
                                     Long inputTokens, Long outputTokens, Long totalTokens,
                                     Instant createdAt) {}
