package com.tomatolive.order.repository;

import java.math.BigDecimal;
import java.util.UUID;

public record OrderItemRecord(
        UUID id,
        UUID orderId,
        String itemName,
        int quantity,
        BigDecimal unitPrice,
        BigDecimal lineTotal) {
}
