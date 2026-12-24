package com.tomatolive.rider.service;

import com.tomatolive.auth.security.AuthenticatedPrincipal;
import com.tomatolive.order.service.OrderTrackingBroadcaster;
import com.tomatolive.rider.dto.RiderLocationRequest;
import com.tomatolive.rider.dto.RiderStatusResponse;
import com.tomatolive.rider.dto.UpdateRiderAvailabilityRequest;
import com.tomatolive.rider.dto.UpdateRiderLocationRequest;
import com.tomatolive.rider.repository.RiderRepository;
import com.tomatolive.rider.repository.RiderStateSnapshot;
import com.tomatolive.shared.exception.ApiException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

@Service
public class RiderStateService {

    public static final Duration ONLINE_THRESHOLD = Duration.ofSeconds(60);

    private final RiderRepository riderRepository;
    private final OrderTrackingBroadcaster orderTrackingBroadcaster;
    private final Clock clock;

    public RiderStateService(
            RiderRepository riderRepository,
            OrderTrackingBroadcaster orderTrackingBroadcaster,
            Clock clock) {
        this.riderRepository = riderRepository;
        this.orderTrackingBroadcaster = orderTrackingBroadcaster;
        this.clock = clock;
    }

    public RiderStatusResponse updateAvailability(
            AuthenticatedPrincipal principal,
            UpdateRiderAvailabilityRequest request) {
        RiderStateSnapshot snapshot = riderRepository.updateAvailabilityByUserId(
                        principal.userId(), request.available())
                .orElseThrow(this::riderNotFound);
        return toResponse(snapshot, clock.instant());
    }

    public RiderStatusResponse updateLocation(
            AuthenticatedPrincipal principal,
            UpdateRiderLocationRequest request) {
        Instant now = clock.instant();
        OffsetDateTime timestamp = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
        RiderStateSnapshot snapshot = riderRepository.updateLocationByUserId(
                        principal.userId(), request.latitude(), request.longitude(), timestamp)
                .orElseThrow(this::riderNotFound);
        orderTrackingBroadcaster.publishRiderLocationAfterCommit(snapshot.riderId());
        return toResponse(snapshot, now);
    }

    public RiderStatusResponse updateLocationById(
            AuthenticatedPrincipal principal,
            UUID riderId,
            RiderLocationRequest request) {
        Instant now = clock.instant();
        OffsetDateTime timestamp = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
        return riderRepository.updateLocationByIdAndUserId(
                        riderId, principal.userId(), request.lat(), request.lng(), timestamp)
                .map(snapshot -> {
                    orderTrackingBroadcaster.publishRiderLocationAfterCommit(snapshot.riderId());
                    return toResponse(snapshot, now);
                })
                .orElseThrow(() -> resolveLocationUpdateError(principal.userId(), riderId));
    }

    public static boolean isOnline(Instant locationUpdatedAt, Instant now) {
        if (locationUpdatedAt == null || now == null) {
            return false;
        }
        Duration age = Duration.between(locationUpdatedAt, now);
        return !age.isNegative() && age.compareTo(ONLINE_THRESHOLD) <= 0;
    }

    private RiderStatusResponse toResponse(RiderStateSnapshot snapshot, Instant now) {
        return new RiderStatusResponse(
                snapshot.riderId(),
                snapshot.available(),
                isOnline(snapshot.locationUpdatedAt(), now),
                snapshot.latitude(),
                snapshot.longitude(),
                snapshot.locationUpdatedAt());
    }

    private ApiException resolveLocationUpdateError(UUID userId, UUID targetRiderId) {
        if (riderRepository.findIdByUserId(userId).isEmpty()) {
            return riderNotFound();
        }
        if (riderRepository.existsById(targetRiderId)) {
            return new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Access denied.");
        }
        return riderNotFound();
    }

    private ApiException riderNotFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "RIDER_NOT_FOUND", "Rider profile not found.");
    }
}
