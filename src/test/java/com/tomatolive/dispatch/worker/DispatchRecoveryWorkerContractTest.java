package com.tomatolive.dispatch.worker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.tomatolive.dispatch.service.DispatchService;
import com.tomatolive.shared.messaging.DispatchStreamConsumer;
import com.tomatolive.shared.messaging.OutboxDispatchPublisher;
import com.tomatolive.shared.messaging.StreamConsumeResult;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.Trigger;

class DispatchRecoveryWorkerContractTest {

    private static final Duration OUTBOX_INTERVAL = Duration.ofMillis(200);
    private static final Duration STREAM_INTERVAL = Duration.ofMillis(150);
    private static final Duration EXPIRY_INTERVAL = Duration.ofSeconds(5);
    private static final Duration RECOVERY_INTERVAL = Duration.ofSeconds(7);
    private static final int RECOVERY_BATCH_SIZE = 42;

    @Test
    void validatesRecoveryConfigAndAppliesDefaultsForThirteenArgConstructor() {
        DispatchWorkerConfig defaulted = new DispatchWorkerConfig(
                "w1", "g1", "c1",
                25, Duration.ofSeconds(30), Duration.ofSeconds(5), Duration.ofSeconds(1),
                10, Duration.ZERO, Duration.ofSeconds(60), Duration.ofSeconds(1),
                100, Duration.ofSeconds(5));
        assertThat(defaulted.recoveryBatchSize()).isEqualTo(100);
        assertThat(defaulted.recoveryPollInterval()).isEqualTo(Duration.ofSeconds(5));

        assertThatThrownBy(() -> new DispatchWorkerConfig(
                "w1", "g1", "c1",
                25, Duration.ofSeconds(30), Duration.ofSeconds(5), Duration.ofSeconds(1),
                10, Duration.ZERO, Duration.ofSeconds(60), Duration.ofSeconds(1),
                100, Duration.ofSeconds(5),
                0, Duration.ofSeconds(5)))
                .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> new DispatchWorkerConfig(
                "w1", "g1", "c1",
                25, Duration.ofSeconds(30), Duration.ofSeconds(5), Duration.ofSeconds(1),
                10, Duration.ZERO, Duration.ofSeconds(60), Duration.ofSeconds(1),
                100, Duration.ofSeconds(5),
                10, Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void schedulesIndependentRecoveryJobIsolatesFailuresAndPreventsOverlap() throws Exception {
        OutboxDispatchPublisher publisher = mock(OutboxDispatchPublisher.class);
        DispatchStreamConsumer consumer = mock(DispatchStreamConsumer.class);
        DispatchService dispatchService = mock(DispatchService.class);
        CapturingTaskScheduler taskScheduler = new CapturingTaskScheduler();

        DispatchWorkerConfig config = new DispatchWorkerConfig(
                "w1", "g1", "c1",
                25, Duration.ofSeconds(30), Duration.ofSeconds(5), OUTBOX_INTERVAL,
                10, Duration.ZERO, Duration.ofSeconds(60), STREAM_INTERVAL,
                100, EXPIRY_INTERVAL,
                RECOVERY_BATCH_SIZE, RECOVERY_INTERVAL);
        DispatchWorkerScheduler scheduler = new DispatchWorkerScheduler(
                publisher, consumer, dispatchService, taskScheduler, config);

        when(dispatchService.recoverUndispatchedOrders(RECOVERY_BATCH_SIZE))
                .thenThrow(new RuntimeException("transient recovery failure"))
                .thenReturn(2);
        when(publisher.publishNextBatch(anyString(), anyInt(), any(), any())).thenReturn(1);
        when(consumer.consumeBatch(anyString(), anyString(), anyString(), anyInt(), any(), any(), any()))
                .thenReturn(new StreamConsumeResult(0, 0, 0));
        when(dispatchService.expirePendingOffers(100)).thenReturn(0);

        scheduler.start();
        assertThat(taskScheduler.tasks).hasSize(4);

        Runnable recoveryTask = taskScheduler.findByDelay(RECOVERY_INTERVAL);
        recoveryTask.run();
        taskScheduler.findByDelay(OUTBOX_INTERVAL).run();
        taskScheduler.findByDelay(STREAM_INTERVAL).run();
        taskScheduler.findByDelay(EXPIRY_INTERVAL).run();
        recoveryTask.run();

        verify(dispatchService, times(2)).recoverUndispatchedOrders(RECOVERY_BATCH_SIZE);
        verify(publisher, times(1)).publishNextBatch(anyString(), anyInt(), any(), any());
        verify(consumer, times(1)).consumeBatch(anyString(), anyString(), anyString(), anyInt(), any(), any(), any());
        verify(dispatchService, times(1)).expirePendingOffers(100);

        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger activeCalls = new AtomicInteger();
        AtomicInteger maxConcurrent = new AtomicInteger();
        when(dispatchService.recoverUndispatchedOrders(RECOVERY_BATCH_SIZE)).thenAnswer(invocation -> {
            maxConcurrent.accumulateAndGet(activeCalls.incrementAndGet(), Math::max);
            entered.countDown();
            release.await(10, TimeUnit.SECONDS);
            activeCalls.decrementAndGet();
            return 1;
        });

        try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
            Future<?> first = executor.submit(recoveryTask);
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            recoveryTask.run();
            release.countDown();
            first.get(5, TimeUnit.SECONDS);
        }

        assertThat(maxConcurrent.get()).isEqualTo(1);
        verify(dispatchService, times(3)).recoverUndispatchedOrders(RECOVERY_BATCH_SIZE);

        scheduler.stop();
        recoveryTask.run();
        verify(dispatchService, times(3)).recoverUndispatchedOrders(RECOVERY_BATCH_SIZE);
    }

    private record ScheduledTask(Runnable runnable, Duration delay) {
    }

    private static final class CapturingTaskScheduler implements TaskScheduler {

        private final List<ScheduledTask> tasks = new ArrayList<>();

        @Override
        public ScheduledFuture<?> scheduleWithFixedDelay(Runnable task, Duration delay) {
            tasks.add(new ScheduledTask(task, delay));
            return mock(ScheduledFuture.class);
        }

        Runnable findByDelay(Duration delay) {
            return tasks.stream()
                    .filter(task -> task.delay().equals(delay))
                    .findFirst()
                    .orElseThrow()
                    .runnable();
        }

        @Override
        public ScheduledFuture<?> schedule(Runnable task, Trigger trigger) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ScheduledFuture<?> schedule(Runnable task, Instant startTime) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ScheduledFuture<?> scheduleAtFixedRate(Runnable task, Instant startTime, Duration period) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ScheduledFuture<?> scheduleAtFixedRate(Runnable task, Duration period) {
            throw new UnsupportedOperationException();
        }

        @Override
        public ScheduledFuture<?> scheduleWithFixedDelay(Runnable task, Instant startTime, Duration delay) {
            throw new UnsupportedOperationException();
        }
    }
}
