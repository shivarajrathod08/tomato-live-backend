package com.tomatolive.order.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotBlank;
import java.util.Set;

@JsonIgnoreProperties(ignoreUnknown = true)
public record UpdateOrderStatusRequest(
        @NotBlank(message = "must not be blank")
        String status) {

    public static final Set<String> VALID_STATUSES = Set.of(
            "PLACED", "ACCEPTED", "READY", "PICKED_UP", "DELIVERED", "CANCELLED");

    @AssertTrue(message = "must be a valid order status")
    public boolean isValidStatus() {
        return status == null || status.isBlank() || VALID_STATUSES.contains(status);
    }
}
