package com.tomatolive.restaurant.controller;

import com.tomatolive.order.repository.MenuItemRepository;
import com.tomatolive.restaurant.dto.MenuItemResponse;
import com.tomatolive.restaurant.dto.RestaurantMenuResponse;
import com.tomatolive.restaurant.repository.RestaurantRepository;
import com.tomatolive.shared.config.OpenApiConfiguration;
import com.tomatolive.shared.exception.ApiException;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/restaurants")
@SecurityRequirement(name = OpenApiConfiguration.BEARER_AUTH_SCHEME)
public class RestaurantMenuController {

    private final RestaurantRepository restaurantRepository;
    private final MenuItemRepository menuItemRepository;

    public RestaurantMenuController(
            RestaurantRepository restaurantRepository,
            MenuItemRepository menuItemRepository) {
        this.restaurantRepository = restaurantRepository;
        this.menuItemRepository = menuItemRepository;
    }

    @GetMapping("/{id}/menu")
    @PreAuthorize("hasAnyRole('CUSTOMER', 'RESTAURANT', 'RIDER', 'ADMIN')")
    public RestaurantMenuResponse getMenu(@PathVariable("id") UUID restaurantId) {
        if (!restaurantRepository.existsById(restaurantId)) {
            throw new ApiException(HttpStatus.NOT_FOUND, "RESTAURANT_NOT_FOUND", "Restaurant not found.");
        }
        List<MenuItemResponse> items = menuItemRepository.findByRestaurantId(restaurantId).stream()
                .map(item -> new MenuItemResponse(item.id(), item.name(), item.price(), item.available()))
                .toList();
        return new RestaurantMenuResponse(restaurantId, items);
    }
}
