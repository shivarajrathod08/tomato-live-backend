package com.tomatolive.rider.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import jakarta.validation.constraints.NotNull;

@JsonIgnoreProperties(ignoreUnknown = true)
public record UpdateRiderAvailabilityRequest(
        @NotNull(message = "must not be null")
        Boolean available) {
}
