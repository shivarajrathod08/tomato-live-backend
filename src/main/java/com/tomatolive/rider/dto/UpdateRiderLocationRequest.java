package com.tomatolive.rider.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;

@JsonIgnoreProperties(ignoreUnknown = true)
public record UpdateRiderLocationRequest(
        @NotNull(message = "must not be null")
        @DecimalMin(value = "-90.0", message = "must be between -90 and 90")
        @DecimalMax(value = "90.0", message = "must be between -90 and 90")
        Double latitude,
        @NotNull(message = "must not be null")
        @DecimalMin(value = "-180.0", message = "must be between -180 and 180")
        @DecimalMax(value = "180.0", message = "must be between -180 and 180")
        Double longitude) {

    @AssertTrue(message = "latitude must be finite")
    public boolean isLatitudeFinite() {
        return latitude == null || Double.isFinite(latitude);
    }

    @AssertTrue(message = "longitude must be finite")
    public boolean isLongitudeFinite() {
        return longitude == null || Double.isFinite(longitude);
    }
}
