package com.tomatolive.shared.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.tomatolive.shared.persistence.OutboxEventRecord;
import com.tomatolive.shared.persistence.OutboxEventRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.dao.DataAccessResourceFailureException;

class OutboxDispatchPublisherContractTest {

    private static final Instant FIXED_NOW = Instant.parse("2026-12-24T12:00:00Z");
    private static final Duration LEASE_DURATION = Duration.ofMinutes(2);
    private static final Duration RETRY_DELAY = Duration.ofSeconds(30);
    private static final String SECRET_PAYLOAD = "{\"orderId\":\"ord-1\",\"token\":\"secret-outbox-token\"}";

    @Test
    void publishesClaimedEventToDispatchStreamAndMarksPublishedOnlyAfterRedisConfirms() {
        OutboxEventRepository outboxRepository = mock(OutboxEventRepository.class);
        RedisStreamClient redisStreamClient = mock(RedisStreamClient.class);
        Clock clock = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);

        UUID eventId = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
        UUID aggregateId = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");
        UUID lockToken = UUID.fromString("dddddddd-dddd-dddd-dddd-dddddddddddd");
        Instant createdAt = Instant.parse("2026-12-24T11:59:00Z");
        String payload = "{\"paymentId\":\"cccccccc-cccc-cccc-cccc-cccccccccccc\"}";
        OutboxEventRecord claimed = new OutboxEventRecord(
                eventId, "ORDER", aggregateId, "ORDER_PAYMENT_SUCCEEDED", payload, 1, createdAt, lockToken);

        when(outboxRepository.claimPendingBatch("pub-1", 10, FIXED_NOW, LEASE_DURATION))
                .thenReturn(List.of(claimed));
        when(redisStreamClient.publish(eq(RedisStreamConstants.DISPATCH_STREAM_KEY), any(StreamEventMessage.class)))
                .thenReturn("1735041600000-0");
        when(outboxRepository.markPublished(eventId, lockToken, "1735041600000-0", FIXED_NOW))
                .thenReturn(true);

        OutboxDispatchPublisher publisher = new OutboxDispatchPublisher(outboxRepository, redisStreamClient, clock);
        int count = publisher.publishNextBatch("pub-1", 10, LEASE_DURATION, RETRY_DELAY);

        assertThat(count).isEqualTo(1);
        ArgumentCaptor<StreamEventMessage> messageCaptor = ArgumentCaptor.forClass(StreamEventMessage.class);
        InOrder order = inOrder(outboxRepository, redisStreamClient);
        order.verify(outboxRepository).claimPendingBatch("pub-1", 10, FIXED_NOW, LEASE_DURATION);
        order.verify(redisStreamClient).publish(eq(RedisStreamConstants.DISPATCH_STREAM_KEY), messageCaptor.capture());
        order.verify(outboxRepository).markPublished(eventId, lockToken, "1735041600000-0", FIXED_NOW);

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
        OutboxEventRepository outboxRepository = mock(OutboxEventRepository.class);
        RedisStreamClient redisStreamClient = mock(RedisStreamClient.class);
        Clock clock = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);

        UUID eventId = UUID.randomUUID();
        UUID lockToken = UUID.randomUUID();
        OutboxEventRecord claimed = new OutboxEventRecord(
                eventId, "ORDER", UUID.randomUUID(), "ORDER_READY_FOR_DISPATCH", SECRET_PAYLOAD, 1,
                Instant.parse("2026-12-24T11:58:00Z"), lockToken);

        when(outboxRepository.claimPendingBatch("pub-1", 10, FIXED_NOW, LEASE_DURATION))
                .thenReturn(List.of(claimed));
        when(redisStreamClient.publish(eq(RedisStreamConstants.DISPATCH_STREAM_KEY), any(StreamEventMessage.class)))
                .thenThrow(new RedisStreamException(
                        "Failed to publish event to Redis stream tomato:dispatch:events (RedisConnectionFailureException)."));
        when(outboxRepository.markRetryableFailure(any(UUID.class), any(UUID.class), any(Instant.class), anyString()))
                .thenReturn(true);

        OutboxDispatchPublisher publisher = new OutboxDispatchPublisher(outboxRepository, redisStreamClient, clock);
        int count = publisher.publishNextBatch("pub-1", 10, LEASE_DURATION, RETRY_DELAY);

        assertThat(count).isEqualTo(0);
        verify(outboxRepository, never()).markPublished(any(UUID.class), any(UUID.class), anyString(), any(Instant.class));

        ArgumentCaptor<String> errorCaptor = ArgumentCaptor.forClass(String.class);
        verify(outboxRepository).markRetryableFailure(
                eq(eventId), eq(lockToken), eq(FIXED_NOW.plus(RETRY_DELAY)), errorCaptor.capture());
        assertThat(errorCaptor.getValue())
                .isNotBlank()
                .contains("RedisStreamException")
                .doesNotContain("secret-outbox-token");
    }

    @Test
    void recoversMalformedClaimedEventWithoutPublishingOrSilentlyDiscardingIt() {
        OutboxEventRepository outboxRepository = mock(OutboxEventRepository.class);
        RedisStreamClient redisStreamClient = mock(RedisStreamClient.class);
        Clock clock = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);

        UUID eventId = UUID.randomUUID();
        UUID lockToken = UUID.randomUUID();
        OutboxEventRecord malformed = new OutboxEventRecord(
                eventId, "ORDER", UUID.randomUUID(), "ORDER_READY_FOR_DISPATCH", "   ", 1,
                Instant.parse("2026-12-24T11:58:00Z"), lockToken);

        when(outboxRepository.claimPendingBatch("pub-1", 10, FIXED_NOW, LEASE_DURATION))
                .thenReturn(List.of(malformed));
        when(outboxRepository.markRetryableFailure(any(UUID.class), any(UUID.class), any(Instant.class), anyString()))
                .thenReturn(true);

        OutboxDispatchPublisher publisher = new OutboxDispatchPublisher(outboxRepository, redisStreamClient, clock);
        int count = publisher.publishNextBatch("pub-1", 10, LEASE_DURATION, RETRY_DELAY);

        assertThat(count).isEqualTo(0);
        verifyNoInteractions(redisStreamClient);
        verify(outboxRepository, never()).markPublished(any(UUID.class), any(UUID.class), anyString(), any(Instant.class));
        verify(outboxRepository).markRetryableFailure(
                eq(eventId), eq(lockToken), eq(FIXED_NOW.plus(RETRY_DELAY)), anyString());
    }

    @Test
    void continuesProcessingValidEventsWhenAnotherEventInBatchFails() {
        OutboxEventRepository outboxRepository = mock(OutboxEventRepository.class);
        RedisStreamClient redisStreamClient = mock(RedisStreamClient.class);
        Clock clock = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);

        UUID firstId = UUID.randomUUID();
        UUID firstToken = UUID.randomUUID();
        UUID secondId = UUID.randomUUID();
        UUID secondToken = UUID.randomUUID();
        OutboxEventRecord first = new OutboxEventRecord(
                firstId, "ORDER", UUID.randomUUID(), "ORDER_PAYMENT_SUCCEEDED", "{\"n\":1}", 1,
                Instant.parse("2026-12-24T11:57:00Z"), firstToken);
        OutboxEventRecord second = new OutboxEventRecord(
                secondId, "ORDER", UUID.randomUUID(), "ORDER_READY_FOR_DISPATCH", "{\"n\":2}", 1,
                Instant.parse("2026-12-24T11:58:00Z"), secondToken);

        when(outboxRepository.claimPendingBatch("pub-1", 10, FIXED_NOW, LEASE_DURATION))
                .thenReturn(List.of(first, second));
        when(redisStreamClient.publish(eq(RedisStreamConstants.DISPATCH_STREAM_KEY), any(StreamEventMessage.class)))
                .thenThrow(new RedisStreamException("temporary failure"))
                .thenReturn("1735041600001-0");
        when(outboxRepository.markRetryableFailure(any(UUID.class), any(UUID.class), any(Instant.class), anyString()))
                .thenReturn(true);
        when(outboxRepository.markPublished(secondId, secondToken, "1735041600001-0", FIXED_NOW))
                .thenReturn(true);

        OutboxDispatchPublisher publisher = new OutboxDispatchPublisher(outboxRepository, redisStreamClient, clock);
        int count = publisher.publishNextBatch("pub-1", 10, LEASE_DURATION, RETRY_DELAY);

        assertThat(count).isEqualTo(1);
        verify(outboxRepository).markRetryableFailure(
                eq(firstId), eq(firstToken), eq(FIXED_NOW.plus(RETRY_DELAY)), anyString());
        verify(outboxRepository).markPublished(secondId, secondToken, "1735041600001-0", FIXED_NOW);
    }

    @Test
    void preservesOriginalOutboxEventIdAndFencesStaleTokenAcrossSameWorkerReclaim() {
        OutboxEventRepository outboxRepository = mock(OutboxEventRepository.class);
        RedisStreamClient redisStreamClient = mock(RedisStreamClient.class);
        Clock clock = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);

        UUID eventId = UUID.randomUUID();
        UUID aggregateId = UUID.randomUUID();
        UUID tokenA = UUID.randomUUID();
        UUID tokenB = UUID.randomUUID();
        Instant createdAt = Instant.parse("2026-12-24T11:55:00Z");
        OutboxEventRecord firstClaim = new OutboxEventRecord(
                eventId, "ORDER", aggregateId, "ORDER_READY_FOR_DISPATCH", "{\"ok\":true}", 1, createdAt, tokenA);
        OutboxEventRecord reclaim = new OutboxEventRecord(
                eventId, "ORDER", aggregateId, "ORDER_READY_FOR_DISPATCH", "{\"ok\":true}", 2, createdAt, tokenB);

        when(outboxRepository.claimPendingBatch("same-worker", 10, FIXED_NOW, LEASE_DURATION))
                .thenReturn(List.of(firstClaim))
                .thenReturn(List.of(reclaim));
        when(redisStreamClient.publish(eq(RedisStreamConstants.DISPATCH_STREAM_KEY), any(StreamEventMessage.class)))
                .thenReturn("1735041600000-0", "1735041600001-0");
        when(outboxRepository.markPublished(eventId, tokenA, "1735041600000-0", FIXED_NOW))
                .thenReturn(false);
        when(outboxRepository.markPublished(eventId, tokenB, "1735041600001-0", FIXED_NOW))
                .thenReturn(true);

        OutboxDispatchPublisher publisher = new OutboxDispatchPublisher(outboxRepository, redisStreamClient, clock);
        int firstCount = publisher.publishNextBatch("same-worker", 10, LEASE_DURATION, RETRY_DELAY);
        int secondCount = publisher.publishNextBatch("same-worker", 10, LEASE_DURATION, RETRY_DELAY);

        assertThat(tokenB).isNotEqualTo(tokenA);
        assertThat(firstCount).isEqualTo(0);
        assertThat(secondCount).isEqualTo(1);
        ArgumentCaptor<StreamEventMessage> captor = ArgumentCaptor.forClass(StreamEventMessage.class);
        verify(redisStreamClient, times(2))
                .publish(eq(RedisStreamConstants.DISPATCH_STREAM_KEY), captor.capture());
        assertThat(captor.getAllValues())
                .extracting(StreamEventMessage::eventId)
                .containsExactly(eventId, eventId);
        verify(outboxRepository).markPublished(eventId, tokenA, "1735041600000-0", FIXED_NOW);
        verify(outboxRepository).markPublished(eventId, tokenB, "1735041600001-0", FIXED_NOW);
    }

    @Test
    void publishesValidEventWhenEarlierEventInBatchIsMalformed() {
        OutboxEventRepository outboxRepository = mock(OutboxEventRepository.class);
        RedisStreamClient redisStreamClient = mock(RedisStreamClient.class);
        Clock clock = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);

        UUID malformedId = UUID.randomUUID();
        UUID malformedToken = UUID.randomUUID();
        UUID validId = UUID.randomUUID();
        UUID validToken = UUID.randomUUID();
        OutboxEventRecord malformed = new OutboxEventRecord(
                malformedId, "ORDER", UUID.randomUUID(), "ORDER_READY_FOR_DISPATCH", "   ", 1,
                Instant.parse("2026-12-24T11:57:00Z"), malformedToken);
        OutboxEventRecord valid = new OutboxEventRecord(
                validId, "ORDER", UUID.randomUUID(), "ORDER_PAYMENT_SUCCEEDED", "{\"ok\":true}", 1,
                Instant.parse("2026-12-24T11:58:00Z"), validToken);

        when(outboxRepository.claimPendingBatch("pub-1", 10, FIXED_NOW, LEASE_DURATION))
                .thenReturn(List.of(malformed, valid));
        when(redisStreamClient.publish(eq(RedisStreamConstants.DISPATCH_STREAM_KEY), any(StreamEventMessage.class)))
                .thenReturn("1735041600002-0");
        when(outboxRepository.markRetryableFailure(any(UUID.class), any(UUID.class), any(Instant.class), anyString()))
                .thenReturn(true);
        when(outboxRepository.markPublished(validId, validToken, "1735041600002-0", FIXED_NOW))
                .thenReturn(true);

        OutboxDispatchPublisher publisher = new OutboxDispatchPublisher(outboxRepository, redisStreamClient, clock);
        int count = publisher.publishNextBatch("pub-1", 10, LEASE_DURATION, RETRY_DELAY);

        assertThat(count).isEqualTo(1);
        ArgumentCaptor<StreamEventMessage> captor = ArgumentCaptor.forClass(StreamEventMessage.class);
        verify(redisStreamClient, times(1))
                .publish(eq(RedisStreamConstants.DISPATCH_STREAM_KEY), captor.capture());
        assertThat(captor.getValue().eventId()).isEqualTo(validId);
        verify(outboxRepository).markRetryableFailure(
                eq(malformedId), eq(malformedToken), eq(FIXED_NOW.plus(RETRY_DELAY)), anyString());
        verify(outboxRepository).markPublished(validId, validToken, "1735041600002-0", FIXED_NOW);
    }

    @Test
    void propagatesDatabaseFailureAfterRedisPublishWithoutSchedulingRetry() {
        OutboxEventRepository outboxRepository = mock(OutboxEventRepository.class);
        RedisStreamClient redisStreamClient = mock(RedisStreamClient.class);
        Clock clock = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);

        UUID eventId = UUID.randomUUID();
        UUID lockToken = UUID.randomUUID();
        OutboxEventRecord claimed = new OutboxEventRecord(
                eventId, "ORDER", UUID.randomUUID(), "ORDER_READY_FOR_DISPATCH", "{\"ok\":true}", 1,
                Instant.parse("2026-12-24T11:58:00Z"), lockToken);

        when(outboxRepository.claimPendingBatch("pub-1", 10, FIXED_NOW, LEASE_DURATION))
                .thenReturn(List.of(claimed));
        when(redisStreamClient.publish(eq(RedisStreamConstants.DISPATCH_STREAM_KEY), any(StreamEventMessage.class)))
                .thenReturn("1735041600003-0");
        when(outboxRepository.markPublished(eventId, lockToken, "1735041600003-0", FIXED_NOW))
                .thenThrow(new DataAccessResourceFailureException("db unavailable"));

        OutboxDispatchPublisher publisher = new OutboxDispatchPublisher(outboxRepository, redisStreamClient, clock);
        assertThatThrownBy(() -> publisher.publishNextBatch("pub-1", 10, LEASE_DURATION, RETRY_DELAY))
                .isInstanceOf(DataAccessResourceFailureException.class)
                .hasMessage("db unavailable");

        verify(outboxRepository, never()).markRetryableFailure(
                any(UUID.class), any(UUID.class), any(Instant.class), anyString());
    }

    @Test
    void returnsZeroWithoutCallingRedisWhenNoEventsAreClaimable() {
        OutboxEventRepository outboxRepository = mock(OutboxEventRepository.class);
        RedisStreamClient redisStreamClient = mock(RedisStreamClient.class);
        Clock clock = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);

        when(outboxRepository.claimPendingBatch("pub-1", 10, FIXED_NOW, LEASE_DURATION))
                .thenReturn(List.of());

        OutboxDispatchPublisher publisher = new OutboxDispatchPublisher(outboxRepository, redisStreamClient, clock);
        assertThat(publisher.publishNextBatch("pub-1", 10, LEASE_DURATION, RETRY_DELAY)).isZero();
        verifyNoInteractions(redisStreamClient);
    }

    @Test
    void validatesPublisherArgumentsBeforeTouchingOutboxOrRedis() {
        OutboxEventRepository outboxRepository = mock(OutboxEventRepository.class);
        RedisStreamClient redisStreamClient = mock(RedisStreamClient.class);
        Clock clock = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);

        OutboxDispatchPublisher publisher = new OutboxDispatchPublisher(outboxRepository, redisStreamClient, clock);

        assertThatThrownBy(() -> publisher.publishNextBatch("   ", 10, LEASE_DURATION, RETRY_DELAY))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> publisher.publishNextBatch("pub-1", 0, LEASE_DURATION, RETRY_DELAY))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> publisher.publishNextBatch("pub-1", 10, Duration.ZERO, RETRY_DELAY))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> publisher.publishNextBatch("pub-1", 10, LEASE_DURATION, Duration.ofSeconds(-1)))
                .isInstanceOf(IllegalArgumentException.class);

        verifyNoInteractions(outboxRepository, redisStreamClient);
    }
}
