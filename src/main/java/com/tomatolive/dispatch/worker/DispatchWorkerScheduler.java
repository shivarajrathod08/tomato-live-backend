package com.tomatolive.dispatch.worker;

import com.tomatolive.dispatch.service.DispatchService;
import com.tomatolive.shared.messaging.DispatchStreamConsumer;
import com.tomatolive.shared.messaging.OutboxDispatchPublisher;
import com.tomatolive.shared.messaging.RedisStreamConstants;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.scheduling.TaskScheduler;

public class DispatchWorkerScheduler implements SmartLifecycle {

    private static final Logger LOGGER = LoggerFactory.getLogger(DispatchWorkerScheduler.class);
    private static final Duration SHUTDOWN_TIMEOUT = Duration.ofSeconds(30);

    private final OutboxDispatchPublisher outboxDispatchPublisher;
    private final DispatchStreamConsumer dispatchStreamConsumer;
    private final DispatchService dispatchService;
    private final TaskScheduler taskScheduler;
    private final DispatchWorkerConfig config;

    private final Object lifecycleMonitor = new Object();
    private final AtomicBoolean outboxInFlight = new AtomicBoolean();
    private final AtomicBoolean streamInFlight = new AtomicBoolean();
    private final AtomicBoolean expiryInFlight = new AtomicBoolean();
    private final AtomicBoolean recoveryInFlight = new AtomicBoolean();
    private final List<ScheduledFuture<?>> scheduledFutures = new ArrayList<>();

    private volatile boolean running;
    private int activeJobs;

    public DispatchWorkerScheduler(
            OutboxDispatchPublisher outboxDispatchPublisher,
            DispatchStreamConsumer dispatchStreamConsumer,
            DispatchService dispatchService,
            TaskScheduler taskScheduler,
            DispatchWorkerConfig config) {
        this.outboxDispatchPublisher = Objects.requireNonNull(
                outboxDispatchPublisher, "OutboxDispatchPublisher must not be null.");
        this.dispatchStreamConsumer = Objects.requireNonNull(
                dispatchStreamConsumer, "DispatchStreamConsumer must not be null.");
        this.dispatchService = Objects.requireNonNull(
                dispatchService, "DispatchService must not be null.");
        this.taskScheduler = Objects.requireNonNull(
                taskScheduler, "TaskScheduler must not be null.");
        this.config = Objects.requireNonNull(
                config, "DispatchWorkerConfig must not be null.");
    }

    @Override
    public void start() {
        synchronized (lifecycleMonitor) {
            if (running) {
                return;
            }
            running = true;
            scheduledFutures.add(taskScheduler.scheduleWithFixedDelay(
                    this::runOutboxPublisher, config.outboxPollInterval()));
            scheduledFutures.add(taskScheduler.scheduleWithFixedDelay(
                    this::runStreamConsumer, config.streamPollInterval()));
            scheduledFutures.add(taskScheduler.scheduleWithFixedDelay(
                    this::runExpirySweep, config.expiryPollInterval()));
            scheduledFutures.add(taskScheduler.scheduleWithFixedDelay(
                    this::runRecoverySweep, config.recoveryPollInterval()));
        }
    }

    @Override
    public void stop() {
        List<ScheduledFuture<?>> toCancel;
        synchronized (lifecycleMonitor) {
            if (!running) {
                return;
            }
            running = false;
            toCancel = new ArrayList<>(scheduledFutures);
            scheduledFutures.clear();
        }

        for (ScheduledFuture<?> future : toCancel) {
            if (future != null) {
                future.cancel(false);
            }
        }

        awaitInFlightJobs();
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public int getPhase() {
        return Integer.MAX_VALUE;
    }

    private void runOutboxPublisher() {
        runJob("outbox-publisher", outboxInFlight, () -> outboxDispatchPublisher.publishNextBatch(
                config.workerId(),
                config.outboxBatchSize(),
                config.outboxLeaseDuration(),
                config.outboxRetryDelay()));
    }

    private void runStreamConsumer() {
        runJob("stream-consumer", streamInFlight, () -> dispatchStreamConsumer.consumeBatch(
                RedisStreamConstants.DISPATCH_STREAM_KEY,
                config.consumerGroup(),
                config.consumerName(),
                config.streamBatchSize(),
                config.streamBlockTimeout(),
                config.streamMinIdleTime(),
                dispatchService::handleStreamEvent));
    }

    private void runExpirySweep() {
        runJob("expiry-sweep", expiryInFlight, () -> dispatchService.expirePendingOffers(config.expiryBatchSize()));
    }

    private void runRecoverySweep() {
        runJob("recovery-sweep", recoveryInFlight,
                () -> dispatchService.recoverUndispatchedOrders(config.recoveryBatchSize()));
    }

    private void runJob(String jobName, AtomicBoolean inFlight, Runnable action) {
        if (!running || !inFlight.compareAndSet(false, true)) {
            return;
        }
        synchronized (lifecycleMonitor) {
            if (!running) {
                inFlight.set(false);
                return;
            }
            activeJobs++;
        }
        try {
            action.run();
        } catch (RuntimeException exception) {
            LOGGER.warn("Dispatch worker job {} failed with {}", jobName, exception.getClass().getSimpleName());
        } finally {
            inFlight.set(false);
            synchronized (lifecycleMonitor) {
                activeJobs--;
                if (activeJobs == 0) {
                    lifecycleMonitor.notifyAll();
                }
            }
        }
    }

    private void awaitInFlightJobs() {
        long deadlineNanos = System.nanoTime() + SHUTDOWN_TIMEOUT.toNanos();
        synchronized (lifecycleMonitor) {
            while (activeJobs > 0) {
                long remainingNanos = deadlineNanos - System.nanoTime();
                if (remainingNanos <= 0) {
                    LOGGER.warn("Timed out waiting for {} active dispatch worker job(s) to finish", activeJobs);
                    break;
                }
                long waitMillis = remainingNanos / 1_000_000L;
                int waitNanos = (int) (remainingNanos % 1_000_000L);
                try {
                    lifecycleMonitor.wait(waitMillis, waitNanos);
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
    }
}
