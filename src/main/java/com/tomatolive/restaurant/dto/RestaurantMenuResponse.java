package com.tomatolive.restaurant.dto;

import java.util.List;
import java.util.UUID;

public record RestaurantMenuResponse(
        UUID restaurantId,
        List<MenuItemResponse> items) {
}
