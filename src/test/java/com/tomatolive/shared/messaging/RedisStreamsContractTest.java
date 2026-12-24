package com.tomatolive.shared.messaging;

import static org.assertj.core.api.Assertions.assertThat;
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

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.connection.RedisConnectionFactory;

class RedisStreamsContractTest {

    private static final String CONSTANTS_CLASS = "com.tomatolive.shared.messaging.RedisStreamConstants";
    private static final String MESSAGE_CLASS = "com.tomatolive.shared.messaging.StreamEventMessage";
    private static final String RECORD_CLASS = "com.tomatolive.shared.messaging.StreamEventRecord";
    private static final String EXCEPTION_CLASS = "com.tomatolive.shared.messaging.RedisStreamException";
    private static final String CLIENT_CLASS = "com.tomatolive.shared.messaging.RedisStreamClient";
    private static final String SECRET_PAYLOAD = "{\"orderId\":\"ord-1\",\"token\":\"super-secret-token\"}";
    private static final String SECRET_CREDENTIAL = "redis-test-secret-credential";

    @Test
    void definesStableDispatchStreamKeyAndOutboxFieldConstants() {
        Class<?> constants = requireClass(CONSTANTS_CLASS);

        assertThat(readStaticString(constants, "DISPATCH_STREAM_KEY")).isEqualTo("tomato:dispatch:events");
        assertThat(readStaticString(constants, "FIELD_EVENT_ID")).isEqualTo("event_id");
        assertThat(readStaticString(constants, "FIELD_AGGREGATE_TYPE")).isEqualTo("aggregate_type");
        assertThat(readStaticString(constants, "FIELD_AGGREGATE_ID")).isEqualTo("aggregate_id");
        assertThat(readStaticString(constants, "FIELD_EVENT_TYPE")).isEqualTo("event_type");
        assertThat(readStaticString(constants, "FIELD_PAYLOAD")).isEqualTo("payload");
        assertThat(readStaticString(constants, "FIELD_CREATED_AT")).isEqualTo("created_at");
    }

    @Test
    @SuppressWarnings("unchecked")
    void serializesAndDeserializesOutboxEventMessagePreservingIdentityAndPayload() {
        Class<?> messageClass = requireClass(MESSAGE_CLASS);
        UUID eventId = UUID.fromString("11111111-1111-1111-1111-111111111111");
        UUID aggregateId = UUID.fromString("22222222-2222-2222-2222-222222222222");
        Instant createdAt = Instant.parse("2026-12-24T10:15:30Z");
        String payload = "{\"paymentId\":\"33333333-3333-3333-3333-333333333333\"}";

        Object message = newMessage(messageClass, eventId, "ORDER", aggregateId, "ORDER_PAYMENT_SUCCEEDED", payload, createdAt);
        Map<String, String> fields = (Map<String, String>) invokeMethod(message, "toFieldMap");

        assertThat(fields).containsOnly(
                Map.entry("event_id", eventId.toString()),
                Map.entry("aggregate_type", "ORDER"),
                Map.entry("aggregate_id", aggregateId.toString()),
                Map.entry("event_type", "ORDER_PAYMENT_SUCCEEDED"),
                Map.entry("payload", payload),
                Map.entry("created_at", createdAt.toString()));

        Object deserialized = invokeStaticMethod(messageClass, "fromFieldMap", new Class<?>[]{Map.class}, fields);
        assertThat(deserialized).isEqualTo(message);
    }

    @Test
    void redactsPayloadFromMessageToStringAndValidationErrors() {
        Class<?> messageClass = requireClass(MESSAGE_CLASS);
        UUID eventId = UUID.randomUUID();
        UUID aggregateId = UUID.randomUUID();
        Instant createdAt = Instant.parse("2026-12-24T10:15:30Z");

        Object message = newMessage(
                messageClass, eventId, "ORDER", aggregateId, "ORDER_READY_FOR_DISPATCH", SECRET_PAYLOAD, createdAt);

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

        assertThatThrownBy(() -> invokeStaticMethodUnwrapped(
                messageClass, "fromFieldMap", new Class<?>[]{Map.class}, invalidFields))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("event_id")
                .hasMessageNotContaining("super-secret-token");
    }

    @Test
    void rejectsNullOrBlankRequiredFieldsWhenConstructingMessage() {
        Class<?> messageClass = requireClass(MESSAGE_CLASS);
        UUID eventId = UUID.randomUUID();
        UUID aggregateId = UUID.randomUUID();
        Instant createdAt = Instant.parse("2026-12-24T10:15:30Z");

        assertThatThrownBy(() -> newMessageUnwrapped(messageClass, null, "ORDER", aggregateId, "EVT", "{}", createdAt))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> newMessageUnwrapped(messageClass, eventId, "   ", aggregateId, "EVT", "{}", createdAt))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> newMessageUnwrapped(messageClass, eventId, "ORDER", null, "EVT", "{}", createdAt))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> newMessageUnwrapped(messageClass, eventId, "ORDER", aggregateId, "  ", "{}", createdAt))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> newMessageUnwrapped(messageClass, eventId, "ORDER", aggregateId, "EVT", "   ", createdAt))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> newMessageUnwrapped(messageClass, eventId, "ORDER", aggregateId, "EVT", "{}", null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsMissingOrMalformedFieldsWhenDeserializingFieldMap() {
        Class<?> messageClass = requireClass(MESSAGE_CLASS);
        UUID eventId = UUID.randomUUID();
        UUID aggregateId = UUID.randomUUID();
        Instant createdAt = Instant.parse("2026-12-24T10:15:30Z");

        Map<String, String> missingEventType = new HashMap<>();
        missingEventType.put("event_id", eventId.toString());
        missingEventType.put("aggregate_type", "ORDER");
        missingEventType.put("aggregate_id", aggregateId.toString());
        missingEventType.put("payload", SECRET_PAYLOAD);
        missingEventType.put("created_at", createdAt.toString());

        assertThatThrownBy(() -> invokeStaticMethodUnwrapped(
                messageClass, "fromFieldMap", new Class<?>[]{Map.class}, missingEventType))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("event_type")
                .hasMessageNotContaining("super-secret-token");

        Map<String, String> invalidTimestamp = new HashMap<>(missingEventType);
        invalidTimestamp.put("event_type", "ORDER_PAYMENT_SUCCEEDED");
        invalidTimestamp.put("created_at", "not-a-timestamp");

        assertThatThrownBy(() -> invokeStaticMethodUnwrapped(
                messageClass, "fromFieldMap", new Class<?>[]{Map.class}, invalidTimestamp))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("created_at")
                .hasMessageNotContaining("super-secret-token");
    }

    @Test
    void acknowledgesMessageOnlyAfterSuccessfulProcessing() {
        Class<?> messageClass = requireClass(MESSAGE_CLASS);
        Class<?> recordClass = requireClass(RECORD_CLASS);
        Class<?> clientClass = requireClass(CLIENT_CLASS);

        Object message = newMessage(
                messageClass,
                UUID.randomUUID(),
                "ORDER",
                UUID.randomUUID(),
                "ORDER_READY_FOR_DISPATCH",
                "{\"ok\":true}",
                Instant.parse("2026-12-24T10:15:30Z"));
        Object streamRecord = newRecord(recordClass, "1735030000000-0", "tomato:dispatch:events", message);

        RedisConnectionFactory connectionFactory = mock(RedisConnectionFactory.class);
        Object rawClient = newClient(clientClass, connectionFactory);
        Object spiedClient = spy(rawClient);

        doReturn(List.of(streamRecord)).when(spiedClient);
        invokeMethod(spiedClient, "readGroup",
                new Class<?>[]{String.class, String.class, String.class, int.class, Duration.class},
                anyString(), anyString(), anyString(), anyInt(), any(Duration.class));
        doReturn(true).when(spiedClient);
        invokeMethod(spiedClient, "acknowledge",
                new Class<?>[]{String.class, String.class, String.class},
                anyString(), anyString(), anyString());

        List<String> events = new ArrayList<>();
        Consumer<Object> handler = record -> events.add("handled");

        Object processed = invokeMethod(
                spiedClient,
                "processNextBatch",
                new Class<?>[]{String.class, String.class, String.class, int.class, Duration.class, Consumer.class},
                "tomato:dispatch:events", "dispatch-workers", "worker-1", 10, Duration.ZERO, handler);

        assertThat(processed).isEqualTo(1);
        assertThat(events).containsExactly("handled");
        InOrder order = inOrder(spiedClient);
        invokeMethod(order.verify(spiedClient), "readGroup",
                new Class<?>[]{String.class, String.class, String.class, int.class, Duration.class},
                "tomato:dispatch:events", "dispatch-workers", "worker-1", 10, Duration.ZERO);
        invokeMethod(order.verify(spiedClient), "acknowledge",
                new Class<?>[]{String.class, String.class, String.class},
                "tomato:dispatch:events", "dispatch-workers", "1735030000000-0");
    }

    @Test
    void doesNotAcknowledgeMessageWhenHandlerFails() {
        Class<?> messageClass = requireClass(MESSAGE_CLASS);
        Class<?> recordClass = requireClass(RECORD_CLASS);
        Class<?> clientClass = requireClass(CLIENT_CLASS);

        Object message = newMessage(
                messageClass,
                UUID.randomUUID(),
                "ORDER",
                UUID.randomUUID(),
                "ORDER_READY_FOR_DISPATCH",
                SECRET_PAYLOAD,
                Instant.parse("2026-12-24T10:15:30Z"));
        Object streamRecord = newRecord(recordClass, "1735030000000-1", "tomato:dispatch:events", message);

        RedisConnectionFactory connectionFactory = mock(RedisConnectionFactory.class);
        Object spiedClient = spy(newClient(clientClass, connectionFactory));

        doReturn(List.of(streamRecord)).when(spiedClient);
        invokeMethod(spiedClient, "readGroup",
                new Class<?>[]{String.class, String.class, String.class, int.class, Duration.class},
                anyString(), anyString(), anyString(), anyInt(), any(Duration.class));

        Consumer<Object> failingHandler = record -> {
            throw new IllegalStateException("simulated processing failure");
        };

        assertThatThrownBy(() -> invokeMethodUnwrapped(
                spiedClient,
                "processNextBatch",
                new Class<?>[]{String.class, String.class, String.class, int.class, Duration.class, Consumer.class},
                "tomato:dispatch:events", "dispatch-workers", "worker-1", 10, Duration.ZERO, failingHandler))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("simulated processing failure");

        invokeMethod(verify(spiedClient, never()), "acknowledge",
                new Class<?>[]{String.class, String.class, String.class},
                anyString(), anyString(), anyString());
    }

    @Test
    void wrapsRedisFailureWithoutLeakingPayloadOrCredentials() {
        Class<?> messageClass = requireClass(MESSAGE_CLASS);
        Class<?> exceptionClass = requireClass(EXCEPTION_CLASS);
        Class<?> clientClass = requireClass(CLIENT_CLASS);

        RedisConnectionFactory connectionFactory = mock(RedisConnectionFactory.class);
        when(connectionFactory.getConnection())
                .thenThrow(new RedisConnectionFailureException("connection refused auth=" + SECRET_CREDENTIAL));

        Object client = newClient(clientClass, connectionFactory);
        Object message = newMessage(
                messageClass,
                UUID.randomUUID(),
                "ORDER",
                UUID.randomUUID(),
                "ORDER_PAYMENT_SUCCEEDED",
                SECRET_PAYLOAD,
                Instant.parse("2026-12-24T10:15:30Z"));

        assertThatThrownBy(() -> invokeMethodUnwrapped(
                client,
                "publish",
                new Class<?>[]{String.class, messageClass},
                "tomato:dispatch:events", message))
                .isInstanceOf(exceptionClass)
                .hasMessageContaining("tomato:dispatch:events")
                .hasMessageNotContaining("super-secret-token")
                .hasMessageNotContaining(SECRET_CREDENTIAL);
    }

    @Test
    void validatesStreamArgumentsBeforeTouchingRedis() {
        Class<?> messageClass = requireClass(MESSAGE_CLASS);
        Class<?> clientClass = requireClass(CLIENT_CLASS);

        RedisConnectionFactory connectionFactory = mock(RedisConnectionFactory.class);
        Object client = newClient(clientClass, connectionFactory);
        Object message = newMessage(
                messageClass,
                UUID.randomUUID(),
                "ORDER",
                UUID.randomUUID(),
                "ORDER_PAYMENT_SUCCEEDED",
                "{}",
                Instant.parse("2026-12-24T10:15:30Z"));

        assertThatThrownBy(() -> invokeMethodUnwrapped(
                client, "publish", new Class<?>[]{String.class, messageClass}, "   ", message))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> invokeMethodUnwrapped(
                client, "ensureConsumerGroup", new Class<?>[]{String.class, String.class}, "tomato:dispatch:events", " "))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> invokeMethodUnwrapped(
                client,
                "readGroup",
                new Class<?>[]{String.class, String.class, String.class, int.class, Duration.class},
                "tomato:dispatch:events", "dispatch-workers", "worker-1", 0, Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> invokeMethodUnwrapped(
                client,
                "readGroup",
                new Class<?>[]{String.class, String.class, String.class, int.class, Duration.class},
                "tomato:dispatch:events", "dispatch-workers", "worker-1", 1, Duration.ofMillis(-1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> invokeMethodUnwrapped(
                client, "acknowledge", new Class<?>[]{String.class, String.class, String.class},
                "tomato:dispatch:events", "dispatch-workers", ""))
                .isInstanceOf(IllegalArgumentException.class);

        verify(connectionFactory, never()).getConnection();
    }

    private Class<?> requireClass(String className) {
        try {
            return Class.forName(className);
        } catch (ClassNotFoundException exception) {
            throw new AssertionError(className + " is not implemented yet.", exception);
        }
    }

    private String readStaticString(Class<?> target, String fieldName) {
        try {
            Field field = target.getField(fieldName);
            return (String) field.get(null);
        } catch (Exception exception) {
            throw new AssertionError("Missing public static String field " + fieldName + " on " + target.getName(), exception);
        }
    }

    private Object newMessage(
            Class<?> messageClass,
            UUID eventId,
            String aggregateType,
            UUID aggregateId,
            String eventType,
            String payloadJson,
            Instant createdAt) {
        try {
            return newMessageUnwrapped(messageClass, eventId, aggregateType, aggregateId, eventType, payloadJson, createdAt);
        } catch (Throwable throwable) {
            throw new AssertionError("Failed creating StreamEventMessage.", throwable);
        }
    }

    private Object newMessageUnwrapped(
            Class<?> messageClass,
            UUID eventId,
            String aggregateType,
            UUID aggregateId,
            String eventType,
            String payloadJson,
            Instant createdAt) throws Throwable {
        Constructor<?> constructor = messageClass.getConstructor(
                UUID.class, String.class, UUID.class, String.class, String.class, Instant.class);
        try {
            return constructor.newInstance(eventId, aggregateType, aggregateId, eventType, payloadJson, createdAt);
        } catch (InvocationTargetException exception) {
            throw exception.getCause();
        }
    }

    private Object newRecord(Class<?> recordClass, String recordId, String streamKey, Object message) {
        try {
            Constructor<?> constructor = recordClass.getConstructor(String.class, String.class, message.getClass());
            return constructor.newInstance(recordId, streamKey, message);
        } catch (Exception exception) {
            throw new AssertionError("Failed creating StreamEventRecord.", exception);
        }
    }

    private Object newClient(Class<?> clientClass, RedisConnectionFactory connectionFactory) {
        try {
            Constructor<?> constructor = clientClass.getConstructor(RedisConnectionFactory.class);
            return constructor.newInstance(connectionFactory);
        } catch (Exception exception) {
            throw new AssertionError("Failed creating RedisStreamClient.", exception);
        }
    }

    private Object invokeMethod(Object target, String name) {
        return invokeMethod(target, name, new Class<?>[0]);
    }

    private Object invokeMethod(Object target, String name, Class<?>[] parameterTypes, Object... args) {
        try {
            return invokeMethodUnwrapped(target, name, parameterTypes, args);
        } catch (Throwable throwable) {
            throw new AssertionError("Failed invoking " + name + " on " + target.getClass().getName(), throwable);
        }
    }

    private Object invokeMethodUnwrapped(Object target, String name, Class<?>[] parameterTypes, Object... args)
            throws Throwable {
        Method method = target.getClass().getMethod(name, parameterTypes);
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException exception) {
            throw exception.getCause();
        }
    }

    private Object invokeStaticMethod(Class<?> target, String name, Class<?>[] parameterTypes, Object... args) {
        try {
            return invokeStaticMethodUnwrapped(target, name, parameterTypes, args);
        } catch (Throwable throwable) {
            throw new AssertionError("Failed invoking static " + name + " on " + target.getName(), throwable);
        }
    }

    private Object invokeStaticMethodUnwrapped(Class<?> target, String name, Class<?>[] parameterTypes, Object... args)
            throws Throwable {
        Method method = target.getMethod(name, parameterTypes);
        try {
            return method.invoke(null, args);
        } catch (InvocationTargetException exception) {
            throw exception.getCause();
        }
    }
}
