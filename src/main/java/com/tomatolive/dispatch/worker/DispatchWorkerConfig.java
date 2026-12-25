package com.tomatolive.dispatch.worker;

import java.time.Duration;

public record DispatchWorkerConfig(
        String workerId,
        String consumerGroup,
        String consumerName,
        int outboxBatchSize,
        Duration outboxLeaseDuration,
        Duration outboxRetryDelay,
        Duration outboxPollInterval,
        int streamBatchSize,
        Duration streamBlockTimeout,
        Duration streamMinIdleTime,
        Duration streamPollInterval,
        int expiryBatchSize,
        Duration expiryPollInterval,
        int recoveryBatchSize,
        Duration recoveryPollInterval) {

    public static final int DEFAULT_RECOVERY_BATCH_SIZE = 100;
    public static final Duration DEFAULT_RECOVERY_POLL_INTERVAL = Duration.ofSeconds(5);

    public DispatchWorkerConfig {
        requireNonBlank(workerId, "workerId");
        requireNonBlank(consumerGroup, "consumerGroup");
        requireNonBlank(consumerName, "consumerName");
        requirePositive(outboxBatchSize, "outboxBatchSize");
        requirePositiveDuration(outboxLeaseDuration, "outboxLeaseDuration");
        requireNonNegativeDuration(outboxRetryDelay, "outboxRetryDelay");
        requirePositiveDuration(outboxPollInterval, "outboxPollInterval");
        requirePositive(streamBatchSize, "streamBatchSize");
        requireNonNegativeDuration(streamBlockTimeout, "streamBlockTimeout");
        requirePositiveDuration(streamMinIdleTime, "streamMinIdleTime");
        requirePositiveDuration(streamPollInterval, "streamPollInterval");
        requirePositive(expiryBatchSize, "expiryBatchSize");
        requirePositiveDuration(expiryPollInterval, "expiryPollInterval");
        requirePositive(recoveryBatchSize, "recoveryBatchSize");
        requirePositiveDuration(recoveryPollInterval, "recoveryPollInterval");
    }

    public DispatchWorkerConfig(
            String workerId,
            String consumerGroup,
            String consumerName,
            int outboxBatchSize,
            Duration outboxLeaseDuration,
            Duration outboxRetryDelay,
            Duration outboxPollInterval,
            int streamBatchSize,
            Duration streamBlockTimeout,
            Duration streamMinIdleTime,
            Duration streamPollInterval,
            int expiryBatchSize,
            Duration expiryPollInterval) {
        this(
                workerId,
                consumerGroup,
                consumerName,
                outboxBatchSize,
                outboxLeaseDuration,
                outboxRetryDelay,
                outboxPollInterval,
                streamBatchSize,
                streamBlockTimeout,
                streamMinIdleTime,
                streamPollInterval,
                expiryBatchSize,
                expiryPollInterval,
                DEFAULT_RECOVERY_BATCH_SIZE,
                DEFAULT_RECOVERY_POLL_INTERVAL);
    }

    private static void requireNonBlank(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank.");
        }
    }

    private static void requirePositive(int value, String name) {
        if (value <= 0) {
            throw new IllegalArgumentException(name + " must be positive.");
        }
    }

    private static void requirePositiveDuration(Duration value, String name) {
        if (value == null || value.isZero() || value.isNegative()) {
            throw new IllegalArgumentException(name + " must be positive.");
        }
    }

    private static void requireNonNegativeDuration(Duration value, String name) {
        if (value == null || value.isNegative()) {
            throw new IllegalArgumentException(name + " must not be null or negative.");
        }
    }
}
