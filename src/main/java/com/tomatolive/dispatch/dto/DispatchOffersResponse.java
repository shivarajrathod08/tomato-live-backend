package com.tomatolive.dispatch.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;
import java.util.UUID;

public record DispatchOffersResponse(List<DispatchOfferItem> offers) {

    public record DispatchOfferItem(
            @JsonProperty("offer_id") UUID offerId,
            @JsonProperty("order_id") UUID orderId) {
    }
}
