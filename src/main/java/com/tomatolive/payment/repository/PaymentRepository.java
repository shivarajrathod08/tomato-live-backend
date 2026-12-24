package com.tomatolive.payment.repository;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class PaymentRepository {

    private final JdbcTemplate jdbcTemplate;

    public PaymentRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public boolean insertIfNoConflict(
            UUID id,
            UUID orderId,
            String provider,
            String providerReference,
            BigDecimal amount,
            String currency,
            String status,
            OffsetDateTime timestamp) {
        List<UUID> inserted = jdbcTemplate.query(
                "INSERT INTO payments "
                        + "(id, order_id, provider, provider_reference, amount, currency, status, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) "
                        + "ON CONFLICT DO NOTHING "
                        + "RETURNING id",
                (resultSet, rowNum) -> resultSet.getObject("id", UUID.class),
                id,
                orderId,
                provider,
                providerReference,
                amount,
                currency,
                status,
                timestamp,
                timestamp);
        return !inserted.isEmpty();
    }
}
