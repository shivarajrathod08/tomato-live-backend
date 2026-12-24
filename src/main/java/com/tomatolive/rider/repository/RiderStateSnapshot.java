package com.tomatolive.rider.repository;

import java.time.Instant;
import java.util.UUID;

public record RiderStateSnapshot(
        UUID riderId,
        boolean available,
        Double latitude,
        Double longitude,
        Instant locationUpdatedAt) {
}
