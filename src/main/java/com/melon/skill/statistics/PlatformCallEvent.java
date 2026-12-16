package com.melon.skill.statistics;

import java.time.Instant;

/** A single inbound business request from an Agent. */
public record PlatformCallEvent(String requestId, String turnId, String channel, String operation,
                                String owner, String outcome, long durationMillis, Instant createdAt) {}
