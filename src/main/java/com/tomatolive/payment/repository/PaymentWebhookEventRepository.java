package com.tomatolive.payment.repository;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class PaymentWebhookEventRepository {

    private final JdbcTemplate jdbcTemplate;

    public PaymentWebhookEventRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public boolean insertReceivedIfAbsent(
            UUID id,
            String provider,
            String eventId,
            String eventType,
            BigDecimal amount,
            String payloadSha256,
            OffsetDateTime receivedAt) {
        List<UUID> inserted = jdbcTemplate.query(
                "INSERT INTO payment_webhook_events "
                        + "(id, provider, event_id, event_type, order_id, amount, payload_sha256, outcome, received_at) "
                        + "VALUES (?, ?, ?, ?, NULL, ?, ?, 'RECEIVED', ?) "
                        + "ON CONFLICT (provider, event_id) DO NOTHING "
                        + "RETURNING id",
                (resultSet, rowNum) -> resultSet.getObject("id", UUID.class),
                id,
                provider,
                eventId,
                eventType,
                amount,
                payloadSha256,
                receivedAt);
        return !inserted.isEmpty();
    }

    public Optional<WebhookEventRecord> findByProviderAndEventId(String provider, String eventId) {
        List<WebhookEventRecord> rows = jdbcTemplate.query(
                "SELECT id, payload_sha256, outcome FROM payment_webhook_events "
                        + "WHERE provider = ? AND event_id = ?",
                (resultSet, rowNum) -> new WebhookEventRecord(
                        resultSet.getObject("id", UUID.class),
                        resultSet.getString("payload_sha256"),
                        resultSet.getString("outcome")),
                provider,
                eventId);
        return rows.stream().findFirst();
    }

    public int markProcessed(UUID id, UUID orderId, OffsetDateTime processedAt) {
        return jdbcTemplate.update(
                "UPDATE payment_webhook_events SET order_id = ?, outcome = 'PROCESSED', processed_at = ? "
                        + "WHERE id = ?",
                orderId,
                processedAt,
                id);
    }
}
