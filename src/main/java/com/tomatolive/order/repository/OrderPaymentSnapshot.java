package com.tomatolive.order.repository;

import java.math.BigDecimal;
import java.util.UUID;

public record OrderPaymentSnapshot(
        UUID id,
        BigDecimal totalAmount,
        String currency,
        String paymentStatus) {
}
