package com.tomatolive.order.dto;

import com.fasterxml.jackson.annotation.JsonFormat;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record OrderResponse(
        UUID id,
        UUID customerId,
        UUID restaurantId,
        String status,
        String paymentStatus,
        BigDecimal total,
        double deliveryLatitude,
        double deliveryLongitude,
        List<OrderItemResponse> items,
        @JsonFormat(shape = JsonFormat.Shape.STRING)
        Instant createdAt) {
}
