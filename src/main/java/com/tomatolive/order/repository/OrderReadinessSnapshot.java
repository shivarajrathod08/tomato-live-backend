package com.tomatolive.order.repository;

import java.util.UUID;

public record OrderReadinessSnapshot(
        UUID id,
        UUID restaurantId,
        String status,
        String paymentStatus) {
}
