package com.tomatolive.order.repository;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.UUID;

public record OrderRecord(
        UUID id,
        UUID customerId,
        UUID restaurantId,
        String status,
        String paymentStatus,
        BigDecimal totalAmount,
        double deliveryLatitude,
        double deliveryLongitude,
        String idempotencyKey,
        String requestFingerprint,
        String responseSnapshot,
        OffsetDateTime createdAt,
        OffsetDateTime updatedAt) {
}
