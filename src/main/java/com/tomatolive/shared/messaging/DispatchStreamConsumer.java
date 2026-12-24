package com.tomatolive.shared.messaging;

import java.time.Duration;
import java.util.List;

public class DispatchStreamConsumer {

    private final RedisStreamClient redisStreamClient;

    public DispatchStreamConsumer(RedisStreamClient redisStreamClient) {
        if (redisStreamClient == null) {
            throw new IllegalArgumentException("RedisStreamClient must not be null.");
        }
        this.redisStreamClient = redisStreamClient;
    }

    public StreamConsumeResult consumeBatch(
            String streamKey,
            String groupName,
            String consumerName,
            int batchSize,
            Duration blockTimeout,
            Duration minIdleTime,
            StreamEventHandler handler) {
        if (streamKey == null || streamKey.isBlank()) {
            throw new IllegalArgumentException("streamKey must not be blank.");
        }
        if (groupName == null || groupName.isBlank()) {
            throw new IllegalArgumentException("groupName must not be blank.");
        }
        if (consumerName == null || consumerName.isBlank()) {
            throw new IllegalArgumentException("consumerName must not be blank.");
        }
        if (batchSize <= 0) {
            throw new IllegalArgumentException("batchSize must be positive.");
        }
        RedisStreamClient.validateTimeoutDuration(blockTimeout, "Block timeout");
        RedisStreamClient.validateTimeoutDuration(minIdleTime, "Min idle time");
        if (handler == null) {
            throw new IllegalArgumentException("Stream event handler must not be null.");
        }

        redisStreamClient.ensureConsumerGroup(streamKey, groupName);

        StreamBatch reclaimed = redisStreamClient.claimIdlePendingBatch(
                streamKey, groupName, consumerName, minIdleTime, batchSize);
        int acknowledgedCount = 0;
        int failedCount = 0;
        int malformedCount = reclaimed.malformedCount();

        int[] reclaimedOutcome = processRecords(streamKey, groupName, reclaimed.records(), handler);
        acknowledgedCount += reclaimedOutcome[0];
        failedCount += reclaimedOutcome[1];

        int remaining = batchSize - (reclaimed.records().size() + reclaimed.malformedCount());
        if (remaining > 0) {
            StreamBatch fresh = redisStreamClient.readGroupBatch(
                    streamKey, groupName, consumerName, remaining, blockTimeout);
            malformedCount += fresh.malformedCount();
            int[] freshOutcome = processRecords(streamKey, groupName, fresh.records(), handler);
            acknowledgedCount += freshOutcome[0];
            failedCount += freshOutcome[1];
        }

        return new StreamConsumeResult(acknowledgedCount, failedCount, malformedCount);
    }

    private int[] processRecords(
            String streamKey,
            String groupName,
            List<StreamEventRecord> records,
            StreamEventHandler handler) {
        int acknowledged = 0;
        int failed = 0;
        for (StreamEventRecord record : records) {
            try {
                handler.handle(record);
            } catch (RuntimeException exception) {
                failed++;
                continue;
            }
            if (redisStreamClient.acknowledge(streamKey, groupName, record.recordId())) {
                acknowledged++;
            }
        }
        return new int[]{acknowledged, failed};
    }
}
