package com.tomatolive.rider.dto;

import java.time.Instant;
import java.util.UUID;

public record RiderStatusResponse(
        UUID riderId,
        boolean available,
        boolean online,
        Double latitude,
        Double longitude,
        Instant locationUpdatedAt) {
}
