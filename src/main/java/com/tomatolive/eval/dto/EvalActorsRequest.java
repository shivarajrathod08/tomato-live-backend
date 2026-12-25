package com.tomatolive.eval.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.Valid;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

@JsonIgnoreProperties(ignoreUnknown = true)
public record EvalActorsRequest(
        @NotNull(message = "must not be null")
        @Min(value = 0, message = "must be at least 0")
        @Max(value = 100, message = "must be at most 100")
        Integer riders,
        @NotNull(message = "must not be null")
        @Min(value = 0, message = "must be at least 0")
        @Max(value = 50, message = "must be at most 50")
        Integer restaurants,
        @NotNull(message = "must not be null")
        @Min(value = 0, message = "must be at least 0")
        @Max(value = 50, message = "must be at most 50")
        Integer customers,
        @NotNull(message = "must not be null")
        @Valid
        Location near,
        @JsonProperty("rider_capacity")
        @NotNull(message = "must not be null")
        @Min(value = 1, message = "must be between 1 and 2")
        @Max(value = 2, message = "must be between 1 and 2")
        Integer riderCapacity) {

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Location(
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
}
