package com.tomatolive.load;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;

public final class DispatchLoadReportCalculator {

    private DispatchLoadReportCalculator() {
    }

    public static long percentileNearestRank(List<Long> samples, double percentile) {
        if (samples == null || samples.isEmpty()) {
            return 0L;
        }
        if (!Double.isFinite(percentile) || percentile <= 0.0 || percentile > 100.0) {
            throw new IllegalArgumentException("percentile must be in (0, 100].");
        }
        List<Long> sorted = new ArrayList<>(samples);
        Collections.sort(sorted);
        int rank = (int) Math.ceil((percentile / 100.0) * sorted.size());
        int index = Math.max(0, Math.min(sorted.size() - 1, rank - 1));
        return sorted.get(index);
    }

    public static double throughputOrdersPerSecond(int successfulSubmissions, long durationMillis) {
        if (successfulSubmissions <= 0 || durationMillis <= 0) {
            return 0.0;
        }
        double raw = (successfulSubmissions * 1000.0) / durationMillis;
        return BigDecimal.valueOf(raw).setScale(3, RoundingMode.HALF_UP).doubleValue();
    }

    public static boolean isDrainComplete(DispatchLoadInvariantVerifier.OrderStateSnapshot state) {
        return state.remainingUndispatchedOrders() == 0
                && state.pendingOffers() == 0
                && state.activeAssignments() == 0;
    }

    public static DispatchLoadReport calculate(
            int requestedOrders,
            List<UUID> successfulOrderIds,
            int failedSubmissions,
            int unresolvedSubmissions,
            long durationMillis,
            long drainDurationMillis,
            List<Long> orderCreationLatenciesMillis,
            List<Long> dispatchLatenciesMillis,
            int dispatchOfferCount,
            int acceptedAssignmentCount,
            DispatchLoadInvariantVerifier.OrderStateSnapshot state,
            DispatchRecoveryObserver.RecoveryMetrics recovery,
            DispatchLoadInvariantVerifier.InvariantResult invariants) {
        int successfulSubmissions = successfulOrderIds == null ? 0 : successfulOrderIds.size();
        int uniqueOrderIds = successfulOrderIds == null ? 0 : new HashSet<>(successfulOrderIds).size();
        int completedSubmissions = successfulSubmissions + failedSubmissions;
        boolean drainComplete = isDrainComplete(state);
        boolean overallPassed = invariants.passed()
                && unresolvedSubmissions == 0
                && failedSubmissions == 0
                && completedSubmissions == requestedOrders
                && drainComplete;

        return new DispatchLoadReport(
                requestedOrders,
                completedSubmissions,
                successfulSubmissions,
                failedSubmissions,
                unresolvedSubmissions,
                uniqueOrderIds,
                durationMillis,
                throughputOrdersPerSecond(successfulSubmissions, durationMillis),
                percentileNearestRank(orderCreationLatenciesMillis, 50.0),
                percentileNearestRank(orderCreationLatenciesMillis, 95.0),
                percentileNearestRank(orderCreationLatenciesMillis, 99.0),
                percentileNearestRank(dispatchLatenciesMillis, 50.0),
                percentileNearestRank(dispatchLatenciesMillis, 95.0),
                percentileNearestRank(dispatchLatenciesMillis, 99.0),
                dispatchOfferCount,
                acceptedAssignmentCount,
                state.pendingOffers(),
                state.activeAssignments(),
                state.deliveredOrders(),
                state.ordersWithoutOffers(),
                state.readyPaidOrders(),
                state.cancelledOrders(),
                state.remainingUndispatchedOrders(),
                recovery.recoveryCyclesObserved(),
                recovery.actualRecoveryOffersCreated(),
                recovery.recoveryCyclesObserved(),
                recovery.recoveryCandidatesExamined(),
                recovery.actualRecoveryOffersCreated(),
                recovery.recoveryFailures(),
                drainDurationMillis,
                drainComplete,
                invariants.duplicateActiveAssignments(),
                invariants.riderCapacityViolations(),
                invariants.failedInvariants(),
                overallPassed);
    }
}
