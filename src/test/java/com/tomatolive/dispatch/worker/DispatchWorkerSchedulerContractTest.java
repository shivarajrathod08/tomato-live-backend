package com.tomatolive.dispatch.worker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.tomatolive.dispatch.service.DispatchService;
import com.tomatolive.shared.messaging.DispatchStreamConsumer;
import com.tomatolive.shared.messaging.OutboxDispatchPublisher;
import com.tomatolive.shared.messaging.RedisStreamConstants;
import com.tomatolive.shared.messaging.StreamConsumeResult;
import com.tomatolive.shared.messaging.StreamEventHandler;
import com.tomatolive.shared.messaging.StreamEventMessage;
import com.tomatolive.shared.messaging.StreamEventRecord;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.SmartLifecycle;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

class DispatchWorkerSchedulerContractTest {

    private static final String SCHEDULER_CLASS = "com.tomatolive.dispatch.worker.DispatchWorkerScheduler";
    private static final String CONFIG_CLASS = "com.tomatolive.dispatch.worker.DispatchWorkerConfig";
    private static final String WORKER_ID = "worker-1";
    private static final String CONSUMER_GROUP = "dispatch-workers";
    private static final String CONSUMER_NAME = "consumer-1";
    private static final int OUTBOX_BATCH_SIZE = 25;
    private static final Duration OUTBOX_LEASE = Duration.ofSeconds(30);
    private static final Duration OUTBOX_RETRY_DELAY = Duration.ofSeconds(5);
    private static final Duration OUTBOX_INTERVAL = Duration.ofMillis(200);
    private static final int STREAM_BATCH_SIZE = 10;
    private static final Duration STREAM_BLOCK_TIMEOUT = Duration.ZERO;
    private static final Duration STREAM_MIN_IDLE = Duration.ofSeconds(60);
    private static final Duration STREAM_INTERVAL = Duration.ofMillis(150);
    private static final int EXPIRY_BATCH_SIZE = 50;
    private static final Duration EXPIRY_INTERVAL = Duration.ofSeconds(5);

    @Test
    void schedulesOutboxPublishingWithConfiguredIntervalAndBoundedBatch() {
        Class<?> schedulerClass = requireClass(SCHEDULER_CLASS);
        Class<?> configClass = requireClass(CONFIG_CLASS);
        OutboxDispatchPublisher publisher = mock(OutboxDispatchPublisher.class);
        DispatchStreamConsumer consumer = mock(DispatchStreamConsumer.class);
        DispatchService dispatchService = mock(DispatchService.class);
        CapturingTaskScheduler taskScheduler = new CapturingTaskScheduler();

        SmartLifecycle lifecycle = newScheduler(
                schedulerClass, configClass, publisher, consumer, dispatchService, taskScheduler);
        lifecycle.start();

        assertThat(lifecycle.isRunning()).isTrue();
        assertThat(taskScheduler.tasks).hasSize(3);
        ScheduledTask outboxTask = taskScheduler.findByDelay(OUTBOX_INTERVAL);
        when(publisher.publishNextBatch(WORKER_ID, OUTBOX_BATCH_SIZE, OUTBOX_LEASE, OUTBOX_RETRY_DELAY))
                .thenReturn(2);

        outboxTask.runnable().run();

        verify(publisher).publishNextBatch(WORKER_ID, OUTBOX_BATCH_SIZE, OUTBOX_LEASE, OUTBOX_RETRY_DELAY);
        lifecycle.stop();
    }

    @Test
    void schedulesStreamConsumptionAndForwardsDuplicateEventsToDispatchService() {
        Class<?> schedulerClass = requireClass(SCHEDULER_CLASS);
        Class<?> configClass = requireClass(CONFIG_CLASS);
        OutboxDispatchPublisher publisher = mock(OutboxDispatchPublisher.class);
        DispatchStreamConsumer consumer = mock(DispatchStreamConsumer.class);
        DispatchService dispatchService = mock(DispatchService.class);
        CapturingTaskScheduler taskScheduler = new CapturingTaskScheduler();

        SmartLifecycle lifecycle = newScheduler(
                schedulerClass, configClass, publisher, consumer, dispatchService, taskScheduler);
        lifecycle.start();

        ScheduledTask streamTask = taskScheduler.findByDelay(STREAM_INTERVAL);
        when(consumer.consumeBatch(
                eq(RedisStreamConstants.DISPATCH_STREAM_KEY),
                eq(CONSUMER_GROUP),
                eq(CONSUMER_NAME),
                eq(STREAM_BATCH_SIZE),
                eq(STREAM_BLOCK_TIMEOUT),
                eq(STREAM_MIN_IDLE),
                any(StreamEventHandler.class)))
                .thenReturn(new StreamConsumeResult(1, 0, 0));

        streamTask.runnable().run();

        ArgumentCaptor<StreamEventHandler> handlerCaptor = ArgumentCaptor.forClass(StreamEventHandler.class);
        verify(consumer).consumeBatch(
                eq(RedisStreamConstants.DISPATCH_STREAM_KEY),
                eq(CONSUMER_GROUP),
                eq(CONSUMER_NAME),
                eq(STREAM_BATCH_SIZE),
                eq(STREAM_BLOCK_TIMEOUT),
                eq(STREAM_MIN_IDLE),
                handlerCaptor.capture());

        StreamEventRecord event = readyEventRecord();
        handlerCaptor.getValue().handle(event);
        handlerCaptor.getValue().handle(event);

        verify(dispatchService, times(2)).handleStreamEvent(event);
        lifecycle.stop();
    }

    @Test
    void schedulesExpiredOfferProcessingUsingConfiguredBoundedBatch() {
        Class<?> schedulerClass = requireClass(SCHEDULER_CLASS);
        Class<?> configClass = requireClass(CONFIG_CLASS);
        OutboxDispatchPublisher publisher = mock(OutboxDispatchPublisher.class);
        DispatchStreamConsumer consumer = mock(DispatchStreamConsumer.class);
        DispatchService dispatchService = mock(DispatchService.class);
        CapturingTaskScheduler taskScheduler = new CapturingTaskScheduler();

        SmartLifecycle lifecycle = newScheduler(
                schedulerClass, configClass, publisher, consumer, dispatchService, taskScheduler);
        lifecycle.start();

        ScheduledTask expiryTask = taskScheduler.findByDelay(EXPIRY_INTERVAL);
        when(dispatchService.expirePendingOffers(EXPIRY_BATCH_SIZE)).thenReturn(3);

        expiryTask.runnable().run();

        verify(dispatchService).expirePendingOffers(EXPIRY_BATCH_SIZE);
        lifecycle.stop();
    }

    @Test
    void recoversAfterTransientPublisherConsumerAndExpiryFailures() {
        Class<?> schedulerClass = requireClass(SCHEDULER_CLASS);
        Class<?> configClass = requireClass(CONFIG_CLASS);
        OutboxDispatchPublisher publisher = mock(OutboxDispatchPublisher.class);
        DispatchStreamConsumer consumer = mock(DispatchStreamConsumer.class);
        DispatchService dispatchService = mock(DispatchService.class);
        CapturingTaskScheduler taskScheduler = new CapturingTaskScheduler();

        when(publisher.publishNextBatch(WORKER_ID, OUTBOX_BATCH_SIZE, OUTBOX_LEASE, OUTBOX_RETRY_DELAY))
                .thenThrow(new RuntimeException("transient publish failure"))
                .thenReturn(1);
        when(consumer.consumeBatch(
                anyString(), anyString(), anyString(), anyInt(), any(), any(), any()))
                .thenThrow(new RuntimeException("transient stream failure"))
                .thenReturn(new StreamConsumeResult(1, 0, 0));
        when(dispatchService.expirePendingOffers(EXPIRY_BATCH_SIZE))
                .thenThrow(new RuntimeException("transient expiry failure"))
                .thenReturn(1);

        SmartLifecycle lifecycle = newScheduler(
                schedulerClass, configClass, publisher, consumer, dispatchService, taskScheduler);
        lifecycle.start();

        ScheduledTask outboxTask = taskScheduler.findByDelay(OUTBOX_INTERVAL);
        ScheduledTask streamTask = taskScheduler.findByDelay(STREAM_INTERVAL);
        ScheduledTask expiryTask = taskScheduler.findByDelay(EXPIRY_INTERVAL);

        outboxTask.runnable().run();
        outboxTask.runnable().run();
        streamTask.runnable().run();
        streamTask.runnable().run();
        expiryTask.runnable().run();
        expiryTask.runnable().run();

        verify(publisher, times(2)).publishNextBatch(WORKER_ID, OUTBOX_BATCH_SIZE, OUTBOX_LEASE, OUTBOX_RETRY_DELAY);
        verify(consumer, times(2)).consumeBatch(
                eq(RedisStreamConstants.DISPATCH_STREAM_KEY),
                eq(CONSUMER_GROUP),
                eq(CONSUMER_NAME),
                eq(STREAM_BATCH_SIZE),
                eq(STREAM_BLOCK_TIMEOUT),
                eq(STREAM_MIN_IDLE),
                any(StreamEventHandler.class));
        verify(dispatchService, times(2)).expirePendingOffers(EXPIRY_BATCH_SIZE);
        lifecycle.stop();
    }

    @Test
    void preventsOverlappingExecutionsOfSameScheduledJob() throws Exception {
        Class<?> schedulerClass = requireClass(SCHEDULER_CLASS);
        Class<?> configClass = requireClass(CONFIG_CLASS);
        OutboxDispatchPublisher publisher = mock(OutboxDispatchPublisher.class);
        DispatchStreamConsumer consumer = mock(DispatchStreamConsumer.class);
        DispatchService dispatchService = mock(DispatchService.class);
        CapturingTaskScheduler taskScheduler = new CapturingTaskScheduler();

        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger activeCalls = new AtomicInteger();
        AtomicInteger maxConcurrentCalls = new AtomicInteger();
        when(publisher.publishNextBatch(WORKER_ID, OUTBOX_BATCH_SIZE, OUTBOX_LEASE, OUTBOX_RETRY_DELAY))
                .thenAnswer(invocation -> {
                    int active = activeCalls.incrementAndGet();
                    maxConcurrentCalls.accumulateAndGet(active, Math::max);
                    entered.countDown();
                    release.await(10, TimeUnit.SECONDS);
                    activeCalls.decrementAndGet();
                    return 1;
                });

        SmartLifecycle lifecycle = newScheduler(
                schedulerClass, configClass, publisher, consumer, dispatchService, taskScheduler);
        lifecycle.start();
        ScheduledTask outboxTask = taskScheduler.findByDelay(OUTBOX_INTERVAL);

        try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
            Future<?> first = executor.submit(outboxTask.runnable());
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();

            outboxTask.runnable().run();

            release.countDown();
            first.get(10, TimeUnit.SECONDS);
        }

        assertThat(maxConcurrentCalls.get()).isEqualTo(1);
        verify(publisher, times(1)).publishNextBatch(WORKER_ID, OUTBOX_BATCH_SIZE, OUTBOX_LEASE, OUTBOX_RETRY_DELAY);

        outboxTask.runnable().run();
        verify(publisher, times(2)).publishNextBatch(WORKER_ID, OUTBOX_BATCH_SIZE, OUTBOX_LEASE, OUTBOX_RETRY_DELAY);
        lifecycle.stop();
    }

    @Test
    void stopsGracefullyWithoutInterruptingInFlightStreamConsumptionOrStartingNewRuns() throws Exception {
        Class<?> schedulerClass = requireClass(SCHEDULER_CLASS);
        Class<?> configClass = requireClass(CONFIG_CLASS);
        OutboxDispatchPublisher publisher = mock(OutboxDispatchPublisher.class);
        DispatchStreamConsumer consumer = mock(DispatchStreamConsumer.class);
        DispatchService dispatchService = mock(DispatchService.class);
        CapturingTaskScheduler taskScheduler = new CapturingTaskScheduler();

        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean completedWithoutInterrupt = new AtomicBoolean();
        when(consumer.consumeBatch(
                anyString(), anyString(), anyString(), anyInt(), any(), any(), any()))
                .thenAnswer(invocation -> {
                    entered.countDown();
                    release.await(10, TimeUnit.SECONDS);
                    completedWithoutInterrupt.set(!Thread.currentThread().isInterrupted());
                    return new StreamConsumeResult(1, 0, 0);
                });

        SmartLifecycle lifecycle = newScheduler(
                schedulerClass, configClass, publisher, consumer, dispatchService, taskScheduler);
        lifecycle.start();
        CountDownLatch cancelledLatch = taskScheduler.installCancelLatch();
        ScheduledTask streamTask = taskScheduler.findByDelay(STREAM_INTERVAL);

        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            Future<?> inFlight = executor.submit(streamTask.runnable());
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();

            Future<?> stopping = executor.submit((Runnable) lifecycle::stop);
            assertThat(cancelledLatch.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(taskScheduler.allCancelledWithoutInterrupt()).isTrue();

            release.countDown();
            inFlight.get(10, TimeUnit.SECONDS);
            stopping.get(10, TimeUnit.SECONDS);
        }

        assertThat(completedWithoutInterrupt.get()).isTrue();
        assertThat(lifecycle.isRunning()).isFalse();

        streamTask.runnable().run();
        taskScheduler.findByDelay(OUTBOX_INTERVAL).runnable().run();
        taskScheduler.findByDelay(EXPIRY_INTERVAL).runnable().run();

        verify(consumer, times(1)).consumeBatch(
                anyString(), anyString(), anyString(), anyInt(), any(), any(), any());
        verify(publisher, times(0)).publishNextBatch(anyString(), anyInt(), any(), any());
        verify(dispatchService, times(0)).expirePendingOffers(anyInt());
    }

    @Test
    void runsAllThreeJobsAutomaticallyOnRealSpringTaskScheduler() throws Exception {
        Class<?> schedulerClass = requireClass(SCHEDULER_CLASS);
        Class<?> configClass = requireClass(CONFIG_CLASS);
        OutboxDispatchPublisher publisher = mock(OutboxDispatchPublisher.class);
        DispatchStreamConsumer consumer = mock(DispatchStreamConsumer.class);
        DispatchService dispatchService = mock(DispatchService.class);

        CountDownLatch outboxRan = new CountDownLatch(1);
        CountDownLatch streamRan = new CountDownLatch(1);
        CountDownLatch expiryRan = new CountDownLatch(1);

        doAnswer(invocation -> {
            outboxRan.countDown();
            return 1;
        }).when(publisher).publishNextBatch(WORKER_ID, OUTBOX_BATCH_SIZE, OUTBOX_LEASE, OUTBOX_RETRY_DELAY);
        doAnswer(invocation -> {
            streamRan.countDown();
            return new StreamConsumeResult(0, 0, 0);
        }).when(consumer).consumeBatch(
                anyString(), anyString(), anyString(), anyInt(), any(), any(), any());
        doAnswer(invocation -> {
            expiryRan.countDown();
            return 0;
        }).when(dispatchService).expirePendingOffers(EXPIRY_BATCH_SIZE);

        ThreadPoolTaskScheduler realScheduler = new ThreadPoolTaskScheduler();
        realScheduler.setPoolSize(3);
        realScheduler.setThreadNamePrefix("dispatch-worker-test-");
        realScheduler.initialize();
        try {
            Object config = newConfig(
                    configClass,
                    Duration.ofMillis(10),
                    Duration.ofMillis(10),
                    Duration.ofMillis(10));
            SmartLifecycle lifecycle = instantiateScheduler(
                    schedulerClass, configClass, publisher, consumer, dispatchService, realScheduler, config);
            lifecycle.start();

            assertThat(outboxRan.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(streamRan.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(expiryRan.await(5, TimeUnit.SECONDS)).isTrue();

            lifecycle.stop();
            assertThat(lifecycle.isRunning()).isFalse();
        } finally {
            realScheduler.shutdown();
        }
    }

    @Test
    void doesNotBreakSchedulerWhenStopCalledMultipleTimesOrBeforeStart() {
        Class<?> schedulerClass = requireClass(SCHEDULER_CLASS);
        Class<?> configClass = requireClass(CONFIG_CLASS);
        OutboxDispatchPublisher publisher = mock(OutboxDispatchPublisher.class);
        DispatchStreamConsumer consumer = mock(DispatchStreamConsumer.class);
        DispatchService dispatchService = mock(DispatchService.class);
        CapturingTaskScheduler taskScheduler = new CapturingTaskScheduler();

        SmartLifecycle lifecycle = newScheduler(
                schedulerClass, configClass, publisher, consumer, dispatchService, taskScheduler);
        lifecycle.stop();
        assertThat(lifecycle.isRunning()).isFalse();

        lifecycle.start();
        lifecycle.start();
        assertThat(taskScheduler.tasks).hasSize(3);

        lifecycle.stop();
        lifecycle.stop();
        assertThat(lifecycle.isRunning()).isFalse();
        doThrow(new AssertionError("must not run after stop")).when(publisher)
                .publishNextBatch(anyString(), anyInt(), any(), any());
        taskScheduler.findByDelay(OUTBOX_INTERVAL).runnable().run();
    }

    private Class<?> requireClass(String className) {
        try {
            return Class.forName(className);
        } catch (ClassNotFoundException exception) {
            fail("DispatchWorkerScheduler is not implemented yet: " + className);
            throw new IllegalStateException(exception);
        }
    }

    private SmartLifecycle newScheduler(
            Class<?> schedulerClass,
            Class<?> configClass,
            OutboxDispatchPublisher publisher,
            DispatchStreamConsumer consumer,
            DispatchService dispatchService,
            TaskScheduler taskScheduler) {
        Object config = newConfig(configClass, OUTBOX_INTERVAL, STREAM_INTERVAL, EXPIRY_INTERVAL);
        return instantiateScheduler(
                schedulerClass, configClass, publisher, consumer, dispatchService, taskScheduler, config);
    }

    private Object newConfig(
            Class<?> configClass,
            Duration outboxInterval,
            Duration streamInterval,
            Duration expiryInterval) {
        try {
            Constructor<?> constructor = configClass.getConstructor(
                    String.class,
                    String.class,
                    String.class,
                    int.class,
                    Duration.class,
                    Duration.class,
                    Duration.class,
                    int.class,
                    Duration.class,
                    Duration.class,
                    Duration.class,
                    int.class,
                    Duration.class);
            return constructor.newInstance(
                    WORKER_ID,
                    CONSUMER_GROUP,
                    CONSUMER_NAME,
                    OUTBOX_BATCH_SIZE,
                    OUTBOX_LEASE,
                    OUTBOX_RETRY_DELAY,
                    outboxInterval,
                    STREAM_BATCH_SIZE,
                    STREAM_BLOCK_TIMEOUT,
                    STREAM_MIN_IDLE,
                    streamInterval,
                    EXPIRY_BATCH_SIZE,
                    expiryInterval);
        } catch (NoSuchMethodException | IllegalAccessException | InstantiationException exception) {
            fail("DispatchWorkerConfig constructor does not match contract.");
            throw new IllegalStateException(exception);
        } catch (InvocationTargetException exception) {
            throw new IllegalStateException(exception.getCause());
        }
    }

    private SmartLifecycle instantiateScheduler(
            Class<?> schedulerClass,
            Class<?> configClass,
            OutboxDispatchPublisher publisher,
            DispatchStreamConsumer consumer,
            DispatchService dispatchService,
            TaskScheduler taskScheduler,
            Object config) {
        try {
            Constructor<?> constructor = schedulerClass.getConstructor(
                    OutboxDispatchPublisher.class,
                    DispatchStreamConsumer.class,
                    DispatchService.class,
                    TaskScheduler.class,
                    configClass);
            Object instance = constructor.newInstance(
                    publisher, consumer, dispatchService, taskScheduler, config);
            assertThat(instance).isInstanceOf(SmartLifecycle.class);
            return (SmartLifecycle) instance;
        } catch (NoSuchMethodException | IllegalAccessException | InstantiationException exception) {
            fail("DispatchWorkerScheduler constructor does not match contract.");
            throw new IllegalStateException(exception);
        } catch (InvocationTargetException exception) {
            throw new IllegalStateException(exception.getCause());
        }
    }

    private StreamEventRecord readyEventRecord() {
        UUID orderId = UUID.randomUUID();
        StreamEventMessage message = new StreamEventMessage(
                UUID.randomUUID(),
                "ORDER",
                orderId,
                "ORDER_READY_FOR_DISPATCH",
                "{\"orderId\":\"" + orderId + "\",\"restaurantId\":\"" + UUID.randomUUID() + "\"}",
                Instant.parse("2026-12-24T16:00:00Z"));
        return new StreamEventRecord("1735056000000-0", RedisStreamConstants.DISPATCH_STREAM_KEY, message);
    }

    private record ScheduledTask(Runnable runnable, Duration delay, TrackingScheduledFuture future) {
    }

    private static class TrackingScheduledFuture {

        private final AtomicBoolean cancelled = new AtomicBoolean();
        private final AtomicBoolean interrupted = new AtomicBoolean();
        private volatile CountDownLatch cancelLatch;

        void setCancelLatch(CountDownLatch cancelLatch) {
            this.cancelLatch = cancelLatch;
        }

        ScheduledFuture<?> asScheduledFuture() {
            return mock(ScheduledFuture.class, invocation -> {
                Method method = invocation.getMethod();
                if ("cancel".equals(method.getName())) {
                    boolean mayInterrupt = (boolean) invocation.getArgument(0);
                    cancelled.set(true);
                    if (mayInterrupt) {
                        interrupted.set(true);
                    }
                    CountDownLatch latch = cancelLatch;
                    if (latch != null) {
                        latch.countDown();
                    }
                    return true;
                }
                if ("isCancelled".equals(method.getName())) {
                    return cancelled.get();
                }
                if ("isDone".equals(method.getName())) {
                    return cancelled.get();
                }
                return null;
            });
        }

        boolean cancelledWithoutInterrupt() {
            return cancelled.get() && !interrupted.get();
        }
    }

    private static class CapturingTaskScheduler implements TaskScheduler {

        private final List<ScheduledTask> tasks = new ArrayList<>();

        @Override
        public ScheduledFuture<?> scheduleWithFixedDelay(Runnable task, Duration delay) {
            TrackingScheduledFuture tracker = new TrackingScheduledFuture();
            tasks.add(new ScheduledTask(task, delay, tracker));
            return tracker.asScheduledFuture();
        }

        ScheduledTask findByDelay(Duration delay) {
            return tasks.stream()
                    .filter(task -> task.delay().equals(delay))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("No scheduled task with delay " + delay));
        }

        CountDownLatch installCancelLatch() {
            CountDownLatch latch = new CountDownLatch(tasks.size());
            tasks.forEach(task -> task.future().setCancelLatch(latch));
            return latch;
        }

        boolean allCancelledWithoutInterrupt() {
            return !tasks.isEmpty() && tasks.stream().allMatch(task -> task.future().cancelledWithoutInterrupt());
        }

        @Override
        public ScheduledFuture<?> schedule(Runnable task, org.springframework.scheduling.Trigger trigger) {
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
