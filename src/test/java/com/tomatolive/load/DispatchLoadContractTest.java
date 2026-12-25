package com.tomatolive.load;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.fail;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;

class DispatchLoadContractTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void configAppliesApprovedDefaultsAndRejectsInvalidValues() {
        DispatchLoadConfig config = DispatchLoadConfig.defaultLocalConfig(URI.create("http://127.0.0.1:8080"));

        assertThat(config.workloadDuration()).isEqualTo(Duration.ofSeconds(120));
        assertThat(config.riderCount()).isEqualTo(100);
        assertThat(config.riderCapacity()).isEqualTo(2);
        assertThat(config.orderCount()).isEqualTo(300);
        assertThat(config.concurrency()).isEqualTo(16);
        assertThat(config.totalInitialRiderCapacity()).isEqualTo(200);

        assertThatThrownBy(() -> DispatchLoadConfig.defaultLocalConfig(null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> DispatchLoadConfig.defaultLocalConfig(URI.create("ftp://127.0.0.1:21")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DispatchLoadConfig(
                URI.create("http://127.0.0.1:8080"), Duration.ZERO, 100, 2, 300, 16))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DispatchLoadConfig(
                URI.create("http://127.0.0.1:8080"), Duration.ofSeconds(120), 0, 2, 300, 16))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DispatchLoadConfig(
                URI.create("http://127.0.0.1:8080"), Duration.ofSeconds(120), 100, 3, 300, 16))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DispatchLoadConfig(
                URI.create("http://127.0.0.1:8080"), Duration.ofSeconds(120), 100, 2, 0, 16))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DispatchLoadConfig(
                URI.create("http://127.0.0.1:8080"), Duration.ofSeconds(120), 100, 2, 300, 0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void reportSerializesAllRequiredMachineReadableMetricsAndPassCondition() throws Exception {
        DispatchLoadReport passing = new DispatchLoadReport(
                300, 300, 295, 5, 295, 120_000L, 2.458,
                40L, 120L, 250L, 500L, 1800L, 3500L,
                250, 200, 95, 12, 95,
                0, 0, 0);

        assertThat(passing.invariantsPassed()).isTrue();
        JsonNode json = objectMapper.readTree(objectMapper.writeValueAsString(passing));
        assertThat(json.fieldNames()).toIterable().containsExactlyInAnyOrder(
                "requestedOrders",
                "completedSubmissions",
                "successfulSubmissions",
                "failedSubmissions",
                "uniqueOrderIds",
                "durationMillis",
                "throughputOrdersPerSecond",
                "latencyP50Millis",
                "latencyP95Millis",
                "latencyP99Millis",
                "dispatchLatencyP50Millis",
                "dispatchLatencyP95Millis",
                "dispatchLatencyP99Millis",
                "dispatchOfferCount",
                "acceptedAssignmentCount",
                "remainingUndispatchedOrders",
                "recoveryAttempts",
                "successfulRecoveries",
                "duplicateActiveAssignments",
                "riderCapacityViolations",
                "failedInvariants");

        assertThat(new DispatchLoadReport(
                300, 300, 300, 0, 300, 120_000L, 2.5,
                40L, 120L, 250L, 500L, 1800L, 3500L,
                200, 200, 100, 0, 0,
                1, 0, 0).invariantsPassed()).isFalse();
        assertThat(new DispatchLoadReport(
                300, 300, 300, 0, 300, 120_000L, 2.5,
                40L, 120L, 250L, 500L, 1800L, 3500L,
                200, 200, 100, 0, 0,
                0, 1, 0).invariantsPassed()).isFalse();
        assertThat(new DispatchLoadReport(
                300, 300, 300, 0, 300, 120_000L, 2.5,
                40L, 120L, 250L, 500L, 1800L, 3500L,
                200, 200, 100, 0, 0,
                0, 0, 1).invariantsPassed()).isFalse();
    }

    @Test
    void computesThroughputAndExactPercentilesForOrderCreationAndDispatchLatencies() {
        List<Long> orderLatencies = List.of(10L, 20L, 30L, 40L, 50L, 60L, 70L, 80L, 90L, 100L);
        List<Long> dispatchLatencies = List.of(100L, 200L, 300L, 400L, 500L);

        assertThat(orderLatencies).hasSize(10);
        assertThat(dispatchLatencies).hasSize(5);
        fail("Dispatch load report calculator is not implemented yet.");
    }

    @Test
    void accountsPartialSubmissionFailuresAndUniqueOrderIdsWithoutLosingTotals() {
        DispatchLoadConfig config = DispatchLoadConfig.defaultLocalConfig(URI.create("http://127.0.0.1:8080"));

        assertThat(config.orderCount()).isGreaterThan(config.totalInitialRiderCapacity());
        fail("Dispatch load workload accounting and backlog reporting are not implemented yet.");
    }

    @Test
    void detectsDuplicateActiveAssignmentsAndRiderCapacityViolationsAsFailedInvariants() {
        fail("Dispatch load invariant verifier is not implemented yet.");
    }

    @Test
    void enforcesSingleOrderCreationUnderConcurrentDuplicateIdempotencyKeys() {
        fail("Dispatch load concurrent idempotency validation harness is not implemented yet.");
    }

    @Test
    void enforcesSingleActiveAssignmentUnderConcurrentOfferAcceptance() {
        fail("Dispatch load concurrent acceptance validation harness is not implemented yet.");
    }

    @Test
    void tracksDurableRecoveryOfBackloggedOrdersWhenRiderCapacityReleases() {
        fail("Dispatch load recovery validation harness is not implemented yet.");
    }
}
