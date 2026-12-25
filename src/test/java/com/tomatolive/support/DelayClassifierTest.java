package com.tomatolive.support;

import static org.assertj.core.api.Assertions.assertThat;

import com.tomatolive.support.dto.DelayReason;
import com.tomatolive.support.repository.SupportFacts.DispatchSupportFacts;
import com.tomatolive.support.repository.SupportFacts.OrderSupportFacts;
import com.tomatolive.support.repository.SupportFacts.RiderSupportFacts;
import com.tomatolive.support.service.DelayClassifier;
import com.tomatolive.support.service.DelayClassifier.DelayClassification;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class DelayClassifierTest {

    private static final Instant NOW = Instant.parse("2026-12-25T12:00:00Z");
    private static final UUID ORDER_ID = UUID.randomUUID();
    private static final UUID CUSTOMER_ID = UUID.randomUUID();
    private static final UUID RIDER_ID = UUID.randomUUID();
    private final DelayClassifier classifier = new DelayClassifier();

    @Test
    void returnsInsufficientDataWhenOrderFactsOrTimingAreMissing() {
        assertThat(classifier.classify(null, null, null, NOW).reason()).isEqualTo(DelayReason.INSUFFICIENT_DATA);

        OrderSupportFacts noTiming = new OrderSupportFacts(
                ORDER_ID, CUSTOMER_ID, "READY", "SUCCEEDED", null, null, 17.40, 78.50, 17.42, 78.52);
        assertThat(classifier.classify(noTiming, RiderSupportFacts.unassigned(), emptyDispatch(), NOW).reason())
                .isEqualTo(DelayReason.INSUFFICIENT_DATA);
    }

    @Test
    void classifiesPendingAndFailedPaymentBeforeOtherReasons() {
        OrderSupportFacts pending = order("PLACED", "PENDING", NOW.minusSeconds(300));
        assertThat(classifier.classify(pending, RiderSupportFacts.unassigned(), emptyDispatch(), NOW).reason())
                .isEqualTo(DelayReason.PAYMENT_PENDING);

        OrderSupportFacts failed = order("PLACED", "FAILED", NOW.minusSeconds(300));
        assertThat(classifier.classify(failed, RiderSupportFacts.unassigned(), emptyDispatch(), NOW).reason())
                .isEqualTo(DelayReason.PAYMENT_PENDING);
    }

    @Test
    void classifiesStaleOrMissingRiderLocationOnAssignedActiveOrder() {
        OrderSupportFacts pickedUp = order("PICKED_UP", "SUCCEEDED", NOW.minusSeconds(180));
        RiderSupportFacts stale = new RiderSupportFacts(
                true, RIDER_ID, "ACTIVE", NOW.minusSeconds(200), 17.40, 78.50, NOW.minusSeconds(61));
        DelayClassification staleResult = classifier.classify(pickedUp, stale, emptyDispatch(), NOW);
        assertThat(staleResult.reason()).isEqualTo(DelayReason.RIDER_LOCATION_STALE);
        assertThat(staleResult.evidence()).anyMatch(line -> line.contains("61 seconds ago"));

        RiderSupportFacts missingPing = new RiderSupportFacts(
                true, RIDER_ID, "ACTIVE", NOW.minusSeconds(200), null, null, null);
        assertThat(classifier.classify(pickedUp, missingPing, emptyDispatch(), NOW).reason())
                .isEqualTo(DelayReason.RIDER_LOCATION_STALE);
    }

    @Test
    void classifiesDispatchRetriesWhenUnassignedAndOffersExpiredOrRejected() {
        OrderSupportFacts ready = order("READY", "SUCCEEDED", NOW.minusSeconds(300));
        DispatchSupportFacts retried = new DispatchSupportFacts(
                2, 1, 0, 0, 1, "PENDING", NOW.minusSeconds(20), NOW.plusSeconds(10), null);
        DelayClassification result = classifier.classify(ready, RiderSupportFacts.unassigned(), retried, NOW);
        assertThat(result.reason()).isEqualTo(DelayReason.DISPATCH_RETRIES);
        assertThat(result.evidence()).anyMatch(line -> line.contains("1 expired"));
    }

    @Test
    void classifiesNoRiderAssignedAfterTwoMinutesReadyPaid() {
        OrderSupportFacts readyLate = order("READY", "SUCCEEDED", NOW.minusSeconds(120));
        assertThat(classifier.classify(readyLate, RiderSupportFacts.unassigned(), emptyDispatch(), NOW).reason())
                .isEqualTo(DelayReason.NO_RIDER_ASSIGNED);

        OrderSupportFacts readyFresh = order("READY", "SUCCEEDED", NOW.minusSeconds(30));
        assertThat(classifier.classify(readyFresh, RiderSupportFacts.unassigned(), emptyDispatch(), NOW).reason())
                .isEqualTo(DelayReason.NO_DELAY_DETECTED);
    }

    @Test
    void classifiesRestaurantPreparationDelayAfterTwentyMinutes() {
        OrderSupportFacts acceptedLate = order("ACCEPTED", "SUCCEEDED", NOW.minusSeconds(1200));
        assertThat(classifier.classify(acceptedLate, RiderSupportFacts.unassigned(), emptyDispatch(), NOW).reason())
                .isEqualTo(DelayReason.RESTAURANT_PREPARATION_DELAY);

        OrderSupportFacts acceptedNormal = order("ACCEPTED", "SUCCEEDED", NOW.minusSeconds(300));
        assertThat(classifier.classify(acceptedNormal, RiderSupportFacts.unassigned(), emptyDispatch(), NOW).reason())
                .isEqualTo(DelayReason.NO_DELAY_DETECTED);
    }

    @Test
    void classifiesTerminalAndHealthyFreshTrackedOrdersAsNoDelayDetected() {
        OrderSupportFacts delivered = order("DELIVERED", "SUCCEEDED", NOW.minusSeconds(3600));
        assertThat(classifier.classify(delivered, RiderSupportFacts.unassigned(), emptyDispatch(), NOW).reason())
                .isEqualTo(DelayReason.NO_DELAY_DETECTED);

        OrderSupportFacts pickedUp = order("PICKED_UP", "SUCCEEDED", NOW.minusSeconds(180));
        RiderSupportFacts fresh = new RiderSupportFacts(
                true, RIDER_ID, "ACTIVE", NOW.minusSeconds(200), 17.40, 78.50, NOW.minusSeconds(15));
        assertThat(classifier.classify(pickedUp, fresh, emptyDispatch(), NOW).reason())
                .isEqualTo(DelayReason.NO_DELAY_DETECTED);
    }

    private OrderSupportFacts order(String status, String paymentStatus, Instant changedAt) {
        return new OrderSupportFacts(
                ORDER_ID, CUSTOMER_ID, status, paymentStatus, changedAt.minusSeconds(60), changedAt,
                17.40, 78.50, 17.42, 78.52);
    }

    private DispatchSupportFacts emptyDispatch() {
        return new DispatchSupportFacts(0, 0, 0, 0, 0, null, null, null, null);
    }
}
