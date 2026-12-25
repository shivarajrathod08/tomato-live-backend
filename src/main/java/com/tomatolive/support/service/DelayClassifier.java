package com.tomatolive.support.service;

import com.tomatolive.rider.service.RiderStateService;
import com.tomatolive.support.dto.DelayReason;
import com.tomatolive.support.repository.SupportFacts.DispatchSupportFacts;
import com.tomatolive.support.repository.SupportFacts.OrderSupportFacts;
import com.tomatolive.support.repository.SupportFacts.RiderSupportFacts;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Component;

@Component
public class DelayClassifier {

    public static final Duration NO_RIDER_DELAY_THRESHOLD = Duration.ofMinutes(2);
    public static final Duration RESTAURANT_PREP_DELAY_THRESHOLD = Duration.ofMinutes(20);

    public DelayClassification classify(
            OrderSupportFacts order,
            RiderSupportFacts rider,
            DispatchSupportFacts dispatch,
            Instant now) {
        if (order == null || now == null) {
            return new DelayClassification(
                    DelayReason.INSUFFICIENT_DATA,
                    List.of("Order facts are unavailable."),
                    null);
        }

        Instant stateStart = order.lastStatusChangedAt() != null ? order.lastStatusChangedAt() : order.createdAt();
        Long secondsInState = computeElapsedSeconds(stateStart, now);
        List<String> evidence = new ArrayList<>();
        evidence.add("Order status is " + order.status() + " and payment status is " + order.paymentStatus() + ".");
        if (secondsInState != null) {
            evidence.add("Time in current state: " + secondsInState + " seconds.");
        }

        if ("CANCELLED".equals(order.status()) || "DELIVERED".equals(order.status())) {
            evidence.add("Order is in terminal status " + order.status() + ".");
            return new DelayClassification(DelayReason.NO_DELAY_DETECTED, List.copyOf(evidence), secondsInState);
        }

        if (!"SUCCEEDED".equals(order.paymentStatus())) {
            evidence.add("Payment has not succeeded yet (" + order.paymentStatus() + ").");
            return new DelayClassification(DelayReason.PAYMENT_PENDING, List.copyOf(evidence), secondsInState);
        }

        boolean activeDeliveryPhase = "READY".equals(order.status()) || "PICKED_UP".equals(order.status());
        if (activeDeliveryPhase && rider != null && rider.riderAssigned()) {
            Instant pingAt = rider.locationUpdatedAt();
            if (pingAt == null) {
                evidence.add("Assigned rider has no recorded location ping.");
                return new DelayClassification(DelayReason.RIDER_LOCATION_STALE, List.copyOf(evidence), secondsInState);
            }
            if (!RiderStateService.isOnline(pingAt, now)) {
                Long pingAgeSeconds = computeElapsedSeconds(pingAt, now);
                evidence.add(pingAgeSeconds == null
                        ? "Assigned rider location timestamp is outside freshness window."
                        : "Assigned rider last pinged " + pingAgeSeconds + " seconds ago (stale threshold: "
                                + RiderStateService.ONLINE_THRESHOLD.toSeconds() + " seconds).");
                return new DelayClassification(DelayReason.RIDER_LOCATION_STALE, List.copyOf(evidence), secondsInState);
            }
        }

        boolean riderAssigned = rider != null && rider.riderAssigned();
        if (!riderAssigned && dispatch != null && dispatch.hasRetried()) {
            evidence.add("Dispatch recorded " + dispatch.totalOffers() + " offer(s): "
                    + dispatch.expiredOffers() + " expired, "
                    + dispatch.rejectedOffers() + " rejected, "
                    + dispatch.pendingOffers() + " pending.");
            return new DelayClassification(DelayReason.DISPATCH_RETRIES, List.copyOf(evidence), secondsInState);
        }

        if ("READY".equals(order.status())
                && !riderAssigned
                && secondsInState != null
                && secondsInState >= NO_RIDER_DELAY_THRESHOLD.toSeconds()) {
            evidence.add("No rider is currently assigned to this READY paid order.");
            return new DelayClassification(DelayReason.NO_RIDER_ASSIGNED, List.copyOf(evidence), secondsInState);
        }

        if (("PLACED".equals(order.status()) || "ACCEPTED".equals(order.status()))
                && secondsInState != null
                && secondsInState >= RESTAURANT_PREP_DELAY_THRESHOLD.toSeconds()) {
            evidence.add("Order has waited at the restaurant for at least "
                    + RESTAURANT_PREP_DELAY_THRESHOLD.toMinutes() + " minutes.");
            return new DelayClassification(DelayReason.RESTAURANT_PREPARATION_DELAY, List.copyOf(evidence), secondsInState);
        }

        if (secondsInState == null) {
            evidence.add("Status timing data is unavailable.");
            return new DelayClassification(DelayReason.INSUFFICIENT_DATA, List.copyOf(evidence), null);
        }

        return new DelayClassification(DelayReason.NO_DELAY_DETECTED, List.copyOf(evidence), secondsInState);
    }

    private static Long computeElapsedSeconds(Instant start, Instant now) {
        if (start == null || now == null) {
            return null;
        }
        Duration elapsed = Duration.between(start, now);
        return elapsed.isNegative() ? null : elapsed.toSeconds();
    }

    public record DelayClassification(
            DelayReason reason,
            List<String> evidence,
            Long secondsInCurrentState) {
    }
}
