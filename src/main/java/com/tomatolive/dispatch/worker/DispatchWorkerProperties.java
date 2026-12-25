package com.tomatolive.dispatch.worker;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@ConfigurationProperties(prefix = "tomato.workers")
@Validated
public record DispatchWorkerProperties(
        boolean enabled,
        @NotBlank String workerId,
        @NotBlank String consumerGroup,
        @NotBlank String consumerName,
        @Positive int outboxBatchSize,
        @NotNull Duration outboxLeaseDuration,
        @NotNull Duration outboxRetryDelay,
        @NotNull Duration outboxPollInterval,
        @Positive int streamBatchSize,
        @NotNull Duration streamBlockTimeout,
        @NotNull Duration streamMinIdleTime,
        @NotNull Duration streamPollInterval,
        @Positive int expiryBatchSize,
        @NotNull Duration expiryPollInterval,
        @Positive int recoveryBatchSize,
        @NotNull Duration recoveryPollInterval) {

    public DispatchWorkerConfig toConfig() {
        return new DispatchWorkerConfig(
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
                recoveryBatchSize,
                recoveryPollInterval);
    }
}
