package com.tomatolive.shared.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.RedisSystemException;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.RedisStreamCommands;
import org.springframework.data.redis.connection.stream.ReadOffset;

class RedisStreamsContractTest {

    private static final String SECRET_PAYLOAD = "{\"orderId\":\"ord-1\",\"token\":\"super-secret-token\"}";
    private static final String SECRET_CREDENTIAL = "redis-test-secret-credential";

    @Test
    void definesStableDispatchStreamKeyAndOutboxFieldConstants() {
        assertThat(RedisStreamConstants.DISPATCH_STREAM_KEY).isEqualTo("tomato:dispatch:events");
        assertThat(RedisStreamConstants.FIELD_EVENT_ID).isEqualTo("event_id");
        assertThat(RedisStreamConstants.FIELD_AGGREGATE_TYPE).isEqualTo("aggregate_type");
        assertThat(RedisStreamConstants.FIELD_AGGREGATE_ID).isEqualTo("aggregate_id");
        assertThat(RedisStreamConstants.FIELD_EVENT_TYPE).isEqualTo("event_type");
        assertThat(RedisStreamConstants.FIELD_PAYLOAD).isEqualTo("payload");
        assertThat(RedisStreamConstants.FIELD_CREATED_AT).isEqualTo("created_at");
    }

    @Test
    void serializesAndDeserializesOutboxEventMessagePreservingIdentityAndPayload() {
        UUID eventId = UUID.fromString("11111111-1111-1111-1111-111111111111");
        UUID aggregateId = UUID.fromString("22222222-2222-2222-2222-222222222222");
        Instant createdAt = Instant.parse("2026-12-24T10:15:30Z");
        String payload = "{\"paymentId\":\"33333333-3333-3333-3333-333333333333\"}";

        StreamEventMessage message = new StreamEventMessage(
                eventId, "ORDER", aggregateId, "ORDER_PAYMENT_SUCCEEDED", payload, createdAt);
        Map<String, String> fields = message.toFieldMap();

        assertThat(fields).containsOnly(
                Map.entry("event_id", eventId.toString()),
                Map.entry("aggregate_type", "ORDER"),
                Map.entry("aggregate_id", aggregateId.toString()),
                Map.entry("event_type", "ORDER_PAYMENT_SUCCEEDED"),
                Map.entry("payload", payload),
                Map.entry("created_at", createdAt.toString()));

        assertThat(StreamEventMessage.fromFieldMap(fields)).isEqualTo(message);
    }

    @Test
    void redactsPayloadFromMessageToStringAndValidationErrors() {
        UUID eventId = UUID.randomUUID();
        UUID aggregateId = UUID.randomUUID();
        Instant createdAt = Instant.parse("2026-12-24T10:15:30Z");

        StreamEventMessage message = new StreamEventMessage(
                eventId, "ORDER", aggregateId, "ORDER_READY_FOR_DISPATCH", SECRET_PAYLOAD, createdAt);

        assertThat(message.toString())
                .contains("payload=[REDACTED]")
                .doesNotContain("super-secret-token");

        Map<String, String> invalidFields = new HashMap<>();
        invalidFields.put("event_id", "not-a-uuid");
        invalidFields.put("aggregate_type", "ORDER");
        invalidFields.put("aggregate_id", aggregateId.toString());
        invalidFields.put("event_type", "ORDER_READY_FOR_DISPATCH");
        invalidFields.put("payload", SECRET_PAYLOAD);
        invalidFields.put("created_at", createdAt.toString());

        assertThatThrownBy(() -> StreamEventMessage.fromFieldMap(invalidFields))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("event_id")
                .hasMessageNotContaining("super-secret-token");
    }

    @Test
    void rejectsNullOrBlankRequiredFieldsWhenConstructingMessage() {
        UUID eventId = UUID.randomUUID();
        UUID aggregateId = UUID.randomUUID();
        Instant createdAt = Instant.parse("2026-12-24T10:15:30Z");

        assertThatThrownBy(() -> new StreamEventMessage(null, "ORDER", aggregateId, "EVT", "{}", createdAt))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StreamEventMessage(eventId, "   ", aggregateId, "EVT", "{}", createdAt))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StreamEventMessage(eventId, "ORDER", null, "EVT", "{}", createdAt))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StreamEventMessage(eventId, "ORDER", aggregateId, "  ", "{}", createdAt))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StreamEventMessage(eventId, "ORDER", aggregateId, "EVT", "   ", createdAt))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StreamEventMessage(eventId, "ORDER", aggregateId, "EVT", "{}", null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsMissingOrMalformedFieldsWhenDeserializingFieldMap() {
        UUID eventId = UUID.randomUUID();
        UUID aggregateId = UUID.randomUUID();
        Instant createdAt = Instant.parse("2026-12-24T10:15:30Z");

        Map<String, String> missingEventType = new HashMap<>();
        missingEventType.put("event_id", eventId.toString());
        missingEventType.put("aggregate_type", "ORDER");
        missingEventType.put("aggregate_id", aggregateId.toString());
        missingEventType.put("payload", SECRET_PAYLOAD);
        missingEventType.put("created_at", createdAt.toString());

        assertThatThrownBy(() -> StreamEventMessage.fromFieldMap(missingEventType))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("event_type")
                .hasMessageNotContaining("super-secret-token");

        Map<String, String> invalidTimestamp = new HashMap<>(missingEventType);
        invalidTimestamp.put("event_type", "ORDER_PAYMENT_SUCCEEDED");
        invalidTimestamp.put("created_at", "not-a-timestamp");

        assertThatThrownBy(() -> StreamEventMessage.fromFieldMap(invalidTimestamp))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("created_at")
                .hasMessageNotContaining("super-secret-token");
    }

    @Test
    void acknowledgesMessageOnlyAfterSuccessfulProcessing() {
        StreamEventMessage message = new StreamEventMessage(
                UUID.randomUUID(),
                "ORDER",
                UUID.randomUUID(),
                "ORDER_READY_FOR_DISPATCH",
                "{\"ok\":true}",
                Instant.parse("2026-12-24T10:15:30Z"));
        StreamEventRecord streamRecord = new StreamEventRecord(
                "1735030000000-0", RedisStreamConstants.DISPATCH_STREAM_KEY, message);

        RedisStreamClient spiedClient = spy(new RedisStreamClient(mock(RedisConnectionFactory.class)));
        doReturn(List.of(streamRecord)).when(spiedClient)
                .readGroup(anyString(), anyString(), anyString(), anyInt(), any(Duration.class));
        doReturn(true).when(spiedClient).acknowledge(anyString(), anyString(), anyString());

        List<String> events = new ArrayList<>();
        int processed = spiedClient.processNextBatch(
                RedisStreamConstants.DISPATCH_STREAM_KEY,
                "dispatch-workers",
                "worker-1",
                10,
                Duration.ZERO,
                record -> events.add("handled"));

        assertThat(processed).isEqualTo(1);
        assertThat(events).containsExactly("handled");
        InOrder order = inOrder(spiedClient);
        order.verify(spiedClient).readGroup(
                RedisStreamConstants.DISPATCH_STREAM_KEY, "dispatch-workers", "worker-1", 10, Duration.ZERO);
        order.verify(spiedClient).acknowledge(
                RedisStreamConstants.DISPATCH_STREAM_KEY, "dispatch-workers", "1735030000000-0");
    }

    @Test
    void doesNotAcknowledgeMessageWhenHandlerFails() {
        StreamEventMessage message = new StreamEventMessage(
                UUID.randomUUID(),
                "ORDER",
                UUID.randomUUID(),
                "ORDER_READY_FOR_DISPATCH",
                SECRET_PAYLOAD,
                Instant.parse("2026-12-24T10:15:30Z"));
        StreamEventRecord streamRecord = new StreamEventRecord(
                "1735030000000-1", RedisStreamConstants.DISPATCH_STREAM_KEY, message);

        RedisStreamClient spiedClient = spy(new RedisStreamClient(mock(RedisConnectionFactory.class)));
        doReturn(List.of(streamRecord)).when(spiedClient)
                .readGroup(anyString(), anyString(), anyString(), anyInt(), any(Duration.class));

        assertThatThrownBy(() -> spiedClient.processNextBatch(
                RedisStreamConstants.DISPATCH_STREAM_KEY,
                "dispatch-workers",
                "worker-1",
                10,
                Duration.ZERO,
                record -> {
                    throw new IllegalStateException("simulated processing failure");
                }))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("simulated processing failure");

        verify(spiedClient, never()).acknowledge(anyString(), anyString(), anyString());
    }

    @Test
    void wrapsRedisFailureWithoutLeakingPayloadOrCredentials() {
        RedisConnectionFactory connectionFactory = mock(RedisConnectionFactory.class);
        when(connectionFactory.getConnection())
                .thenThrow(new RedisConnectionFailureException("connection refused auth=" + SECRET_CREDENTIAL));

        RedisStreamClient client = new RedisStreamClient(connectionFactory);
        StreamEventMessage message = new StreamEventMessage(
                UUID.randomUUID(),
                "ORDER",
                UUID.randomUUID(),
                "ORDER_PAYMENT_SUCCEEDED",
                SECRET_PAYLOAD,
                Instant.parse("2026-12-24T10:15:30Z"));

        assertThatThrownBy(() -> client.publish(RedisStreamConstants.DISPATCH_STREAM_KEY, message))
                .isInstanceOf(RedisStreamException.class)
                .hasMessageContaining(RedisStreamConstants.DISPATCH_STREAM_KEY)
                .hasMessageContaining("RedisConnectionFailureException")
                .hasMessageNotContaining("super-secret-token")
                .hasMessageNotContaining(SECRET_CREDENTIAL)
                .hasNoCause();
    }

    @Test
    void treatsOnlyExactBusyGroupErrorAsIdempotentConsumerGroupCreation() {
        RedisConnectionFactory connectionFactory = mock(RedisConnectionFactory.class);
        RedisConnection connection = mock(RedisConnection.class);
        RedisStreamCommands streamCommands = mock(RedisStreamCommands.class);
        when(connectionFactory.getConnection()).thenReturn(connection);
        when(connection.streamCommands()).thenReturn(streamCommands);
        RedisStreamClient client = new RedisStreamClient(connectionFactory);

        when(streamCommands.xGroupCreate(any(byte[].class), anyString(), any(ReadOffset.class), any(Boolean.class)))
                .thenThrow(new RedisSystemException(
                        "Error in execution",
                        new RuntimeException("BUSYGROUP Consumer Group name already exists")));

        assertThatCode(() -> client.ensureConsumerGroup(
                RedisStreamConstants.DISPATCH_STREAM_KEY, "dispatch-workers"))
                .doesNotThrowAnyException();

        when(streamCommands.xGroupCreate(any(byte[].class), anyString(), any(ReadOffset.class), any(Boolean.class)))
                .thenThrow(new RedisSystemException(
                        "Error in execution",
                        new RuntimeException("ERR failed on stream my-BUSYGROUP-stream " + SECRET_CREDENTIAL)));

        assertThatThrownBy(() -> client.ensureConsumerGroup(
                RedisStreamConstants.DISPATCH_STREAM_KEY, "dispatch-workers"))
                .isInstanceOf(RedisStreamException.class)
                .hasMessageContaining("dispatch-workers")
                .hasMessageNotContaining(SECRET_CREDENTIAL)
                .hasNoCause();
    }

    @Test
    void validatesStreamArgumentsBeforeTouchingRedis() {
        RedisConnectionFactory connectionFactory = mock(RedisConnectionFactory.class);
        RedisStreamClient client = new RedisStreamClient(connectionFactory);
        StreamEventMessage message = new StreamEventMessage(
                UUID.randomUUID(),
                "ORDER",
                UUID.randomUUID(),
                "ORDER_PAYMENT_SUCCEEDED",
                "{}",
                Instant.parse("2026-12-24T10:15:30Z"));

        assertThatThrownBy(() -> client.publish("   ", message))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> client.ensureConsumerGroup(RedisStreamConstants.DISPATCH_STREAM_KEY, " "))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> client.readGroup(
                RedisStreamConstants.DISPATCH_STREAM_KEY, "dispatch-workers", "worker-1", 0, Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> client.readGroup(
                RedisStreamConstants.DISPATCH_STREAM_KEY, "dispatch-workers", "worker-1", 1, Duration.ofMillis(-1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> client.readGroup(
                RedisStreamConstants.DISPATCH_STREAM_KEY, "dispatch-workers", "worker-1", 1, Duration.ofNanos(500_000)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> client.readGroup(
                RedisStreamConstants.DISPATCH_STREAM_KEY, "dispatch-workers", "worker-1", 1, Duration.ofSeconds(Long.MAX_VALUE)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> client.acknowledge(
                RedisStreamConstants.DISPATCH_STREAM_KEY, "dispatch-workers", ""))
                .isInstanceOf(IllegalArgumentException.class);

        verify(connectionFactory, never()).getConnection();
    }
}
