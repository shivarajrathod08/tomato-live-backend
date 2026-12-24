package com.tomatolive.order.repository;

import java.math.BigDecimal;
import java.util.UUID;

public record OrderPaymentSnapshot(
        UUID id,
        UUID restaurantId,
        String status,
        BigDecimal totalAmount,
        String currency,
        String paymentStatus) {
}
