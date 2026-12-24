package com.tomatolive.shared.persistence;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class OutboxEventRepository {

    private static final int MAX_ERROR_LENGTH = 1000;

    private final JdbcTemplate jdbcTemplate;

    public OutboxEventRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public boolean insertIfAbsent(
            UUID id,
            String aggregateType,
            UUID aggregateId,
            String eventType,
            String payloadJson,
            OffsetDateTime now) {
        List<UUID> inserted = jdbcTemplate.query(
                "INSERT INTO outbox_events "
                        + "(id, aggregate_type, aggregate_id, event_type, payload, status, attempts, "
                        + "next_attempt_at, created_at) "
                        + "VALUES (?, ?, ?, ?, ?::jsonb, 'PENDING', 0, ?, ?) "
                        + "ON CONFLICT (aggregate_type, aggregate_id, event_type) DO NOTHING "
                        + "RETURNING id",
                (resultSet, rowNum) -> resultSet.getObject("id", UUID.class),
                id,
                aggregateType,
                aggregateId,
                eventType,
                payloadJson,
                now,
                now);
        return !inserted.isEmpty();
    }

    public List<OutboxEventRecord> claimPendingBatch(
            String workerId,
            int batchSize,
            Instant now,
            Duration leaseDuration) {
        if (workerId == null || workerId.isBlank()) {
            throw new IllegalArgumentException("workerId must not be blank.");
        }
        if (batchSize <= 0) {
            throw new IllegalArgumentException("batchSize must be positive.");
        }
        if (now == null) {
            throw new IllegalArgumentException("now must not be null.");
        }
        if (leaseDuration == null || leaseDuration.isZero() || leaseDuration.isNegative()) {
            throw new IllegalArgumentException("leaseDuration must be positive.");
        }
        OffsetDateTime claimTime = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
        OffsetDateTime staleBefore = OffsetDateTime.ofInstant(now.minus(leaseDuration), ZoneOffset.UTC);

        List<OutboxEventRecord> claimed = new ArrayList<>(jdbcTemplate.query(
                "WITH claimed AS ("
                        + "SELECT id FROM outbox_events "
                        + "WHERE (status = 'PENDING' AND next_attempt_at <= ?) "
                        + "OR (status = 'PROCESSING' AND locked_at <= ?) "
                        + "ORDER BY created_at ASC, id ASC "
                        + "LIMIT ? "
                        + "FOR UPDATE SKIP LOCKED"
                        + ") "
                        + "UPDATE outbox_events target "
                        + "SET status = 'PROCESSING', "
                        + "attempts = target.attempts + 1, "
                        + "locked_at = ?, "
                        + "locked_by = ?, "
                        + "lock_token = gen_random_uuid() "
                        + "FROM claimed "
                        + "WHERE target.id = claimed.id "
                        + "RETURNING target.id, target.aggregate_type, target.aggregate_id, target.event_type, "
                        + "target.payload::text AS payload, target.attempts, target.created_at, target.lock_token",
                (resultSet, rowNum) -> new OutboxEventRecord(
                        resultSet.getObject("id", UUID.class),
                        resultSet.getString("aggregate_type"),
                        resultSet.getObject("aggregate_id", UUID.class),
                        resultSet.getString("event_type"),
                        resultSet.getString("payload"),
                        resultSet.getInt("attempts"),
                        resultSet.getObject("created_at", OffsetDateTime.class).toInstant(),
                        resultSet.getObject("lock_token", UUID.class)),
                claimTime,
                staleBefore,
                batchSize,
                claimTime,
                workerId));
        claimed.sort(Comparator.comparing(OutboxEventRecord::createdAt).thenComparing(OutboxEventRecord::id));
        return claimed;
    }

    public boolean markPublished(UUID eventId, UUID lockToken, String streamRecordId, Instant publishedAt) {
        if (eventId == null) {
            throw new IllegalArgumentException("eventId must not be null.");
        }
        if (lockToken == null) {
            throw new IllegalArgumentException("lockToken must not be null.");
        }
        if (streamRecordId == null || streamRecordId.isBlank()) {
            throw new IllegalArgumentException("streamRecordId must not be blank.");
        }
        if (publishedAt == null) {
            throw new IllegalArgumentException("publishedAt must not be null.");
        }
        int updated = jdbcTemplate.update(
                "UPDATE outbox_events "
                        + "SET status = 'PUBLISHED', "
                        + "published_at = ?, "
                        + "stream_record_id = ?, "
                        + "locked_at = NULL, "
                        + "locked_by = NULL, "
                        + "lock_token = NULL, "
                        + "last_error = NULL "
                        + "WHERE id = ? AND status = 'PROCESSING' AND lock_token = ?",
                OffsetDateTime.ofInstant(publishedAt, ZoneOffset.UTC),
                streamRecordId,
                eventId,
                lockToken);
        return updated == 1;
    }

    public boolean markRetryableFailure(UUID eventId, UUID lockToken, Instant nextAttemptAt, String safeError) {
        if (eventId == null) {
            throw new IllegalArgumentException("eventId must not be null.");
        }
        if (lockToken == null) {
            throw new IllegalArgumentException("lockToken must not be null.");
        }
        if (nextAttemptAt == null) {
            throw new IllegalArgumentException("nextAttemptAt must not be null.");
        }
        String sanitized = (safeError == null || safeError.isBlank()) ? "Publish failed." : safeError;
        if (sanitized.length() > MAX_ERROR_LENGTH) {
            sanitized = sanitized.substring(0, MAX_ERROR_LENGTH);
        }
        int updated = jdbcTemplate.update(
                "UPDATE outbox_events "
                        + "SET status = 'PENDING', "
                        + "next_attempt_at = ?, "
                        + "locked_at = NULL, "
                        + "locked_by = NULL, "
                        + "lock_token = NULL, "
                        + "last_error = ? "
                        + "WHERE id = ? AND status = 'PROCESSING' AND lock_token = ?",
                OffsetDateTime.ofInstant(nextAttemptAt, ZoneOffset.UTC),
                sanitized,
                eventId,
                lockToken);
        return updated == 1;
    }
}
