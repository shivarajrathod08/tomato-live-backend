package com.tomatolive.order.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import jakarta.validation.Valid;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.UUID;

@JsonIgnoreProperties(ignoreUnknown = true)
public record CreateOrderRequest(
        @NotNull(message = "must not be null")
        UUID restaurantId,
        @NotNull(message = "must not be null")
        @DecimalMin(value = "-90.0", message = "must be between -90 and 90")
        @DecimalMax(value = "90.0", message = "must be between -90 and 90")
        Double deliveryLatitude,
        @NotNull(message = "must not be null")
        @DecimalMin(value = "-180.0", message = "must be between -180 and 180")
        @DecimalMax(value = "180.0", message = "must be between -180 and 180")
        Double deliveryLongitude,
        @NotEmpty(message = "must not be empty")
        @Size(max = 50, message = "must not exceed 50 items")
        @Valid
        List<CreateOrderItemRequest> items) {

    @AssertTrue(message = "deliveryLatitude must be finite")
    public boolean isDeliveryLatitudeFinite() {
        return deliveryLatitude == null || Double.isFinite(deliveryLatitude);
    }

    @AssertTrue(message = "deliveryLongitude must be finite")
    public boolean isDeliveryLongitudeFinite() {
        return deliveryLongitude == null || Double.isFinite(deliveryLongitude);
    }
}
