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

    public static DispatchLoadReport calculate(
            int requestedOrders,
            List<UUID> successfulOrderIds,
            int failedSubmissions,
            long durationMillis,
            List<Long> orderCreationLatenciesMillis,
            List<Long> dispatchLatenciesMillis,
            int dispatchOfferCount,
            int acceptedAssignmentCount,
            int remainingUndispatchedOrders,
            int recoveryAttempts,
            int successfulRecoveries,
            DispatchLoadInvariantVerifier.InvariantResult invariants) {
        int successfulSubmissions = successfulOrderIds == null ? 0 : successfulOrderIds.size();
        int uniqueOrderIds = successfulOrderIds == null ? 0 : new HashSet<>(successfulOrderIds).size();
        int completedSubmissions = successfulSubmissions + failedSubmissions;
        return new DispatchLoadReport(
                requestedOrders,
                completedSubmissions,
                successfulSubmissions,
                failedSubmissions,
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
                Math.max(0, remainingUndispatchedOrders),
                recoveryAttempts,
                successfulRecoveries,
                invariants.duplicateActiveAssignments(),
                invariants.riderCapacityViolations(),
                invariants.failedInvariants());
    }
}
