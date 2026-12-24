package com.tomatolive.shared.persistence;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class OutboxEventRepository {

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
}
