package com.tomatolive.support.repository;

import java.time.Instant;
import java.util.UUID;

public final class SupportFacts {

    private SupportFacts() {
    }

    public record OrderSupportFacts(
            UUID orderId,
            UUID customerId,
            String status,
            String paymentStatus,
            Instant createdAt,
            Instant lastStatusChangedAt,
            Double restaurantLatitude,
            Double restaurantLongitude,
            Double deliveryLatitude,
            Double deliveryLongitude) {
    }

    public record RiderSupportFacts(
            boolean riderAssigned,
            UUID riderId,
            String assignmentStatus,
            Instant assignedAt,
            Double latitude,
            Double longitude,
            Instant locationUpdatedAt) {

        public static RiderSupportFacts unassigned() {
            return new RiderSupportFacts(false, null, null, null, null, null, null);
        }
    }

    public record DispatchSupportFacts(
            int totalOffers,
            int pendingOffers,
            int acceptedOffers,
            int rejectedOffers,
            int expiredOffers,
            String latestOfferStatus,
            Instant latestOfferCreatedAt,
            Instant latestOfferExpiresAt,
            Instant latestOfferRespondedAt) {

        public boolean hasRetried() {
            return totalOffers > 1 || rejectedOffers > 0 || expiredOffers > 0;
        }
    }
}
