package com.tomatolive.shared.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

class DispatchStreamConsumerContractTest {

    private static final String HANDLER_CLASS = "com.tomatolive.shared.messaging.StreamEventHandler";
    private static final String BATCH_CLASS = "com.tomatolive.shared.messaging.StreamBatch";
    private static final String RESULT_CLASS = "com.tomatolive.shared.messaging.StreamConsumeResult";
    private static final String CONSUMER_CLASS = "com.tomatolive.shared.messaging.DispatchStreamConsumer";
    private static final String STREAM_KEY = RedisStreamConstants.DISPATCH_STREAM_KEY;
    private static final String GROUP_NAME = "dispatch-workers";
    private static final String CONSUMER_NAME = "consumer-1";
    private static final Duration BLOCK_TIMEOUT = Duration.ZERO;
    private static final Duration MIN_IDLE_TIME = Duration.ofMinutes(1);

    @Test
    void ensuresGroupReadsNewMessagesAndAcknowledgesOnlyAfterHandlerSucceeds() {
        Class<?> handlerClass = requireClass(HANDLER_CLASS);
        Class<?> batchClass = requireClass(BATCH_CLASS);
        Class<?> consumerClass = requireClass(CONSUMER_CLASS);

        RedisStreamClient client = mock(RedisStreamClient.class);
        StreamEventRecord record = sampleRecord("1735045200000-0", "ORDER_PAYMENT_SUCCEEDED");
        Object emptyBatch = newBatch(batchClass, List.of(), 0);
        Object newBatch = newBatch(batchClass, List.of(record), 0);

        stubClaimIdleBatch(client, STREAM_KEY, GROUP_NAME, CONSUMER_NAME, MIN_IDLE_TIME, 10, emptyBatch);
        stubReadGroupBatch(client, STREAM_KEY, GROUP_NAME, CONSUMER_NAME, 10, BLOCK_TIMEOUT, newBatch);
        when(client.acknowledge(STREAM_KEY, GROUP_NAME, "1735045200000-0")).thenReturn(true);

        List<String> timeline = new ArrayList<>();
        List<StreamEventRecord> handled = new ArrayList<>();
        Object handler = newHandler(handlerClass, event -> {
            timeline.add("handle:" + event.recordId());
            handled.add(event);
        });

        Object consumer = newConsumer(consumerClass, client);
        Object result = invokeMethod(
                consumer,
                "consumeBatch",
                new Class<?>[]{String.class, String.class, String.class, int.class, Duration.class, Duration.class, handlerClass},
                STREAM_KEY, GROUP_NAME, CONSUMER_NAME, 10, BLOCK_TIMEOUT, MIN_IDLE_TIME, handler);

        assertThat(invokeMethod(result, "acknowledgedCount")).isEqualTo(1);
        assertThat(invokeMethod(result, "failedCount")).isEqualTo(0);
        assertThat(invokeMethod(result, "malformedCount")).isEqualTo(0);
        assertThat(handled).containsExactly(record);
        assertThat(timeline).containsExactly("handle:1735045200000-0");

        InOrder order = inOrder(client);
        order.verify(client).ensureConsumerGroup(STREAM_KEY, GROUP_NAME);
        invokeMethod(order.verify(client), "claimIdlePendingBatch",
                new Class<?>[]{String.class, String.class, String.class, Duration.class, int.class},
                STREAM_KEY, GROUP_NAME, CONSUMER_NAME, MIN_IDLE_TIME, 10);
        invokeMethod(order.verify(client), "readGroupBatch",
                new Class<?>[]{String.class, String.class, String.class, int.class, Duration.class},
                STREAM_KEY, GROUP_NAME, CONSUMER_NAME, 10, BLOCK_TIMEOUT);
        order.verify(client).acknowledge(STREAM_KEY, GROUP_NAME, "1735045200000-0");
    }

    @Test
    void recoversIdlePendingMessagesWithinBoundedBatchSize() {
        Class<?> handlerClass = requireClass(HANDLER_CLASS);
        Class<?> batchClass = requireClass(BATCH_CLASS);
        Class<?> consumerClass = requireClass(CONSUMER_CLASS);

        RedisStreamClient client = mock(RedisStreamClient.class);
        StreamEventRecord reclaimed = sampleRecord("1735045200000-0", "ORDER_PAYMENT_SUCCEEDED");
        StreamEventRecord fresh = sampleRecord("1735045200001-0", "ORDER_READY_FOR_DISPATCH");

        stubClaimIdleBatch(client, STREAM_KEY, GROUP_NAME, CONSUMER_NAME, MIN_IDLE_TIME, 3,
                newBatch(batchClass, List.of(reclaimed), 0));
        stubReadGroupBatch(client, STREAM_KEY, GROUP_NAME, CONSUMER_NAME, 2, BLOCK_TIMEOUT,
                newBatch(batchClass, List.of(fresh), 0));
        when(client.acknowledge(eq(STREAM_KEY), eq(GROUP_NAME), anyString())).thenReturn(true);

        List<String> orderIds = new ArrayList<>();
        Object handler = newHandler(handlerClass, event -> orderIds.add(event.recordId()));

        Object consumer = newConsumer(consumerClass, client);
        Object result = invokeMethod(
                consumer,
                "consumeBatch",
                new Class<?>[]{String.class, String.class, String.class, int.class, Duration.class, Duration.class, handlerClass},
                STREAM_KEY, GROUP_NAME, CONSUMER_NAME, 3, BLOCK_TIMEOUT, MIN_IDLE_TIME, handler);

        assertThat(invokeMethod(result, "acknowledgedCount")).isEqualTo(2);
        assertThat(orderIds).containsExactly("1735045200000-0", "1735045200001-0");
    }

    @Test
    void leavesFailedMessagePendingAndContinuesProcessingIndependentMessages() {
        Class<?> handlerClass = requireClass(HANDLER_CLASS);
        Class<?> batchClass = requireClass(BATCH_CLASS);
        Class<?> consumerClass = requireClass(CONSUMER_CLASS);

        RedisStreamClient client = mock(RedisStreamClient.class);
        StreamEventRecord failing = sampleRecord("1735045200000-0", "ORDER_READY_FOR_DISPATCH");
        StreamEventRecord valid = sampleRecord("1735045200001-0", "ORDER_READY_FOR_DISPATCH");

        stubClaimIdleBatch(client, STREAM_KEY, GROUP_NAME, CONSUMER_NAME, MIN_IDLE_TIME, 5,
                newBatch(batchClass, List.of(), 0));
        stubReadGroupBatch(client, STREAM_KEY, GROUP_NAME, CONSUMER_NAME, 5, BLOCK_TIMEOUT,
                newBatch(batchClass, List.of(failing, valid), 0));
        when(client.acknowledge(STREAM_KEY, GROUP_NAME, "1735045200001-0")).thenReturn(true);

        List<String> handled = new ArrayList<>();
        Object handler = newHandler(handlerClass, event -> {
            if (event.recordId().equals("1735045200000-0")) {
                throw new IllegalStateException("handler failure");
            }
            handled.add(event.recordId());
        });

        Object consumer = newConsumer(consumerClass, client);
        Object result = invokeMethod(
                consumer,
                "consumeBatch",
                new Class<?>[]{String.class, String.class, String.class, int.class, Duration.class, Duration.class, handlerClass},
                STREAM_KEY, GROUP_NAME, CONSUMER_NAME, 5, BLOCK_TIMEOUT, MIN_IDLE_TIME, handler);

        assertThat(invokeMethod(result, "acknowledgedCount")).isEqualTo(1);
        assertThat(invokeMethod(result, "failedCount")).isEqualTo(1);
        assertThat(invokeMethod(result, "malformedCount")).isEqualTo(0);
        assertThat(handled).containsExactly("1735045200001-0");
        verify(client, never()).acknowledge(STREAM_KEY, GROUP_NAME, "1735045200000-0");
        verify(client, times(1)).acknowledge(STREAM_KEY, GROUP_NAME, "1735045200001-0");
    }

    @Test
    void reportsMalformedMessagesWithoutCallingHandlerOrAcknowledging() {
        Class<?> handlerClass = requireClass(HANDLER_CLASS);
        Class<?> batchClass = requireClass(BATCH_CLASS);
        Class<?> consumerClass = requireClass(CONSUMER_CLASS);

        RedisStreamClient client = mock(RedisStreamClient.class);
        StreamEventRecord valid = sampleRecord("1735045200001-0", "ORDER_PAYMENT_SUCCEEDED");

        stubClaimIdleBatch(client, STREAM_KEY, GROUP_NAME, CONSUMER_NAME, MIN_IDLE_TIME, 2,
                newBatch(batchClass, List.of(valid), 1));
        when(client.acknowledge(STREAM_KEY, GROUP_NAME, "1735045200001-0")).thenReturn(true);

        List<String> handled = new ArrayList<>();
        Object handler = newHandler(handlerClass, event -> handled.add(event.recordId()));

        Object consumer = newConsumer(consumerClass, client);
        Object result = invokeMethod(
                consumer,
                "consumeBatch",
                new Class<?>[]{String.class, String.class, String.class, int.class, Duration.class, Duration.class, handlerClass},
                STREAM_KEY, GROUP_NAME, CONSUMER_NAME, 2, BLOCK_TIMEOUT, MIN_IDLE_TIME, handler);

        assertThat(invokeMethod(result, "acknowledgedCount")).isEqualTo(1);
        assertThat(invokeMethod(result, "failedCount")).isEqualTo(0);
        assertThat(invokeMethod(result, "malformedCount")).isEqualTo(1);
        assertThat(handled).containsExactly("1735045200001-0");
        invokeMethod(verify(client, never()), "readGroupBatch",
                new Class<?>[]{String.class, String.class, String.class, int.class, Duration.class},
                anyString(), anyString(), anyString(), anyInt(), any(Duration.class));
        verify(client, times(1)).acknowledge(STREAM_KEY, GROUP_NAME, "1735045200001-0");
    }

    @Test
    void doesNotCallReadGroupWhenReclaimedMessagesFillBatch() {
        Class<?> handlerClass = requireClass(HANDLER_CLASS);
        Class<?> batchClass = requireClass(BATCH_CLASS);
        Class<?> consumerClass = requireClass(CONSUMER_CLASS);

        RedisStreamClient client = mock(RedisStreamClient.class);
        StreamEventRecord first = sampleRecord("1735045200000-0", "ORDER_PAYMENT_SUCCEEDED");
        StreamEventRecord second = sampleRecord("1735045200001-0", "ORDER_READY_FOR_DISPATCH");

        stubClaimIdleBatch(client, STREAM_KEY, GROUP_NAME, CONSUMER_NAME, MIN_IDLE_TIME, 2,
                newBatch(batchClass, List.of(first, second), 0));
        when(client.acknowledge(eq(STREAM_KEY), eq(GROUP_NAME), anyString())).thenReturn(true);

        Object handler = newHandler(handlerClass, event -> {
        });

        Object consumer = newConsumer(consumerClass, client);
        Object result = invokeMethod(
                consumer,
                "consumeBatch",
                new Class<?>[]{String.class, String.class, String.class, int.class, Duration.class, Duration.class, handlerClass},
                STREAM_KEY, GROUP_NAME, CONSUMER_NAME, 2, BLOCK_TIMEOUT, MIN_IDLE_TIME, handler);

        assertThat(invokeMethod(result, "acknowledgedCount")).isEqualTo(2);
        invokeMethod(verify(client, never()), "readGroupBatch",
                new Class<?>[]{String.class, String.class, String.class, int.class, Duration.class},
                anyString(), anyString(), anyString(), anyInt(), any(Duration.class));
    }

    @Test
    void preservesAtLeastOnceRedeliveryWhenConsumerFailsBeforeAcknowledgement() {
        Class<?> handlerClass = requireClass(HANDLER_CLASS);
        Class<?> batchClass = requireClass(BATCH_CLASS);
        Class<?> consumerClass = requireClass(CONSUMER_CLASS);

        RedisStreamClient client = mock(RedisStreamClient.class);
        StreamEventRecord record = sampleRecord("1735045200000-0", "ORDER_READY_FOR_DISPATCH");

        stubClaimIdleBatchTwoRuns(
                client,
                STREAM_KEY,
                GROUP_NAME,
                CONSUMER_NAME,
                MIN_IDLE_TIME,
                5,
                newBatch(batchClass, List.of(), 0),
                newBatch(batchClass, List.of(record), 0));
        stubReadGroupBatch(client, STREAM_KEY, GROUP_NAME, CONSUMER_NAME, 5, BLOCK_TIMEOUT,
                newBatch(batchClass, List.of(record), 0));
        when(client.acknowledge(STREAM_KEY, GROUP_NAME, "1735045200000-0"))
                .thenThrow(new RedisStreamException("connection dropped before ack"))
                .thenReturn(true);

        List<UUID> deliveredEventIds = new ArrayList<>();
        Object handler = newHandler(handlerClass, event -> deliveredEventIds.add(event.message().eventId()));
        Object consumer = newConsumer(consumerClass, client);

        assertThatThrownBy(() -> invokeMethodUnwrapped(
                consumer,
                "consumeBatch",
                new Class<?>[]{String.class, String.class, String.class, int.class, Duration.class, Duration.class, handlerClass},
                STREAM_KEY, GROUP_NAME, CONSUMER_NAME, 5, BLOCK_TIMEOUT, MIN_IDLE_TIME, handler))
                .isInstanceOf(RedisStreamException.class);

        Object retryResult = invokeMethod(
                consumer,
                "consumeBatch",
                new Class<?>[]{String.class, String.class, String.class, int.class, Duration.class, Duration.class, handlerClass},
                STREAM_KEY, GROUP_NAME, CONSUMER_NAME, 5, BLOCK_TIMEOUT, MIN_IDLE_TIME, handler);

        assertThat(invokeMethod(retryResult, "acknowledgedCount")).isEqualTo(1);
        assertThat(deliveredEventIds).containsExactly(
                record.message().eventId(),
                record.message().eventId());
    }

    @Test
    void validatesConsumerArgumentsBeforeTouchingRedis() {
        Class<?> handlerClass = requireClass(HANDLER_CLASS);
        Class<?> consumerClass = requireClass(CONSUMER_CLASS);

        RedisStreamClient client = mock(RedisStreamClient.class);
        Object handler = newHandler(handlerClass, event -> {
        });
        Object consumer = newConsumer(consumerClass, client);
        Class<?>[] paramTypes = new Class<?>[]{
                String.class, String.class, String.class, int.class, Duration.class, Duration.class, handlerClass
        };

        assertThatThrownBy(() -> invokeMethodUnwrapped(
                consumer, "consumeBatch", paramTypes,
                "   ", GROUP_NAME, CONSUMER_NAME, 1, BLOCK_TIMEOUT, MIN_IDLE_TIME, handler))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> invokeMethodUnwrapped(
                consumer, "consumeBatch", paramTypes,
                STREAM_KEY, " ", CONSUMER_NAME, 1, BLOCK_TIMEOUT, MIN_IDLE_TIME, handler))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> invokeMethodUnwrapped(
                consumer, "consumeBatch", paramTypes,
                STREAM_KEY, GROUP_NAME, "", 1, BLOCK_TIMEOUT, MIN_IDLE_TIME, handler))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> invokeMethodUnwrapped(
                consumer, "consumeBatch", paramTypes,
                STREAM_KEY, GROUP_NAME, CONSUMER_NAME, 0, BLOCK_TIMEOUT, MIN_IDLE_TIME, handler))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> invokeMethodUnwrapped(
                consumer, "consumeBatch", paramTypes,
                STREAM_KEY, GROUP_NAME, CONSUMER_NAME, 1, Duration.ofMillis(-1), MIN_IDLE_TIME, handler))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> invokeMethodUnwrapped(
                consumer, "consumeBatch", paramTypes,
                STREAM_KEY, GROUP_NAME, CONSUMER_NAME, 1, Duration.ofNanos(500_000), MIN_IDLE_TIME, handler))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> invokeMethodUnwrapped(
                consumer, "consumeBatch", paramTypes,
                STREAM_KEY, GROUP_NAME, CONSUMER_NAME, 1, BLOCK_TIMEOUT, Duration.ofMillis(-1), handler))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> invokeMethodUnwrapped(
                consumer, "consumeBatch", paramTypes,
                STREAM_KEY, GROUP_NAME, CONSUMER_NAME, 1, BLOCK_TIMEOUT, Duration.ofNanos(500_000), handler))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> invokeMethodUnwrapped(
                consumer, "consumeBatch", paramTypes,
                STREAM_KEY, GROUP_NAME, CONSUMER_NAME, 1, BLOCK_TIMEOUT, MIN_IDLE_TIME, null))
                .isInstanceOf(IllegalArgumentException.class);

        verifyNoInteractions(client);
    }

    @Test
    void validatesBatchAndResultRecords() {
        Class<?> batchClass = requireClass(BATCH_CLASS);
        Class<?> resultClass = requireClass(RESULT_CLASS);

        assertThatThrownBy(() -> newBatchUnwrapped(batchClass, null, 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> newBatchUnwrapped(batchClass, List.of(), -1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> newResultUnwrapped(resultClass, -1, 0, 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> newResultUnwrapped(resultClass, 0, -1, 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> newResultUnwrapped(resultClass, 0, 0, -1))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private StreamEventRecord sampleRecord(String recordId, String eventType) {
        return new StreamEventRecord(
                recordId,
                STREAM_KEY,
                new StreamEventMessage(
                        UUID.randomUUID(),
                        "ORDER",
                        UUID.randomUUID(),
                        eventType,
                        "{\"ok\":true}",
                        Instant.parse("2026-12-24T13:00:00Z")));
    }

    private void stubClaimIdleBatch(
            RedisStreamClient client,
            String streamKey,
            String groupName,
            String consumerName,
            Duration minIdleTime,
            int count,
            Object result) {
        when(invokeMethod(client, "claimIdlePendingBatch",
                new Class<?>[]{String.class, String.class, String.class, Duration.class, int.class},
                streamKey, groupName, consumerName, minIdleTime, count))
                .thenReturn(result);
    }

    private void stubClaimIdleBatchTwoRuns(
            RedisStreamClient client,
            String streamKey,
            String groupName,
            String consumerName,
            Duration minIdleTime,
            int count,
            Object first,
            Object second) {
        when(invokeMethod(client, "claimIdlePendingBatch",
                new Class<?>[]{String.class, String.class, String.class, Duration.class, int.class},
                streamKey, groupName, consumerName, minIdleTime, count))
                .thenReturn(first, second);
    }

    private void stubReadGroupBatch(
            RedisStreamClient client,
            String streamKey,
            String groupName,
            String consumerName,
            int count,
            Duration blockTimeout,
            Object result) {
        when(invokeMethod(client, "readGroupBatch",
                new Class<?>[]{String.class, String.class, String.class, int.class, Duration.class},
                streamKey, groupName, consumerName, count, blockTimeout))
                .thenReturn(result);
    }

    private Class<?> requireClass(String className) {
        try {
            return Class.forName(className);
        } catch (ClassNotFoundException exception) {
            throw new AssertionError(className + " is not implemented yet.", exception);
        }
    }

    private Object newBatch(Class<?> batchClass, List<StreamEventRecord> records, int malformedCount) {
        try {
            return newBatchUnwrapped(batchClass, records, malformedCount);
        } catch (Throwable throwable) {
            throw new AssertionError("Failed creating StreamBatch.", throwable);
        }
    }

    private Object newBatchUnwrapped(Class<?> batchClass, List<StreamEventRecord> records, int malformedCount)
            throws Throwable {
        Constructor<?> constructor = batchClass.getConstructor(List.class, int.class);
        try {
            return constructor.newInstance(records, malformedCount);
        } catch (InvocationTargetException exception) {
            throw exception.getCause();
        }
    }

    private Object newResultUnwrapped(Class<?> resultClass, int acked, int failed, int malformed) throws Throwable {
        Constructor<?> constructor = resultClass.getConstructor(int.class, int.class, int.class);
        try {
            return constructor.newInstance(acked, failed, malformed);
        } catch (InvocationTargetException exception) {
            throw exception.getCause();
        }
    }

    private Object newConsumer(Class<?> consumerClass, RedisStreamClient client) {
        try {
            Constructor<?> constructor = consumerClass.getConstructor(RedisStreamClient.class);
            return constructor.newInstance(client);
        } catch (Exception exception) {
            throw new AssertionError("Failed creating DispatchStreamConsumer.", exception);
        }
    }

    private Object newHandler(Class<?> handlerClass, java.util.function.Consumer<StreamEventRecord> delegate) {
        return Proxy.newProxyInstance(
                handlerClass.getClassLoader(),
                new Class<?>[]{handlerClass},
                (proxy, method, args) -> {
                    if (method.getName().equals("handle")) {
                        delegate.accept((StreamEventRecord) args[0]);
                        return null;
                    }
                    throw new UnsupportedOperationException(method.getName());
                });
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
}
