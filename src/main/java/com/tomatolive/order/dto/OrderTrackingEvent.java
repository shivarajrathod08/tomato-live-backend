package com.tomatolive.order.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;
import java.util.UUID;

public record OrderTrackingEvent(
        @JsonProperty("order_id") UUID orderId,
        String status,
        @JsonProperty("rider_id") UUID riderId,
        @JsonProperty("rider_lat") Double riderLat,
        @JsonProperty("rider_lng") Double riderLng,
        @JsonProperty("location_updated_at") Instant locationUpdatedAt,
        @JsonProperty("eta_minutes") Integer etaMinutes,
        @JsonProperty("eta_available") boolean etaAvailable) {
}
