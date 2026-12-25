package com.tomatolive.support.tools;

import com.tomatolive.order.service.EtaCalculator.EtaEstimate;
import com.tomatolive.rider.service.RiderStateService;
import com.tomatolive.support.dto.DelayReason;
import com.tomatolive.support.repository.SupportFacts.DispatchSupportFacts;
import com.tomatolive.support.repository.SupportFacts.OrderSupportFacts;
import com.tomatolive.support.repository.SupportFacts.RiderSupportFacts;
import com.tomatolive.support.service.DelayClassifier.DelayClassification;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public class OrderSupportTools {

    public static final String TOOL_ORDER_INFO = "getOrderInformation";
    public static final String TOOL_RIDER_LOCATION = "getRiderAssignmentAndLocation";
    public static final String TOOL_DISPATCH_INFO = "getDispatchInformation";
    public static final String TOOL_DELAY_FACTS = "getDelayClassificationFacts";

    private final OrderSupportFacts order;
    private final RiderSupportFacts rider;
    private final DispatchSupportFacts dispatch;
    private final DelayClassification classification;
    private final EtaEstimate etaEstimate;
    private final Instant now;

    public OrderSupportTools(
            OrderSupportFacts order,
            RiderSupportFacts rider,
            DispatchSupportFacts dispatch,
            DelayClassification classification,
            EtaEstimate etaEstimate,
            Instant now) {
        this.order = order;
        this.rider = rider;
        this.dispatch = dispatch;
        this.classification = classification;
        this.etaEstimate = etaEstimate == null ? EtaEstimate.unavailable() : etaEstimate;
        this.now = now;
    }

    public static List<Map<String, Object>> functionDeclarations() {
        return List.of(
                declaration(
                        TOOL_ORDER_INFO,
                        "Returns verified order status, payment status, creation timestamp, last status change timestamp, and elapsed seconds in the current state."),
                declaration(
                        TOOL_RIDER_LOCATION,
                        "Returns verified rider assignment status and latest known location. Coordinates are omitted when missing or stale (older than 60 seconds)."),
                declaration(
                        TOOL_DISPATCH_INFO,
                        "Returns verified dispatch offer counts, retry status, and latest offer timestamps."),
                declaration(
                        TOOL_DELAY_FACTS,
                        "Returns the deterministic backend delay classification, supporting evidence, etaAvailable, and deterministic etaMinutes when available (straight-line distance estimate without traffic or prep time)."));
    }

    public Object invoke(String toolName) {
        return switch (toolName) {
            case TOOL_ORDER_INFO -> getOrderInformation();
            case TOOL_RIDER_LOCATION -> getRiderAssignmentAndLocation();
            case TOOL_DISPATCH_INFO -> getDispatchInformation();
            case TOOL_DELAY_FACTS -> getDelayClassificationFacts();
            default -> Map.of("error", "Unknown tool requested.");
        };
    }

    public OrderToolResult getOrderInformation() {
        return new OrderToolResult(
                order.orderId(),
                order.status(),
                order.paymentStatus(),
                order.createdAt(),
                order.lastStatusChangedAt(),
                classification.secondsInCurrentState());
    }

    public RiderToolResult getRiderAssignmentAndLocation() {
        if (rider == null || !rider.riderAssigned()) {
            return new RiderToolResult(false, null, null, null, false, false, null, null, null, null);
        }
        Instant pingAt = rider.locationUpdatedAt();
        boolean hasPing = pingAt != null && rider.latitude() != null && rider.longitude() != null;
        boolean fresh = hasPing && RiderStateService.isOnline(pingAt, now);
        Long ageSeconds = pingAt == null ? null : nonNegativeSeconds(pingAt, now);
        return new RiderToolResult(
                true,
                rider.riderId(),
                rider.assignmentStatus(),
                rider.assignedAt(),
                fresh,
                !fresh,
                fresh ? rider.latitude() : null,
                fresh ? rider.longitude() : null,
                pingAt,
                ageSeconds);
    }

    public DispatchToolResult getDispatchInformation() {
        if (dispatch == null) {
            return new DispatchToolResult(0, 0, 0, 0, 0, false, null, null, null, null);
        }
        return new DispatchToolResult(
                dispatch.totalOffers(),
                dispatch.pendingOffers(),
                dispatch.acceptedOffers(),
                dispatch.rejectedOffers(),
                dispatch.expiredOffers(),
                dispatch.hasRetried(),
                dispatch.latestOfferStatus(),
                dispatch.latestOfferCreatedAt(),
                dispatch.latestOfferExpiresAt(),
                dispatch.latestOfferRespondedAt());
    }

    public DelayClassificationToolResult getDelayClassificationFacts() {
        return new DelayClassificationToolResult(
                classification.reason(),
                classification.evidence(),
                classification.secondsInCurrentState(),
                etaEstimate.available(),
                etaEstimate.etaMinutes());
    }

    private static Map<String, Object> declaration(String name, String description) {
        return Map.of(
                "name", name,
                "description", description,
                "parameters", Map.of(
                        "type", "OBJECT",
                        "properties", Map.of()));
    }

    private static Long nonNegativeSeconds(Instant start, Instant end) {
        Duration elapsed = Duration.between(start, end);
        return elapsed.isNegative() ? null : elapsed.toSeconds();
    }

    public record OrderToolResult(
            UUID orderId,
            String status,
            String paymentStatus,
            Instant createdAt,
            Instant lastStatusChangedAt,
            Long secondsInCurrentState) {
    }

    public record RiderToolResult(
            boolean riderAssigned,
            UUID riderId,
            String assignmentStatus,
            Instant assignedAt,
            boolean locationAvailable,
            boolean locationStale,
            Double latitude,
            Double longitude,
            Instant lastLocationPingAt,
            Long locationAgeSeconds) {
    }

    public record DispatchToolResult(
            int totalOffers,
            int pendingOffers,
            int acceptedOffers,
            int rejectedOffers,
            int expiredOffers,
            boolean hasRetried,
            String latestOfferStatus,
            Instant latestOfferCreatedAt,
            Instant latestOfferExpiresAt,
            Instant latestOfferRespondedAt) {
    }

    public record DelayClassificationToolResult(
            DelayReason delayReason,
            List<String> evidence,
            Long secondsInCurrentState,
            boolean etaAvailable,
            Integer etaMinutes) {
    }
}
