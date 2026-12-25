package com.tomatolive.dispatch.service;

import com.tomatolive.auth.security.AuthenticatedPrincipal;
import com.tomatolive.dispatch.dto.AcceptOfferResponse;
import com.tomatolive.dispatch.dto.DispatchOffersResponse;
import com.tomatolive.dispatch.repository.DispatchRepository;
import com.tomatolive.dispatch.repository.DispatchRepository.EligibleRider;
import com.tomatolive.dispatch.repository.DispatchRepository.ExpiredOfferCandidate;
import com.tomatolive.dispatch.repository.DispatchRepository.OfferSnapshot;
import com.tomatolive.dispatch.repository.DispatchRepository.OrderDispatchSnapshot;
import com.tomatolive.order.service.OrderTrackingBroadcaster;
import com.tomatolive.rider.repository.RiderRepository;
import com.tomatolive.rider.service.RiderStateService;
import com.tomatolive.shared.exception.ApiException;
import com.tomatolive.shared.messaging.StreamEventMessage;
import com.tomatolive.shared.messaging.StreamEventRecord;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class DispatchService {

    private static final Logger LOGGER = LoggerFactory.getLogger(DispatchService.class);
    private static final String AGGREGATE_TYPE_ORDER = "ORDER";
    private static final String EVENT_READY_FOR_DISPATCH = "ORDER_READY_FOR_DISPATCH";
    private static final String STATUS_READY = "READY";
    private static final String PAYMENT_SUCCEEDED = "SUCCEEDED";
    private static final String OFFER_PENDING = "PENDING";
    private static final String OFFER_ACCEPTED = "ACCEPTED";
    private static final String OFFER_REJECTED = "REJECTED";
    private static final String OFFER_EXPIRED = "EXPIRED";
    private static final Duration OFFER_TTL = Duration.ofSeconds(30);
    public static final int DEFAULT_EXPIRY_BATCH_SIZE = 100;

    private final DispatchRepository dispatchRepository;
    private final RiderRepository riderRepository;
    private final OrderTrackingBroadcaster orderTrackingBroadcaster;
    private final TransactionTemplate transactionTemplate;
    private final Clock clock;
    private final double maxRadiusMeters;

    public DispatchService(
            DispatchRepository dispatchRepository,
            RiderRepository riderRepository,
            OrderTrackingBroadcaster orderTrackingBroadcaster,
            PlatformTransactionManager transactionManager,
            Clock clock,
            @Value("${tomato.dispatch.max-radius-meters:10000}") double maxRadiusMeters) {
        if (!Double.isFinite(maxRadiusMeters) || maxRadiusMeters <= 0) {
            throw new IllegalArgumentException("tomato.dispatch.max-radius-meters must be finite and positive.");
        }
        this.dispatchRepository = dispatchRepository;
        this.riderRepository = riderRepository;
        this.orderTrackingBroadcaster = orderTrackingBroadcaster;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.clock = clock;
        this.maxRadiusMeters = maxRadiusMeters;
    }

    public void handleStreamEvent(StreamEventRecord record) {
        if (record == null) {
            throw new IllegalArgumentException("StreamEventRecord must not be null.");
        }
        StreamEventMessage message = record.message();
        if (AGGREGATE_TYPE_ORDER.equals(message.aggregateType())
                && EVENT_READY_FOR_DISPATCH.equals(message.eventType())) {
            dispatchOrder(message.aggregateId());
        }
    }

    public boolean dispatchOrder(UUID orderId) {
        if (orderId == null) {
            throw new IllegalArgumentException("orderId must not be null.");
        }
        Boolean dispatched = transactionTemplate.execute(status -> {
            Optional<OrderDispatchSnapshot> orderOpt = dispatchRepository.lockOrderForDispatch(orderId);
            if (orderOpt.isEmpty()) {
                return false;
            }
            OrderDispatchSnapshot order = orderOpt.get();
            if (!STATUS_READY.equals(order.status()) || !PAYMENT_SUCCEEDED.equals(order.paymentStatus())) {
                return false;
            }
            if (dispatchRepository.hasActiveAssignmentOrPendingOffer(order.id())) {
                return false;
            }

            Instant now = clock.instant();
            OffsetDateTime nowUtc = DispatchRepository.toUtc(now);
            OffsetDateTime onlineSince = DispatchRepository.toUtc(now.minus(RiderStateService.ONLINE_THRESHOLD));
            Optional<EligibleRider> candidateOpt = dispatchRepository.lockNearestEligibleRider(
                    order.id(),
                    order.restaurantLatitude(),
                    order.restaurantLongitude(),
                    maxRadiusMeters,
                    onlineSince,
                    nowUtc);
            if (candidateOpt.isEmpty()) {
                return false;
            }

            EligibleRider candidate = candidateOpt.get();
            if (!dispatchRepository.incrementReservedOffers(candidate.riderId())) {
                throw new IllegalStateException("Failed to reserve rider offer capacity.");
            }
            BigDecimal distanceMeters = BigDecimal.valueOf(candidate.distanceMeters())
                    .setScale(2, RoundingMode.HALF_UP);
            OffsetDateTime expiresAt = DispatchRepository.toUtc(now.plus(OFFER_TTL));
            dispatchRepository.insertPendingOffer(
                    UUID.randomUUID(),
                    order.id(),
                    candidate.riderId(),
                    distanceMeters,
                    nowUtc,
                    expiresAt);
            return true;
        });
        return Boolean.TRUE.equals(dispatched);
    }

    public DispatchOffersResponse listOffers(AuthenticatedPrincipal principal, UUID riderId) {
        verifyRiderOwnership(principal.userId(), riderId);
        OffsetDateTime nowUtc = DispatchRepository.toUtc(clock.instant());
        return new DispatchOffersResponse(
                dispatchRepository.findUnexpiredPendingOffersByRiderId(riderId, nowUtc));
    }

    public AcceptOfferResponse acceptOffer(AuthenticatedPrincipal principal, UUID riderId, UUID offerId) {
        verifyRiderOwnership(principal.userId(), riderId);
        UUID orderId = dispatchRepository.findOrderIdByOfferId(offerId)
                .orElseThrow(this::offerNotFound);

        return transactionTemplate.execute(status -> {
            dispatchRepository.lockOrderRow(orderId);
            OfferSnapshot offer = dispatchRepository.lockOfferById(offerId)
                    .orElseThrow(this::offerNotFound);
            if (!offer.riderId().equals(riderId)) {
                throw forbidden();
            }

            Instant now = clock.instant();
            if (OFFER_EXPIRED.equals(offer.status())) {
                throw offerExpired();
            }
            if (!OFFER_PENDING.equals(offer.status())) {
                throw offerNotPending();
            }
            if (!offer.expiresAt().isAfter(now)) {
                throw offerExpired();
            }

            dispatchRepository.lockRiderRow(riderId);
            OffsetDateTime nowUtc = DispatchRepository.toUtc(now);
            if (!dispatchRepository.markOfferAccepted(offerId, riderId, nowUtc)) {
                throw offerExpired();
            }
            dispatchRepository.insertActiveAssignment(
                    UUID.randomUUID(),
                    offer.orderId(),
                    riderId,
                    offerId,
                    nowUtc);
            if (!dispatchRepository.promoteReservationToAssignment(riderId)) {
                throw new IllegalStateException("Failed to convert rider reservation to active assignment.");
            }
            orderTrackingBroadcaster.publishAfterCommit(offer.orderId());
            return new AcceptOfferResponse(offer.id(), offer.orderId(), riderId, OFFER_ACCEPTED);
        });
    }

    public void rejectOffer(UUID riderId, UUID offerId) {
        UUID orderId = dispatchRepository.findOrderIdByOfferId(offerId)
                .orElseThrow(this::offerNotFound);

        Boolean released = transactionTemplate.execute(status -> {
            dispatchRepository.lockOrderRow(orderId);
            OfferSnapshot offer = dispatchRepository.lockOfferById(offerId)
                    .orElseThrow(this::offerNotFound);
            if (!offer.riderId().equals(riderId)) {
                throw forbidden();
            }
            if (!OFFER_PENDING.equals(offer.status())) {
                throw offerNotPending();
            }

            Instant now = clock.instant();
            OffsetDateTime nowUtc = DispatchRepository.toUtc(now);
            String targetStatus = offer.expiresAt().isAfter(now) ? OFFER_REJECTED : OFFER_EXPIRED;
            dispatchRepository.lockRiderRow(riderId);
            if (!dispatchRepository.markOfferReleased(offerId, riderId, targetStatus, nowUtc)) {
                return false;
            }
            if (!dispatchRepository.decrementReservedOffers(riderId)) {
                throw new IllegalStateException("Failed to release rider offer reservation.");
            }
            dispatchRepository.requeueDispatchOutbox(orderId, nowUtc);
            return true;
        });

        if (Boolean.TRUE.equals(released)) {
            dispatchOrder(orderId);
        }
    }

    public int recoverUndispatchedOrders(int batchSize) {
        if (batchSize <= 0) {
            throw new IllegalArgumentException("batchSize must be positive.");
        }
        Instant now = clock.instant();
        OffsetDateTime nowUtc = DispatchRepository.toUtc(now);
        OffsetDateTime onlineSince = DispatchRepository.toUtc(now.minus(RiderStateService.ONLINE_THRESHOLD));
        List<UUID> candidates = dispatchRepository.findRecoverableReadyOrderIds(
                maxRadiusMeters, onlineSince, nowUtc, batchSize);
        int dispatchedCount = 0;
        for (UUID orderId : candidates) {
            try {
                if (dispatchOrder(orderId)) {
                    dispatchedCount++;
                }
            } catch (RuntimeException exception) {
                LOGGER.warn("Dispatch recovery failed for order {} with {}",
                        orderId, exception.getClass().getSimpleName());
            }
        }
        return dispatchedCount;
    }

    public int expirePendingOffers() {
        return expirePendingOffers(DEFAULT_EXPIRY_BATCH_SIZE);
    }

    public int expirePendingOffers(int batchSize) {
        if (batchSize <= 0) {
            throw new IllegalArgumentException("batchSize must be positive.");
        }
        OffsetDateTime scanTime = DispatchRepository.toUtc(clock.instant());
        List<ExpiredOfferCandidate> candidates = dispatchRepository.findExpiredPendingOffers(scanTime, batchSize);
        int expiredCount = 0;

        for (ExpiredOfferCandidate candidate : candidates) {
            Boolean expired = transactionTemplate.execute(status -> {
                dispatchRepository.lockOrderRow(candidate.orderId());
                Optional<OfferSnapshot> offerOpt = dispatchRepository.lockOfferById(candidate.offerId());
                if (offerOpt.isEmpty()) {
                    return false;
                }
                OfferSnapshot offer = offerOpt.get();
                Instant now = clock.instant();
                OffsetDateTime nowUtc = DispatchRepository.toUtc(now);
                if (!OFFER_PENDING.equals(offer.status()) || offer.expiresAt().isAfter(now)) {
                    return false;
                }

                dispatchRepository.lockRiderRow(offer.riderId());
                if (!dispatchRepository.markExpiredOffer(offer.id(), offer.riderId(), nowUtc)) {
                    return false;
                }
                if (!dispatchRepository.decrementReservedOffers(offer.riderId())) {
                    throw new IllegalStateException("Failed to release expired offer reservation.");
                }
                dispatchRepository.requeueDispatchOutbox(candidate.orderId(), nowUtc);
                return true;
            });

            if (Boolean.TRUE.equals(expired)) {
                expiredCount++;
                dispatchOrder(candidate.orderId());
            }
        }
        return expiredCount;
    }

    private void verifyRiderOwnership(UUID userId, UUID riderId) {
        UUID ownRiderId = riderRepository.findIdByUserId(userId)
                .orElseThrow(this::riderNotFound);
        if (!ownRiderId.equals(riderId)) {
            if (riderRepository.existsById(riderId)) {
                throw forbidden();
            }
            throw riderNotFound();
        }
    }

    private ApiException riderNotFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "RIDER_NOT_FOUND", "Rider profile not found.");
    }

    private ApiException offerNotFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "OFFER_NOT_FOUND", "Offer not found.");
    }

    private ApiException offerExpired() {
        return new ApiException(HttpStatus.CONFLICT, "OFFER_EXPIRED", "Offer has expired.");
    }

    private ApiException offerNotPending() {
        return new ApiException(HttpStatus.CONFLICT, "OFFER_NOT_PENDING", "Offer is no longer pending.");
    }

    private ApiException forbidden() {
        return new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Access denied.");
    }
}
