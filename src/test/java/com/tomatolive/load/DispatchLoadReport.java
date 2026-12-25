package com.tomatolive.load;

public record DispatchLoadReport(
        int requestedOrders,
        int completedSubmissions,
        int successfulSubmissions,
        int failedSubmissions,
        int uniqueOrderIds,
        long durationMillis,
        double throughputOrdersPerSecond,
        long latencyP50Millis,
        long latencyP95Millis,
        long latencyP99Millis,
        long dispatchLatencyP50Millis,
        long dispatchLatencyP95Millis,
        long dispatchLatencyP99Millis,
        int dispatchOfferCount,
        int acceptedAssignmentCount,
        int remainingUndispatchedOrders,
        int recoveryAttempts,
        int successfulRecoveries,
        int duplicateActiveAssignments,
        int riderCapacityViolations,
        int failedInvariants) {

    public boolean invariantsPassed() {
        return duplicateActiveAssignments == 0
                && riderCapacityViolations == 0
                && failedInvariants == 0;
    }
}
