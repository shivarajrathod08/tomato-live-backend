package com.tomatolive.rider.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;

@JsonIgnoreProperties(ignoreUnknown = true)
public record RiderLocationRequest(
        @NotNull(message = "must not be null")
        @DecimalMin(value = "-90.0", message = "must be between -90 and 90")
        @DecimalMax(value = "90.0", message = "must be between -90 and 90")
        Double lat,
        @NotNull(message = "must not be null")
        @DecimalMin(value = "-180.0", message = "must be between -180 and 180")
        @DecimalMax(value = "180.0", message = "must be between -180 and 180")
        Double lng) {

    @AssertTrue(message = "lat must be finite")
    public boolean isLatFinite() {
        return lat == null || Double.isFinite(lat);
    }

    @AssertTrue(message = "lng must be finite")
    public boolean isLngFinite() {
        return lng == null || Double.isFinite(lng);
    }
}
