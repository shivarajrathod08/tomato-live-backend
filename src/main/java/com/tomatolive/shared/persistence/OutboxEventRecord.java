package com.tomatolive.shared.persistence;

import java.time.Instant;
import java.util.UUID;

public record OutboxEventRecord(
        UUID id,
        String aggregateType,
        UUID aggregateId,
        String eventType,
        String payloadJson,
        int attempts,
        Instant createdAt,
        UUID lockToken) {

    public OutboxEventRecord {
        if (id == null) {
            throw new IllegalArgumentException("Outbox event id must not be null.");
        }
        if (aggregateType == null || aggregateType.isBlank()) {
            throw new IllegalArgumentException("Outbox event aggregate_type must not be blank.");
        }
        if (aggregateId == null) {
            throw new IllegalArgumentException("Outbox event aggregate_id must not be null.");
        }
        if (eventType == null || eventType.isBlank()) {
            throw new IllegalArgumentException("Outbox event event_type must not be blank.");
        }
        if (attempts < 0) {
            throw new IllegalArgumentException("Outbox event attempts must not be negative.");
        }
        if (createdAt == null) {
            throw new IllegalArgumentException("Outbox event created_at must not be null.");
        }
        if (lockToken == null) {
            throw new IllegalArgumentException("Outbox event lock_token must not be null.");
        }
    }

    @Override
    public String toString() {
        return "OutboxEventRecord[id=" + id
                + ", aggregateType=" + aggregateType
                + ", aggregateId=" + aggregateId
                + ", eventType=" + eventType
                + ", payload=[REDACTED]"
                + ", attempts=" + attempts
                + ", createdAt=" + createdAt
                + ", lockToken=" + lockToken + "]";
    }
}
