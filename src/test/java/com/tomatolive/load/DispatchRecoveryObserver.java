package com.tomatolive.load;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;

import com.tomatolive.dispatch.repository.DispatchRepository;
import com.tomatolive.dispatch.service.DispatchService;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

public final class DispatchRecoveryObserver {

    private final ThreadLocal<Boolean> inRecoverySweep = ThreadLocal.withInitial(() -> Boolean.FALSE);
    private final AtomicInteger recoveryCyclesObserved = new AtomicInteger();
    private final AtomicInteger recoveryCandidatesExamined = new AtomicInteger();
    private final AtomicInteger recoveryFailures = new AtomicInteger();
    private final Set<UUID> examinedOrderIds = ConcurrentHashMap.newKeySet();
    private final Set<UUID> recoveredOrderIds = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<UUID, CountDownLatch> orderRecoveredLatches = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Integer, CountDownLatch> cycleLatches = new ConcurrentHashMap<>();

    public void attach(DispatchService dispatchServiceSpy, DispatchRepository dispatchRepositorySpy) {
        doAnswer(invocation -> {
            Boolean previous = inRecoverySweep.get();
            inRecoverySweep.set(Boolean.TRUE);
            try {
                Object result = invocation.callRealMethod();
                int cycle = recoveryCyclesObserved.incrementAndGet();
                signalCyclesUpTo(cycle);
                return result;
            } catch (RuntimeException | Error throwable) {
                recoveryFailures.incrementAndGet();
                int cycle = recoveryCyclesObserved.incrementAndGet();
                signalCyclesUpTo(cycle);
                throw throwable;
            } finally {
                inRecoverySweep.set(previous);
            }
        }).when(dispatchServiceSpy).recoverUndispatchedOrders(anyInt());

        doAnswer(invocation -> {
            @SuppressWarnings("unchecked")
            List<UUID> candidates = (List<UUID>) invocation.callRealMethod();
            if (Boolean.TRUE.equals(inRecoverySweep.get()) && candidates != null) {
                recordCandidates(candidates);
            }
            return candidates;
        }).when(dispatchRepositorySpy).findRecoverableReadyOrderIds(anyDouble(), any(), any(), anyInt());

        doAnswer(invocation -> {
            Object result = invocation.callRealMethod();
            if (Boolean.TRUE.equals(inRecoverySweep.get())) {
                UUID orderId = invocation.getArgument(1);
                recordRecoveredOffer(orderId);
            }
            return result;
        }).when(dispatchRepositorySpy).insertPendingOffer(any(), any(), any(), any(), any(), any());
    }

    public void reset() {
        recoveryCyclesObserved.set(0);
        recoveryCandidatesExamined.set(0);
        recoveryFailures.set(0);
        examinedOrderIds.clear();
        recoveredOrderIds.clear();
        orderRecoveredLatches.clear();
        cycleLatches.clear();
    }

    public void recordCycleCompleted() {
        int cycle = recoveryCyclesObserved.incrementAndGet();
        signalCyclesUpTo(cycle);
    }

    public void recordCycleFailure() {
        recoveryFailures.incrementAndGet();
        int cycle = recoveryCyclesObserved.incrementAndGet();
        signalCyclesUpTo(cycle);
    }

    public void recordCandidates(List<UUID> candidateOrderIds) {
        if (candidateOrderIds == null) {
            return;
        }
        recoveryCandidatesExamined.addAndGet(candidateOrderIds.size());
        examinedOrderIds.addAll(candidateOrderIds);
    }

    public void recordRecoveredOffer(UUID orderId) {
        if (orderId == null) {
            return;
        }
        if (recoveredOrderIds.add(orderId)) {
            CountDownLatch latch = orderRecoveredLatches.remove(orderId);
            if (latch != null) {
                latch.countDown();
            }
        }
    }

    public void recordOfferCreated(UUID orderId, boolean fromRecovery) {
        if (fromRecovery) {
            recordRecoveredOffer(orderId);
        }
    }

    public boolean awaitCycles(int targetCycles, Duration timeout) throws InterruptedException {
        if (recoveryCyclesObserved.get() >= targetCycles) {
            return true;
        }
        CountDownLatch latch = cycleLatches.computeIfAbsent(targetCycles, ignored -> new CountDownLatch(1));
        if (recoveryCyclesObserved.get() >= targetCycles) {
            latch.countDown();
            return true;
        }
        return latch.await(timeout.toMillis(), TimeUnit.MILLISECONDS);
    }

    public boolean awaitRecoveredOrder(UUID orderId, Duration timeout) throws InterruptedException {
        if (recoveredOrderIds.contains(orderId)) {
            return true;
        }
        CountDownLatch latch = orderRecoveredLatches.computeIfAbsent(orderId, ignored -> new CountDownLatch(1));
        if (recoveredOrderIds.contains(orderId)) {
            latch.countDown();
            return true;
        }
        return latch.await(timeout.toMillis(), TimeUnit.MILLISECONDS);
    }

    public RecoveryMetrics snapshot() {
        return new RecoveryMetrics(
                recoveryCyclesObserved.get(),
                recoveryCandidatesExamined.get(),
                recoveredOrderIds.size(),
                recoveryFailures.get(),
                Set.copyOf(examinedOrderIds),
                Set.copyOf(recoveredOrderIds));
    }

    private void signalCyclesUpTo(int completedCycle) {
        cycleLatches.forEach((target, latch) -> {
            if (completedCycle >= target) {
                latch.countDown();
            }
        });
    }

    public record RecoveryMetrics(
            int recoveryCyclesObserved,
            int recoveryCandidatesExamined,
            int actualRecoveryOffersCreated,
            int recoveryFailures,
            Set<UUID> examinedOrderIds,
            Set<UUID> recoveredOrderIds) {

        public static RecoveryMetrics empty() {
            return new RecoveryMetrics(0, 0, 0, 0, Set.of(), Set.of());
        }
    }
}
