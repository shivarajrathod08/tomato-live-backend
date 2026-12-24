package com.tomatolive.shared.messaging;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.RedisStreamCommands.XClaimOptions;
import org.springframework.data.redis.connection.RedisStreamCommands.XPendingOptions;
import org.springframework.data.redis.connection.stream.ByteRecord;
import org.springframework.data.redis.connection.stream.PendingMessage;
import org.springframework.data.redis.connection.stream.PendingMessages;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.stereotype.Component;

@Component
public class RedisStreamClient {

    private static final String BUSYGROUP_ERROR = "BUSYGROUP";
    private static final String NOGROUP_ERROR = "NOGROUP";
    private static final Duration MIN_POSITIVE_BLOCK_TIMEOUT = Duration.ofMillis(1);
    private static final Duration MAX_BLOCK_TIMEOUT = Duration.ofMillis(Long.MAX_VALUE);
    private static final int MAX_CAUSE_DEPTH = 16;
    private static final int MAX_PENDING_SCAN_PAGES = 10;

    private final RedisConnectionFactory connectionFactory;

    public RedisStreamClient(RedisConnectionFactory connectionFactory) {
        if (connectionFactory == null) {
            throw new IllegalArgumentException("RedisConnectionFactory must not be null.");
        }
        this.connectionFactory = connectionFactory;
    }

    public String publish(String streamKey, StreamEventMessage message) {
        requireNonBlank(streamKey, "streamKey");
        if (message == null) {
            throw new IllegalArgumentException("Stream event message must not be null.");
        }
        byte[] keyBytes = encodeUtf8(streamKey);
        Map<byte[], byte[]> fieldBytes = encodeFields(message.toFieldMap());
        ByteRecord record = StreamRecords.rawBytes(fieldBytes).withStreamKey(keyBytes);
        try (RedisConnection connection = connectionFactory.getConnection()) {
            RecordId recordId = connection.streamCommands().xAdd(record);
            if (recordId == null || recordId.getValue() == null || recordId.getValue().isBlank()) {
                throw new RedisStreamException("Redis did not return a record ID for stream " + streamKey + ".");
            }
            return recordId.getValue();
        } catch (RedisStreamException exception) {
            throw exception;
        } catch (RuntimeException exception) {
            throw new RedisStreamException(
                    "Failed to publish event to Redis stream " + streamKey
                            + " (" + exception.getClass().getSimpleName() + ").");
        }
    }

    public void ensureConsumerGroup(String streamKey, String groupName) {
        requireNonBlank(streamKey, "streamKey");
        requireNonBlank(groupName, "groupName");
        byte[] keyBytes = encodeUtf8(streamKey);
        try (RedisConnection connection = connectionFactory.getConnection()) {
            connection.streamCommands().xGroupCreate(keyBytes, groupName, ReadOffset.from("0-0"), true);
        } catch (RuntimeException exception) {
            if (isRedisProtocolError(exception, BUSYGROUP_ERROR)) {
                return;
            }
            throw new RedisStreamException(
                    "Failed to ensure consumer group " + groupName + " on Redis stream " + streamKey
                            + " (" + exception.getClass().getSimpleName() + ").");
        }
    }

    public List<StreamEventRecord> readGroup(
            String streamKey,
            String groupName,
            String consumerName,
            int count,
            Duration blockTimeout) {
        List<ByteRecord> rawRecords = executeReadGroup(streamKey, groupName, consumerName, count, blockTimeout);
        if (rawRecords == null || rawRecords.isEmpty()) {
            return List.of();
        }
        List<StreamEventRecord> records = new ArrayList<>(rawRecords.size());
        for (ByteRecord rawRecord : rawRecords) {
            records.add(decodeRecord(streamKey, rawRecord));
        }
        return records;
    }

    public StreamBatch readGroupBatch(
            String streamKey,
            String groupName,
            String consumerName,
            int count,
            Duration blockTimeout) {
        return decodeBatch(streamKey, executeReadGroup(streamKey, groupName, consumerName, count, blockTimeout));
    }

    private List<ByteRecord> executeReadGroup(
            String streamKey,
            String groupName,
            String consumerName,
            int count,
            Duration blockTimeout) {
        requireNonBlank(streamKey, "streamKey");
        requireNonBlank(groupName, "groupName");
        requireNonBlank(consumerName, "consumerName");
        if (count <= 0) {
            throw new IllegalArgumentException("Read count must be positive.");
        }
        validateTimeoutDuration(blockTimeout, "Block timeout");
        byte[] keyBytes = encodeUtf8(streamKey);
        StreamReadOptions options = StreamReadOptions.empty().count(count);
        if (!blockTimeout.isZero()) {
            options = options.block(blockTimeout);
        }
        StreamOffset<byte[]> offset = StreamOffset.create(keyBytes, ReadOffset.lastConsumed());
        try (RedisConnection connection = connectionFactory.getConnection()) {
            return readGroupRecords(connection, groupName, consumerName, options, offset);
        } catch (RuntimeException exception) {
            if (isRedisProtocolError(exception, NOGROUP_ERROR)) {
                throw new RedisStreamException(
                        "Missing Redis stream or consumer group " + groupName + " for stream " + streamKey + ".");
            }
            throw new RedisStreamException(
                    "Failed to read consumer group " + groupName + " from Redis stream " + streamKey
                            + " (" + exception.getClass().getSimpleName() + ").");
        }
    }

    public StreamBatch claimIdlePendingBatch(
            String streamKey,
            String groupName,
            String consumerName,
            Duration minIdleTime,
            int count) {
        requireNonBlank(streamKey, "streamKey");
        requireNonBlank(groupName, "groupName");
        requireNonBlank(consumerName, "consumerName");
        validateTimeoutDuration(minIdleTime, "Min idle time");
        if (count <= 0) {
            throw new IllegalArgumentException("Claim count must be positive.");
        }
        byte[] keyBytes = encodeUtf8(streamKey);
        try (RedisConnection connection = connectionFactory.getConnection()) {
            List<RecordId> eligibleIds = findEligiblePendingIds(connection, keyBytes, groupName, minIdleTime, count);
            if (eligibleIds.isEmpty()) {
                return new StreamBatch(List.of(), 0);
            }
            List<ByteRecord> claimed = connection.streamCommands().xClaim(
                    keyBytes, groupName, consumerName, XClaimOptions.minIdle(minIdleTime).ids(eligibleIds));
            return decodeBatch(streamKey, claimed);
        } catch (RuntimeException exception) {
            if (isRedisProtocolError(exception, NOGROUP_ERROR)) {
                throw new RedisStreamException(
                        "Missing Redis stream or consumer group " + groupName + " for stream " + streamKey + ".");
            }
            throw new RedisStreamException(
                    "Failed to claim idle pending records for group " + groupName + " on Redis stream " + streamKey
                            + " (" + exception.getClass().getSimpleName() + ").");
        }
    }

    private List<RecordId> findEligiblePendingIds(
            RedisConnection connection,
            byte[] keyBytes,
            String groupName,
            Duration minIdleTime,
            int count) {
        List<RecordId> eligibleIds = new ArrayList<>(count);
        Range<String> currentRange = Range.unbounded();
        String previousLastId = null;

        for (int page = 0; page < MAX_PENDING_SCAN_PAGES && eligibleIds.size() < count; page++) {
            PendingMessages pending = connection.streamCommands().xPending(
                    keyBytes, groupName, XPendingOptions.range(currentRange, (long) count));
            if (pending == null || pending.isEmpty()) {
                break;
            }
            for (PendingMessage message : pending) {
                Duration elapsed = message.getElapsedTimeSinceLastDelivery();
                if (elapsed != null && elapsed.compareTo(minIdleTime) >= 0) {
                    eligibleIds.add(message.getId());
                    if (eligibleIds.size() == count) {
                        break;
                    }
                }
            }
            if (pending.size() < count) {
                break;
            }
            String lastId = pending.get(pending.size() - 1).getIdAsString();
            if (lastId == null || lastId.isBlank() || lastId.equals(previousLastId)) {
                break;
            }
            previousLastId = lastId;
            currentRange = Range.from(Range.Bound.exclusive(lastId)).to(Range.Bound.unbounded());
        }
        return eligibleIds;
    }

    public boolean acknowledge(String streamKey, String groupName, String recordId) {
        requireNonBlank(streamKey, "streamKey");
        requireNonBlank(groupName, "groupName");
        requireNonBlank(recordId, "recordId");
        byte[] keyBytes = encodeUtf8(streamKey);
        try (RedisConnection connection = connectionFactory.getConnection()) {
            Long acknowledged = connection.streamCommands().xAck(keyBytes, groupName, RecordId.of(recordId));
            return acknowledged != null && acknowledged > 0L;
        } catch (RuntimeException exception) {
            throw new RedisStreamException(
                    "Failed to acknowledge record on Redis stream " + streamKey + " for group " + groupName
                            + " (" + exception.getClass().getSimpleName() + ").");
        }
    }

    public int processNextBatch(
            String streamKey,
            String groupName,
            String consumerName,
            int count,
            Duration blockTimeout,
            Consumer<StreamEventRecord> handler) {
        if (handler == null) {
            throw new IllegalArgumentException("Stream event handler must not be null.");
        }
        List<StreamEventRecord> records = readGroup(streamKey, groupName, consumerName, count, blockTimeout);
        int acknowledgedCount = 0;
        for (StreamEventRecord record : records) {
            handler.accept(record);
            if (acknowledge(streamKey, groupName, record.recordId())) {
                acknowledgedCount++;
            }
        }
        return acknowledgedCount;
    }

    @SuppressWarnings("unchecked")
    private static List<ByteRecord> readGroupRecords(
            RedisConnection connection,
            String groupName,
            String consumerName,
            StreamReadOptions options,
            StreamOffset<byte[]> streamOffset) {
        return connection.streamCommands().xReadGroup(
                org.springframework.data.redis.connection.stream.Consumer.from(groupName, consumerName),
                options,
                streamOffset);
    }

    private StreamBatch decodeBatch(String streamKey, List<ByteRecord> rawRecords) {
        if (rawRecords == null || rawRecords.isEmpty()) {
            return new StreamBatch(List.of(), 0);
        }
        List<StreamEventRecord> validRecords = new ArrayList<>(rawRecords.size());
        int malformedCount = 0;
        for (ByteRecord rawRecord : rawRecords) {
            if (rawRecord == null) {
                malformedCount++;
                continue;
            }
            try {
                validRecords.add(decodeRecord(streamKey, rawRecord));
            } catch (RedisStreamException exception) {
                malformedCount++;
            }
        }
        return new StreamBatch(validRecords, malformedCount);
    }

    private StreamEventRecord decodeRecord(String streamKey, ByteRecord rawRecord) {
        RecordId recordId = rawRecord.getId();
        if (recordId == null || recordId.getValue() == null || recordId.getValue().isBlank()) {
            throw new RedisStreamException("Malformed record without ID on Redis stream " + streamKey + ".");
        }
        try {
            StreamEventMessage message = StreamEventMessage.fromFieldMap(decodeFields(rawRecord.getValue()));
            return new StreamEventRecord(recordId.getValue(), streamKey, message);
        } catch (IllegalArgumentException exception) {
            throw new RedisStreamException(
                    "Malformed event message on Redis stream " + streamKey + ": " + exception.getMessage());
        }
    }

    private static Map<byte[], byte[]> encodeFields(Map<String, String> fields) {
        Map<byte[], byte[]> encoded = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : fields.entrySet()) {
            encoded.put(encodeUtf8(entry.getKey()), encodeUtf8(entry.getValue()));
        }
        return encoded;
    }

    private static Map<String, String> decodeFields(Map<byte[], byte[]> fields) {
        Map<String, String> decoded = new LinkedHashMap<>();
        for (Map.Entry<byte[], byte[]> entry : fields.entrySet()) {
            decoded.put(decodeUtf8(entry.getKey()), decodeUtf8(entry.getValue()));
        }
        return decoded;
    }

    private static byte[] encodeUtf8(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static String decodeUtf8(byte[] value) {
        return value == null ? null : new String(value, StandardCharsets.UTF_8);
    }

    private static void requireNonBlank(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank.");
        }
    }

    static void validateTimeoutDuration(Duration duration, String label) {
        if (duration == null || duration.isNegative()) {
            throw new IllegalArgumentException(label + " must not be null or negative.");
        }
        if (!duration.isZero() && duration.compareTo(MIN_POSITIVE_BLOCK_TIMEOUT) < 0) {
            throw new IllegalArgumentException(label + " must be zero or at least 1 millisecond.");
        }
        if (duration.compareTo(MAX_BLOCK_TIMEOUT) > 0) {
            throw new IllegalArgumentException(label + " exceeds maximum supported milliseconds.");
        }
    }

    private static boolean isRedisProtocolError(Throwable throwable, String token) {
        Throwable current = throwable;
        for (int depth = 0; current != null && depth < MAX_CAUSE_DEPTH; depth++) {
            String message = current.getMessage();
            if (message != null) {
                String trimmed = message.trim();
                if (trimmed.equals(token) || trimmed.startsWith(token + " ")) {
                    return true;
                }
            }
            current = current.getCause();
        }
        return false;
    }
}
