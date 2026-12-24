package com.tomatolive.shared.messaging;

import com.tomatolive.shared.persistence.OutboxEventRecord;
import com.tomatolive.shared.persistence.OutboxEventRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.springframework.stereotype.Component;

@Component
public class OutboxDispatchPublisher {

    private final OutboxEventRepository outboxEventRepository;
    private final RedisStreamClient redisStreamClient;
    private final Clock clock;

    public OutboxDispatchPublisher(
            OutboxEventRepository outboxEventRepository,
            RedisStreamClient redisStreamClient,
            Clock clock) {
        if (outboxEventRepository == null) {
            throw new IllegalArgumentException("OutboxEventRepository must not be null.");
        }
        if (redisStreamClient == null) {
            throw new IllegalArgumentException("RedisStreamClient must not be null.");
        }
        if (clock == null) {
            throw new IllegalArgumentException("Clock must not be null.");
        }
        this.outboxEventRepository = outboxEventRepository;
        this.redisStreamClient = redisStreamClient;
        this.clock = clock;
    }

    public int publishNextBatch(
            String workerId,
            int batchSize,
            Duration leaseDuration,
            Duration retryDelay) {
        if (workerId == null || workerId.isBlank()) {
            throw new IllegalArgumentException("workerId must not be blank.");
        }
        if (batchSize <= 0) {
            throw new IllegalArgumentException("batchSize must be positive.");
        }
        if (leaseDuration == null || leaseDuration.isZero() || leaseDuration.isNegative()) {
            throw new IllegalArgumentException("leaseDuration must be positive.");
        }
        if (retryDelay == null || retryDelay.isNegative()) {
            throw new IllegalArgumentException("retryDelay must not be null or negative.");
        }

        Instant now = clock.instant();
        List<OutboxEventRecord> claimed = outboxEventRepository.claimPendingBatch(
                workerId, batchSize, now, leaseDuration);
        int publishedCount = 0;
        Instant nextAttemptAt = now.plus(retryDelay);

        for (OutboxEventRecord record : claimed) {
            StreamEventMessage message;
            try {
                message = new StreamEventMessage(
                        record.id(),
                        record.aggregateType(),
                        record.aggregateId(),
                        record.eventType(),
                        record.payloadJson(),
                        record.createdAt());
            } catch (IllegalArgumentException exception) {
                outboxEventRepository.markRetryableFailure(
                        record.id(),
                        record.lockToken(),
                        nextAttemptAt,
                        "Malformed outbox event: " + exception.getMessage());
                continue;
            }

            String streamRecordId;
            try {
                streamRecordId = redisStreamClient.publish(RedisStreamConstants.DISPATCH_STREAM_KEY, message);
            } catch (RuntimeException exception) {
                outboxEventRepository.markRetryableFailure(
                        record.id(),
                        record.lockToken(),
                        nextAttemptAt,
                        "Redis publish failed (" + exception.getClass().getSimpleName() + ").");
                continue;
            }

            if (outboxEventRepository.markPublished(
                    record.id(), record.lockToken(), streamRecordId, clock.instant())) {
                publishedCount++;
            }
        }
        return publishedCount;
    }
}
