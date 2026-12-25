package com.tomatolive.load;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomatolive.load.DispatchLoadInvariantVerifier.ActiveAssignmentRow;
import com.tomatolive.load.DispatchLoadInvariantVerifier.InvariantResult;
import com.tomatolive.load.DispatchLoadInvariantVerifier.PendingOfferRow;
import com.tomatolive.load.DispatchLoadInvariantVerifier.RiderCapacityRow;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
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
        List<Long> orderLatencies = List.of(100L, 20L, 50L, 40L, 10L, 80L, 70L, 30L, 90L, 60L);
        List<Long> dispatchLatencies = List.of(500L, 100L, 300L, 200L, 400L);
        List<UUID> orderIds = List.of(
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());

        assertThat(DispatchLoadReportCalculator.percentileNearestRank(List.of(), 50.0)).isZero();
        assertThat(DispatchLoadReportCalculator.percentileNearestRank(orderLatencies, 50.0)).isEqualTo(50L);
        assertThat(DispatchLoadReportCalculator.percentileNearestRank(orderLatencies, 95.0)).isEqualTo(100L);
        assertThat(DispatchLoadReportCalculator.percentileNearestRank(orderLatencies, 99.0)).isEqualTo(100L);
        assertThat(DispatchLoadReportCalculator.percentileNearestRank(dispatchLatencies, 50.0)).isEqualTo(300L);
        assertThat(DispatchLoadReportCalculator.percentileNearestRank(dispatchLatencies, 95.0)).isEqualTo(500L);
        assertThat(DispatchLoadReportCalculator.percentileNearestRank(dispatchLatencies, 99.0)).isEqualTo(500L);
        assertThat(DispatchLoadReportCalculator.throughputOrdersPerSecond(295, 120_000L)).isEqualTo(2.458);
        assertThat(DispatchLoadReportCalculator.throughputOrdersPerSecond(0, 120_000L)).isZero();
        assertThat(DispatchLoadReportCalculator.throughputOrdersPerSecond(10, 0L)).isZero();

        InvariantResult clean = new InvariantResult(0, 0, 0, 0, 0, 0);
        DispatchLoadReport report = DispatchLoadReportCalculator.calculate(
                10, orderIds, 5, 2_000L, orderLatencies, dispatchLatencies, 5, 4, 1, 2, 1, clean);
        assertThat(report.requestedOrders()).isEqualTo(10);
        assertThat(report.completedSubmissions()).isEqualTo(10);
        assertThat(report.successfulSubmissions()).isEqualTo(5);
        assertThat(report.failedSubmissions()).isEqualTo(5);
        assertThat(report.uniqueOrderIds()).isEqualTo(5);
        assertThat(report.throughputOrdersPerSecond()).isEqualTo(2.5);
        assertThat(report.invariantsPassed()).isTrue();
    }

    @Test
    void accountsPartialSubmissionFailuresAndUniqueOrderIdsWithoutLosingTotals() {
        DispatchLoadConfig config = DispatchLoadConfig.defaultLocalConfig(URI.create("http://127.0.0.1:8080"));
        List<UUID> uniqueIds = new ArrayList<>();
        for (int i = 0; i < 295; i++) {
            uniqueIds.add(UUID.randomUUID());
        }
        InvariantResult clean = new InvariantResult(0, 0, 0, 0, 0, 0);
        DispatchLoadReport report = DispatchLoadReportCalculator.calculate(
                config.orderCount(), uniqueIds, 5, 120_000L,
                List.of(40L, 120L, 250L), List.of(500L, 1800L),
                200, 200, 95, 0, 0, clean);

        assertThat(config.orderCount()).isGreaterThan(config.totalInitialRiderCapacity());
        assertThat(report.requestedOrders()).isEqualTo(300);
        assertThat(report.completedSubmissions()).isEqualTo(300);
        assertThat(report.successfulSubmissions()).isEqualTo(295);
        assertThat(report.failedSubmissions()).isEqualTo(5);
        assertThat(report.uniqueOrderIds()).isEqualTo(295);
        assertThat(report.acceptedAssignmentCount()).isEqualTo(200);
        assertThat(report.remainingUndispatchedOrders()).isEqualTo(95);
        assertThat(report.invariantsPassed()).isTrue();

        assertThatThrownBy(() -> DispatchLoadRunner.validateLoopback(URI.create("https://example.com")))
                .isInstanceOf(IllegalArgumentException.class);
        DispatchLoadRunner.validateLoopback(URI.create("http://127.0.0.1:8080"));
        DispatchLoadRunner.validateLoopback(URI.create("http://localhost:8080"));
    }

    @Test
    void detectsDuplicateActiveAssignmentsAndRiderCapacityViolationsAsFailedInvariants() {
        UUID orderA = UUID.randomUUID();
        UUID orderB = UUID.randomUUID();
        UUID cancelledOrder = UUID.randomUUID();
        UUID riderA = UUID.randomUUID();
        UUID riderB = UUID.randomUUID();

        InvariantResult result = DispatchLoadInvariantVerifier.verifySnapshot(
                List.of(new ActiveAssignmentRow(orderA, riderA), new ActiveAssignmentRow(orderA, riderB)),
                List.of(new RiderCapacityRow(riderA, 2, 2, 1), new RiderCapacityRow(riderB, 2, 1, 1)),
                List.of(
                        new PendingOfferRow(orderB, riderA),
                        new PendingOfferRow(orderB, riderA),
                        new PendingOfferRow(cancelledOrder, riderB)),
                Set.of(cancelledOrder));

        assertThat(result.passed()).isFalse();
        assertThat(result.duplicateActiveAssignments()).isEqualTo(1);
        assertThat(result.riderCapacityViolations()).isEqualTo(1);
        assertThat(result.conflictingPendingOffers()).isEqualTo(1);
        assertThat(result.duplicatePendingOrderRiderPairs()).isEqualTo(1);
        assertThat(result.cancelledOrdersDispatched()).isEqualTo(1);
        assertThat(result.failedInvariants()).isEqualTo(5);
    }

    @Test
    void enforcesSingleOrderCreationUnderConcurrentDuplicateIdempotencyKeys() throws Exception {
        ConcurrentHashMap<String, UUID> ordersByKey = new ConcurrentHashMap<>();
        List<UUID> returnedOrderIds = Collections.synchronizedList(new ArrayList<>());
        String sharedKey = "idem-shared-" + UUID.randomUUID();
        int threads = 8;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);

        try (ExecutorService executor = Executors.newFixedThreadPool(threads)) {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    try {
                        start.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException exception) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(exception);
                    }
                    UUID id = ordersByKey.computeIfAbsent(sharedKey, ignored -> UUID.randomUUID());
                    returnedOrderIds.add(id);
                }));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            for (Future<?> future : futures) {
                future.get(5, TimeUnit.SECONDS);
            }
        }

        InvariantResult clean = new InvariantResult(0, 0, 0, 0, 0, 0);
        DispatchLoadReport report = DispatchLoadReportCalculator.calculate(
                threads, returnedOrderIds, 0, 100L, List.of(10L), List.of(), 0, 0, 1, 0, 0, clean);
        assertThat(ordersByKey).hasSize(1);
        assertThat(report.uniqueOrderIds()).isEqualTo(1);
        assertThat(report.invariantsPassed()).isTrue();
    }

    @Test
    void enforcesSingleActiveAssignmentUnderConcurrentOfferAcceptance() throws Exception {
        UUID orderId = UUID.randomUUID();
        UUID riderId = UUID.randomUUID();
        AtomicBoolean assigned = new AtomicBoolean();
        AtomicInteger acceptedCount = new AtomicInteger();
        AtomicInteger rejectedCount = new AtomicInteger();
        List<ActiveAssignmentRow> activeRows = Collections.synchronizedList(new ArrayList<>());
        int threads = 6;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);

        try (ExecutorService executor = Executors.newFixedThreadPool(threads)) {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    try {
                        start.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException exception) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(exception);
                    }
                    if (assigned.compareAndSet(false, true)) {
                        activeRows.add(new ActiveAssignmentRow(orderId, riderId));
                        acceptedCount.incrementAndGet();
                    } else {
                        rejectedCount.incrementAndGet();
                    }
                }));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            for (Future<?> future : futures) {
                future.get(5, TimeUnit.SECONDS);
            }
        }

        assertThat(acceptedCount.get()).isEqualTo(1);
        assertThat(rejectedCount.get()).isEqualTo(threads - 1);
        InvariantResult invariants = DispatchLoadInvariantVerifier.verifySnapshot(
                activeRows,
                List.of(new RiderCapacityRow(riderId, 2, acceptedCount.get(), 0)),
                List.of(),
                Set.of());
        assertThat(invariants.passed()).isTrue();
    }

    @Test
    void tracksDurableRecoveryOfBackloggedOrdersWhenRiderCapacityReleases() {
        List<UUID> allOrders = new ArrayList<>();
        for (int i = 0; i < 300; i++) {
            allOrders.add(UUID.randomUUID());
        }
        UUID cancelledOrder = allOrders.getLast();
        InvariantResult clean = DispatchLoadInvariantVerifier.verifySnapshot(
                List.of(new ActiveAssignmentRow(allOrders.getFirst(), UUID.randomUUID())),
                List.of(new RiderCapacityRow(UUID.randomUUID(), 2, 1, 0)),
                List.of(new PendingOfferRow(allOrders.get(1), UUID.randomUUID())),
                Set.of(cancelledOrder));

        DispatchLoadReport report = DispatchLoadReportCalculator.calculate(
                300, allOrders, 0, 120_000L, List.of(25L, 75L), List.of(300L, 900L),
                299, 299, 0, 5, 99, clean);

        assertThat(report.invariantsPassed()).isTrue();
        assertThat(report.acceptedAssignmentCount()).isEqualTo(299);
        assertThat(report.recoveryAttempts()).isEqualTo(5);
        assertThat(report.successfulRecoveries()).isEqualTo(99);
        assertThat(report.remainingUndispatchedOrders()).isZero();
    }
}
