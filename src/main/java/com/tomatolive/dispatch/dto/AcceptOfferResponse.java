package com.tomatolive.dispatch.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.UUID;

public record AcceptOfferResponse(
        @JsonProperty("offer_id") UUID offerId,
        @JsonProperty("order_id") UUID orderId,
        @JsonProperty("rider_id") UUID riderId,
        String status) {
}
