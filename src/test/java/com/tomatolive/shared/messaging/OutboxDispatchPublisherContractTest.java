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

import com.tomatolive.shared.persistence.OutboxEventRepository;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

class OutboxDispatchPublisherContractTest {

    private static final String OUTBOX_RECORD_CLASS = "com.tomatolive.shared.persistence.OutboxEventRecord";
    private static final String PUBLISHER_CLASS = "com.tomatolive.shared.messaging.OutboxDispatchPublisher";
    private static final Instant FIXED_NOW = Instant.parse("2026-12-24T12:00:00Z");
    private static final Duration LEASE_DURATION = Duration.ofMinutes(2);
    private static final Duration RETRY_DELAY = Duration.ofSeconds(30);
    private static final String SECRET_PAYLOAD = "{\"orderId\":\"ord-1\",\"token\":\"secret-outbox-token\"}";

    @Test
    void publishesClaimedEventToDispatchStreamAndMarksPublishedOnlyAfterRedisConfirms() {
        Class<?> recordClass = requireClass(OUTBOX_RECORD_CLASS);
        Class<?> publisherClass = requireClass(PUBLISHER_CLASS);

        OutboxEventRepository outboxRepository = mock(OutboxEventRepository.class);
        RedisStreamClient redisStreamClient = mock(RedisStreamClient.class);
        Clock clock = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);

        UUID eventId = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
        UUID aggregateId = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");
        UUID lockToken = UUID.fromString("dddddddd-dddd-dddd-dddd-dddddddddddd");
        Instant createdAt = Instant.parse("2026-12-24T11:59:00Z");
        String payload = "{\"paymentId\":\"cccccccc-cccc-cccc-cccc-cccccccccccc\"}";
        Object claimed = newOutboxRecord(
                recordClass, eventId, "ORDER", aggregateId, "ORDER_PAYMENT_SUCCEEDED", payload, 1, createdAt, lockToken);

        stubClaimBatch(outboxRepository, List.of(claimed));
        when(redisStreamClient.publish(eq(RedisStreamConstants.DISPATCH_STREAM_KEY), any(StreamEventMessage.class)))
                .thenReturn("1735041600000-0");
        stubMarkPublished(outboxRepository, eventId, lockToken, "1735041600000-0", FIXED_NOW, true);

        Object publisher = newPublisher(publisherClass, outboxRepository, redisStreamClient, clock);
        Object count = invokeMethod(
                publisher,
                "publishNextBatch",
                new Class<?>[]{String.class, int.class, Duration.class, Duration.class},
                "pub-1", 10, LEASE_DURATION, RETRY_DELAY);

        assertThat(count).isEqualTo(1);
        ArgumentCaptor<StreamEventMessage> messageCaptor = ArgumentCaptor.forClass(StreamEventMessage.class);
        InOrder order = inOrder(outboxRepository, redisStreamClient);
        invokeMethod(order.verify(outboxRepository), "claimPendingBatch",
                new Class<?>[]{String.class, int.class, Instant.class, Duration.class},
                "pub-1", 10, FIXED_NOW, LEASE_DURATION);
        order.verify(redisStreamClient).publish(eq(RedisStreamConstants.DISPATCH_STREAM_KEY), messageCaptor.capture());
        invokeMethod(order.verify(outboxRepository), "markPublished",
                new Class<?>[]{UUID.class, UUID.class, String.class, Instant.class},
                eventId, lockToken, "1735041600000-0", FIXED_NOW);

        StreamEventMessage published = messageCaptor.getValue();
        assertThat(published.eventId()).isEqualTo(eventId);
        assertThat(published.aggregateType()).isEqualTo("ORDER");
        assertThat(published.aggregateId()).isEqualTo(aggregateId);
        assertThat(published.eventType()).isEqualTo("ORDER_PAYMENT_SUCCEEDED");
        assertThat(published.payloadJson()).isEqualTo(payload);
        assertThat(published.createdAt()).isEqualTo(createdAt);
    }

    @Test
    void doesNotMarkPublishedAndSchedulesRetryWhenRedisPublishFails() {
        Class<?> recordClass = requireClass(OUTBOX_RECORD_CLASS);
        Class<?> publisherClass = requireClass(PUBLISHER_CLASS);

        OutboxEventRepository outboxRepository = mock(OutboxEventRepository.class);
        RedisStreamClient redisStreamClient = mock(RedisStreamClient.class);
        Clock clock = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);

        UUID eventId = UUID.randomUUID();
        UUID lockToken = UUID.randomUUID();
        Object claimed = newOutboxRecord(
                recordClass, eventId, "ORDER", UUID.randomUUID(), "ORDER_READY_FOR_DISPATCH", SECRET_PAYLOAD, 1,
                Instant.parse("2026-12-24T11:58:00Z"), lockToken);

        stubClaimBatch(outboxRepository, List.of(claimed));
        when(redisStreamClient.publish(eq(RedisStreamConstants.DISPATCH_STREAM_KEY), any(StreamEventMessage.class)))
                .thenThrow(new RedisStreamException("Failed to publish event to Redis stream tomato:dispatch:events (RedisConnectionFailureException)."));
        stubMarkRetryableFailure(outboxRepository, true);

        Object publisher = newPublisher(publisherClass, outboxRepository, redisStreamClient, clock);
        Object count = invokeMethod(
                publisher,
                "publishNextBatch",
                new Class<?>[]{String.class, int.class, Duration.class, Duration.class},
                "pub-1", 10, LEASE_DURATION, RETRY_DELAY);

        assertThat(count).isEqualTo(0);
        invokeMethod(verify(outboxRepository, never()), "markPublished",
                new Class<?>[]{UUID.class, UUID.class, String.class, Instant.class},
                any(UUID.class), any(UUID.class), anyString(), any(Instant.class));

        ArgumentCaptor<String> errorCaptor = ArgumentCaptor.forClass(String.class);
        invokeMethod(verify(outboxRepository), "markRetryableFailure",
                new Class<?>[]{UUID.class, UUID.class, Instant.class, String.class},
                eq(eventId), eq(lockToken), eq(FIXED_NOW.plus(RETRY_DELAY)), errorCaptor.capture());
        assertThat(errorCaptor.getValue())
                .isNotBlank()
                .doesNotContain("secret-outbox-token");
    }

    @Test
    void recoversMalformedClaimedEventWithoutPublishingOrSilentlyDiscardingIt() {
        Class<?> recordClass = requireClass(OUTBOX_RECORD_CLASS);
        Class<?> publisherClass = requireClass(PUBLISHER_CLASS);

        OutboxEventRepository outboxRepository = mock(OutboxEventRepository.class);
        RedisStreamClient redisStreamClient = mock(RedisStreamClient.class);
        Clock clock = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);

        UUID eventId = UUID.randomUUID();
        UUID lockToken = UUID.randomUUID();
        Object malformed = newOutboxRecord(
                recordClass, eventId, "ORDER", UUID.randomUUID(), "ORDER_READY_FOR_DISPATCH", "   ", 1,
                Instant.parse("2026-12-24T11:58:00Z"), lockToken);

        stubClaimBatch(outboxRepository, List.of(malformed));
        stubMarkRetryableFailure(outboxRepository, true);

        Object publisher = newPublisher(publisherClass, outboxRepository, redisStreamClient, clock);
        Object count = invokeMethod(
                publisher,
                "publishNextBatch",
                new Class<?>[]{String.class, int.class, Duration.class, Duration.class},
                "pub-1", 10, LEASE_DURATION, RETRY_DELAY);

        assertThat(count).isEqualTo(0);
        verifyNoInteractions(redisStreamClient);
        invokeMethod(verify(outboxRepository, never()), "markPublished",
                new Class<?>[]{UUID.class, UUID.class, String.class, Instant.class},
                any(UUID.class), any(UUID.class), anyString(), any(Instant.class));
        invokeMethod(verify(outboxRepository), "markRetryableFailure",
                new Class<?>[]{UUID.class, UUID.class, Instant.class, String.class},
                eq(eventId), eq(lockToken), eq(FIXED_NOW.plus(RETRY_DELAY)), anyString());
    }

    @Test
    void continuesProcessingValidEventsWhenAnotherEventInBatchFails() {
        Class<?> recordClass = requireClass(OUTBOX_RECORD_CLASS);
        Class<?> publisherClass = requireClass(PUBLISHER_CLASS);

        OutboxEventRepository outboxRepository = mock(OutboxEventRepository.class);
        RedisStreamClient redisStreamClient = mock(RedisStreamClient.class);
        Clock clock = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);

        UUID firstId = UUID.randomUUID();
        UUID firstToken = UUID.randomUUID();
        UUID secondId = UUID.randomUUID();
        UUID secondToken = UUID.randomUUID();
        Object first = newOutboxRecord(
                recordClass, firstId, "ORDER", UUID.randomUUID(), "ORDER_PAYMENT_SUCCEEDED", "{\"n\":1}", 1,
                Instant.parse("2026-12-24T11:57:00Z"), firstToken);
        Object second = newOutboxRecord(
                recordClass, secondId, "ORDER", UUID.randomUUID(), "ORDER_READY_FOR_DISPATCH", "{\"n\":2}", 1,
                Instant.parse("2026-12-24T11:58:00Z"), secondToken);

        stubClaimBatch(outboxRepository, List.of(first, second));
        when(redisStreamClient.publish(eq(RedisStreamConstants.DISPATCH_STREAM_KEY), any(StreamEventMessage.class)))
                .thenThrow(new RedisStreamException("temporary failure"))
                .thenReturn("1735041600001-0");
        stubMarkRetryableFailure(outboxRepository, true);
        stubMarkPublished(outboxRepository, secondId, secondToken, "1735041600001-0", FIXED_NOW, true);

        Object publisher = newPublisher(publisherClass, outboxRepository, redisStreamClient, clock);
        Object count = invokeMethod(
                publisher,
                "publishNextBatch",
                new Class<?>[]{String.class, int.class, Duration.class, Duration.class},
                "pub-1", 10, LEASE_DURATION, RETRY_DELAY);

        assertThat(count).isEqualTo(1);
        invokeMethod(verify(outboxRepository), "markRetryableFailure",
                new Class<?>[]{UUID.class, UUID.class, Instant.class, String.class},
                eq(firstId), eq(firstToken), eq(FIXED_NOW.plus(RETRY_DELAY)), anyString());
        invokeMethod(verify(outboxRepository), "markPublished",
                new Class<?>[]{UUID.class, UUID.class, String.class, Instant.class},
                eq(secondId), eq(secondToken), eq("1735041600001-0"), eq(FIXED_NOW));
    }

    @Test
    void preservesOriginalOutboxEventIdAndFencesStaleTokenAcrossSameWorkerReclaim() {
        Class<?> recordClass = requireClass(OUTBOX_RECORD_CLASS);
        Class<?> publisherClass = requireClass(PUBLISHER_CLASS);

        OutboxEventRepository outboxRepository = mock(OutboxEventRepository.class);
        RedisStreamClient redisStreamClient = mock(RedisStreamClient.class);
        Clock clock = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);

        UUID eventId = UUID.randomUUID();
        UUID aggregateId = UUID.randomUUID();
        UUID tokenA = UUID.randomUUID();
        UUID tokenB = UUID.randomUUID();
        Instant createdAt = Instant.parse("2026-12-24T11:55:00Z");
        Object firstClaim = newOutboxRecord(
                recordClass, eventId, "ORDER", aggregateId, "ORDER_READY_FOR_DISPATCH", "{\"ok\":true}", 1, createdAt, tokenA);
        Object reclaim = newOutboxRecord(
                recordClass, eventId, "ORDER", aggregateId, "ORDER_READY_FOR_DISPATCH", "{\"ok\":true}", 2, createdAt, tokenB);

        stubClaimBatchTwoRuns(outboxRepository, List.of(firstClaim), List.of(reclaim));
        when(redisStreamClient.publish(eq(RedisStreamConstants.DISPATCH_STREAM_KEY), any(StreamEventMessage.class)))
                .thenReturn("1735041600000-0", "1735041600001-0");
        stubMarkPublished(outboxRepository, eventId, tokenA, "1735041600000-0", FIXED_NOW, false);
        stubMarkPublished(outboxRepository, eventId, tokenB, "1735041600001-0", FIXED_NOW, true);

        Object publisher = newPublisher(publisherClass, outboxRepository, redisStreamClient, clock);
        Object firstCount = invokeMethod(
                publisher,
                "publishNextBatch",
                new Class<?>[]{String.class, int.class, Duration.class, Duration.class},
                "same-worker", 10, LEASE_DURATION, RETRY_DELAY);
        Object secondCount = invokeMethod(
                publisher,
                "publishNextBatch",
                new Class<?>[]{String.class, int.class, Duration.class, Duration.class},
                "same-worker", 10, LEASE_DURATION, RETRY_DELAY);

        assertThat(tokenB).isNotEqualTo(tokenA);
        assertThat(firstCount).isEqualTo(0);
        assertThat(secondCount).isEqualTo(1);
        ArgumentCaptor<StreamEventMessage> captor = ArgumentCaptor.forClass(StreamEventMessage.class);
        verify(redisStreamClient, times(2))
                .publish(eq(RedisStreamConstants.DISPATCH_STREAM_KEY), captor.capture());
        assertThat(captor.getAllValues())
                .extracting(StreamEventMessage::eventId)
                .containsExactly(eventId, eventId);
        invokeMethod(verify(outboxRepository), "markPublished",
                new Class<?>[]{UUID.class, UUID.class, String.class, Instant.class},
                eq(eventId), eq(tokenA), eq("1735041600000-0"), eq(FIXED_NOW));
        invokeMethod(verify(outboxRepository), "markPublished",
                new Class<?>[]{UUID.class, UUID.class, String.class, Instant.class},
                eq(eventId), eq(tokenB), eq("1735041600001-0"), eq(FIXED_NOW));
    }

    @Test
    void returnsZeroWithoutCallingRedisWhenNoEventsAreClaimable() {
        Class<?> publisherClass = requireClass(PUBLISHER_CLASS);

        OutboxEventRepository outboxRepository = mock(OutboxEventRepository.class);
        RedisStreamClient redisStreamClient = mock(RedisStreamClient.class);
        Clock clock = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);

        stubClaimBatch(outboxRepository, List.of());

        Object publisher = newPublisher(publisherClass, outboxRepository, redisStreamClient, clock);
        Object count = invokeMethod(
                publisher,
                "publishNextBatch",
                new Class<?>[]{String.class, int.class, Duration.class, Duration.class},
                "pub-1", 10, LEASE_DURATION, RETRY_DELAY);

        assertThat(count).isEqualTo(0);
        verifyNoInteractions(redisStreamClient);
    }

    @Test
    void validatesPublisherArgumentsBeforeTouchingOutboxOrRedis() {
        Class<?> publisherClass = requireClass(PUBLISHER_CLASS);

        OutboxEventRepository outboxRepository = mock(OutboxEventRepository.class);
        RedisStreamClient redisStreamClient = mock(RedisStreamClient.class);
        Clock clock = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);

        Object publisher = newPublisher(publisherClass, outboxRepository, redisStreamClient, clock);

        assertThatThrownBy(() -> invokeMethodUnwrapped(
                publisher, "publishNextBatch",
                new Class<?>[]{String.class, int.class, Duration.class, Duration.class},
                "   ", 10, LEASE_DURATION, RETRY_DELAY))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> invokeMethodUnwrapped(
                publisher, "publishNextBatch",
                new Class<?>[]{String.class, int.class, Duration.class, Duration.class},
                "pub-1", 0, LEASE_DURATION, RETRY_DELAY))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> invokeMethodUnwrapped(
                publisher, "publishNextBatch",
                new Class<?>[]{String.class, int.class, Duration.class, Duration.class},
                "pub-1", 10, Duration.ZERO, RETRY_DELAY))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> invokeMethodUnwrapped(
                publisher, "publishNextBatch",
                new Class<?>[]{String.class, int.class, Duration.class, Duration.class},
                "pub-1", 10, LEASE_DURATION, Duration.ofSeconds(-1)))
                .isInstanceOf(IllegalArgumentException.class);

        verifyNoInteractions(outboxRepository, redisStreamClient);
    }

    private void stubClaimBatch(OutboxEventRepository repository, List<?> records) {
        when(invokeMethod(repository, "claimPendingBatch",
                new Class<?>[]{String.class, int.class, Instant.class, Duration.class},
                anyString(), anyInt(), any(Instant.class), any(Duration.class)))
                .thenReturn(records);
    }

    private void stubClaimBatchTwoRuns(OutboxEventRepository repository, List<?> first, List<?> second) {
        when(invokeMethod(repository, "claimPendingBatch",
                new Class<?>[]{String.class, int.class, Instant.class, Duration.class},
                anyString(), anyInt(), any(Instant.class), any(Duration.class)))
                .thenReturn(first, second);
    }

    private void stubMarkPublished(
            OutboxEventRepository repository,
            UUID eventId,
            UUID lockToken,
            String recordId,
            Instant publishedAt,
            boolean result) {
        when(invokeMethod(repository, "markPublished",
                new Class<?>[]{UUID.class, UUID.class, String.class, Instant.class},
                eq(eventId), eq(lockToken), eq(recordId), eq(publishedAt)))
                .thenReturn(result);
    }

    private void stubMarkRetryableFailure(OutboxEventRepository repository, boolean result) {
        when(invokeMethod(repository, "markRetryableFailure",
                new Class<?>[]{UUID.class, UUID.class, Instant.class, String.class},
                any(UUID.class), any(UUID.class), any(Instant.class), anyString()))
                .thenReturn(result);
    }

    private Class<?> requireClass(String className) {
        try {
            return Class.forName(className);
        } catch (ClassNotFoundException exception) {
            throw new AssertionError(className + " is not implemented yet.", exception);
        }
    }

    private Object newOutboxRecord(
            Class<?> recordClass,
            UUID id,
            String aggregateType,
            UUID aggregateId,
            String eventType,
            String payloadJson,
            int attempts,
            Instant createdAt,
            UUID lockToken) {
        try {
            Constructor<?> constructor = recordClass.getConstructor(
                    UUID.class, String.class, UUID.class, String.class, String.class, int.class, Instant.class, UUID.class);
            return constructor.newInstance(
                    id, aggregateType, aggregateId, eventType, payloadJson, attempts, createdAt, lockToken);
        } catch (Exception exception) {
            throw new AssertionError("Failed creating OutboxEventRecord.", exception);
        }
    }

    private Object newPublisher(
            Class<?> publisherClass,
            OutboxEventRepository repository,
            RedisStreamClient redisStreamClient,
            Clock clock) {
        try {
            Constructor<?> constructor = publisherClass.getConstructor(
                    OutboxEventRepository.class, RedisStreamClient.class, Clock.class);
            return constructor.newInstance(repository, redisStreamClient, clock);
        } catch (Exception exception) {
            throw new AssertionError("Failed creating OutboxDispatchPublisher.", exception);
        }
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
