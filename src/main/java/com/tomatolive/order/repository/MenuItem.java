package com.tomatolive.order.repository;

import java.math.BigDecimal;
import java.util.UUID;

public record MenuItem(
        UUID id,
        UUID restaurantId,
        String name,
        BigDecimal price,
        boolean available) {
}
