package com.tomatolive.shared.messaging;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Map;
import java.util.UUID;

public record StreamEventMessage(
        UUID eventId,
        String aggregateType,
        UUID aggregateId,
        String eventType,
        String payloadJson,
        Instant createdAt) {

    public StreamEventMessage {
        if (eventId == null) {
            throw new IllegalArgumentException("Stream event field event_id must not be null.");
        }
        requireNonBlank(aggregateType, RedisStreamConstants.FIELD_AGGREGATE_TYPE);
        if (aggregateId == null) {
            throw new IllegalArgumentException("Stream event field aggregate_id must not be null.");
        }
        requireNonBlank(eventType, RedisStreamConstants.FIELD_EVENT_TYPE);
        requireNonBlank(payloadJson, RedisStreamConstants.FIELD_PAYLOAD);
        if (createdAt == null) {
            throw new IllegalArgumentException("Stream event field created_at must not be null.");
        }
    }

    public Map<String, String> toFieldMap() {
        return Map.of(
                RedisStreamConstants.FIELD_EVENT_ID, eventId.toString(),
                RedisStreamConstants.FIELD_AGGREGATE_TYPE, aggregateType,
                RedisStreamConstants.FIELD_AGGREGATE_ID, aggregateId.toString(),
                RedisStreamConstants.FIELD_EVENT_TYPE, eventType,
                RedisStreamConstants.FIELD_PAYLOAD, payloadJson,
                RedisStreamConstants.FIELD_CREATED_AT, createdAt.toString());
    }

    public static StreamEventMessage fromFieldMap(Map<String, String> fields) {
        if (fields == null) {
            throw new IllegalArgumentException("Stream event fields must not be null.");
        }
        UUID eventId = parseUuid(fields, RedisStreamConstants.FIELD_EVENT_ID);
        String aggregateType = requireNonBlankField(fields, RedisStreamConstants.FIELD_AGGREGATE_TYPE);
        UUID aggregateId = parseUuid(fields, RedisStreamConstants.FIELD_AGGREGATE_ID);
        String eventType = requireNonBlankField(fields, RedisStreamConstants.FIELD_EVENT_TYPE);
        String payloadJson = requireNonBlankField(fields, RedisStreamConstants.FIELD_PAYLOAD);
        Instant createdAt = parseInstant(fields, RedisStreamConstants.FIELD_CREATED_AT);
        return new StreamEventMessage(eventId, aggregateType, aggregateId, eventType, payloadJson, createdAt);
    }

    @Override
    public String toString() {
        return "StreamEventMessage[eventId=" + eventId
                + ", aggregateType=" + aggregateType
                + ", aggregateId=" + aggregateId
                + ", eventType=" + eventType
                + ", payload=[REDACTED]"
                + ", createdAt=" + createdAt + "]";
    }

    private static String requireNonBlankField(Map<String, String> fields, String fieldName) {
        String value = fields.get(fieldName);
        requireNonBlank(value, fieldName);
        return value;
    }

    private static void requireNonBlank(String value, String fieldName) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Stream event field " + fieldName + " must not be blank.");
        }
    }

    private static UUID parseUuid(Map<String, String> fields, String fieldName) {
        String value = requireNonBlankField(fields, fieldName);
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException("Stream event field " + fieldName + " must be a valid UUID.");
        }
    }

    private static Instant parseInstant(Map<String, String> fields, String fieldName) {
        String value = requireNonBlankField(fields, fieldName);
        try {
            return Instant.parse(value);
        } catch (DateTimeParseException exception) {
            throw new IllegalArgumentException("Stream event field " + fieldName + " must be a valid ISO-8601 instant.");
        }
    }
}
