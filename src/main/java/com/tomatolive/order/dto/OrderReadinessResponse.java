package com.tomatolive.order.dto;

import java.util.UUID;

public record OrderReadinessResponse(
        UUID orderId,
        String status,
        String paymentStatus) {
}
