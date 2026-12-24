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

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

class DispatchStreamConsumerContractTest {

    private static final String STREAM_KEY = RedisStreamConstants.DISPATCH_STREAM_KEY;
    private static final String GROUP_NAME = "dispatch-workers";
    private static final String CONSUMER_NAME = "consumer-1";
    private static final Duration BLOCK_TIMEOUT = Duration.ZERO;
    private static final Duration MIN_IDLE_TIME = Duration.ofMinutes(1);

    @Test
    void ensuresGroupReadsNewMessagesAndAcknowledgesOnlyAfterHandlerSucceeds() {
        RedisStreamClient client = mock(RedisStreamClient.class);
        StreamEventRecord record = sampleRecord("1735045200000-0", "ORDER_PAYMENT_SUCCEEDED");

        when(client.claimIdlePendingBatch(STREAM_KEY, GROUP_NAME, CONSUMER_NAME, MIN_IDLE_TIME, 10))
                .thenReturn(new StreamBatch(List.of(), 0));
        when(client.readGroupBatch(STREAM_KEY, GROUP_NAME, CONSUMER_NAME, 10, BLOCK_TIMEOUT))
                .thenReturn(new StreamBatch(List.of(record), 0));
        when(client.acknowledge(STREAM_KEY, GROUP_NAME, "1735045200000-0")).thenReturn(true);

        List<String> timeline = new ArrayList<>();
        List<StreamEventRecord> handled = new ArrayList<>();

        DispatchStreamConsumer consumer = new DispatchStreamConsumer(client);
        StreamConsumeResult result = consumer.consumeBatch(
                STREAM_KEY, GROUP_NAME, CONSUMER_NAME, 10, BLOCK_TIMEOUT, MIN_IDLE_TIME, event -> {
                    timeline.add("handle:" + event.recordId());
                    handled.add(event);
                });

        assertThat(result).isEqualTo(new StreamConsumeResult(1, 0, 0));
        assertThat(handled).containsExactly(record);
        assertThat(timeline).containsExactly("handle:1735045200000-0");

        InOrder order = inOrder(client);
        order.verify(client).ensureConsumerGroup(STREAM_KEY, GROUP_NAME);
        order.verify(client).claimIdlePendingBatch(STREAM_KEY, GROUP_NAME, CONSUMER_NAME, MIN_IDLE_TIME, 10);
        order.verify(client).readGroupBatch(STREAM_KEY, GROUP_NAME, CONSUMER_NAME, 10, BLOCK_TIMEOUT);
        order.verify(client).acknowledge(STREAM_KEY, GROUP_NAME, "1735045200000-0");
    }

    @Test
    void recoversIdlePendingMessagesWithinBoundedBatchSize() {
        RedisStreamClient client = mock(RedisStreamClient.class);
        StreamEventRecord reclaimed = sampleRecord("1735045200000-0", "ORDER_PAYMENT_SUCCEEDED");
        StreamEventRecord fresh = sampleRecord("1735045200001-0", "ORDER_READY_FOR_DISPATCH");

        when(client.claimIdlePendingBatch(STREAM_KEY, GROUP_NAME, CONSUMER_NAME, MIN_IDLE_TIME, 3))
                .thenReturn(new StreamBatch(List.of(reclaimed), 0));
        when(client.readGroupBatch(STREAM_KEY, GROUP_NAME, CONSUMER_NAME, 2, BLOCK_TIMEOUT))
                .thenReturn(new StreamBatch(List.of(fresh), 0));
        when(client.acknowledge(eq(STREAM_KEY), eq(GROUP_NAME), anyString())).thenReturn(true);

        List<String> orderIds = new ArrayList<>();
        DispatchStreamConsumer consumer = new DispatchStreamConsumer(client);
        StreamConsumeResult result = consumer.consumeBatch(
                STREAM_KEY, GROUP_NAME, CONSUMER_NAME, 3, BLOCK_TIMEOUT, MIN_IDLE_TIME,
                event -> orderIds.add(event.recordId()));

        assertThat(result.acknowledgedCount()).isEqualTo(2);
        assertThat(orderIds).containsExactly("1735045200000-0", "1735045200001-0");
    }

    @Test
    void leavesFailedMessagePendingAndContinuesProcessingIndependentMessages() {
        RedisStreamClient client = mock(RedisStreamClient.class);
        StreamEventRecord failing = sampleRecord("1735045200000-0", "ORDER_READY_FOR_DISPATCH");
        StreamEventRecord valid = sampleRecord("1735045200001-0", "ORDER_READY_FOR_DISPATCH");

        when(client.claimIdlePendingBatch(STREAM_KEY, GROUP_NAME, CONSUMER_NAME, MIN_IDLE_TIME, 5))
                .thenReturn(new StreamBatch(List.of(), 0));
        when(client.readGroupBatch(STREAM_KEY, GROUP_NAME, CONSUMER_NAME, 5, BLOCK_TIMEOUT))
                .thenReturn(new StreamBatch(List.of(failing, valid), 0));
        when(client.acknowledge(STREAM_KEY, GROUP_NAME, "1735045200001-0")).thenReturn(true);

        List<String> handled = new ArrayList<>();
        DispatchStreamConsumer consumer = new DispatchStreamConsumer(client);
        StreamConsumeResult result = consumer.consumeBatch(
                STREAM_KEY, GROUP_NAME, CONSUMER_NAME, 5, BLOCK_TIMEOUT, MIN_IDLE_TIME, event -> {
                    if (event.recordId().equals("1735045200000-0")) {
                        throw new IllegalStateException("handler failure");
                    }
                    handled.add(event.recordId());
                });

        assertThat(result).isEqualTo(new StreamConsumeResult(1, 1, 0));
        assertThat(handled).containsExactly("1735045200001-0");
        verify(client, never()).acknowledge(STREAM_KEY, GROUP_NAME, "1735045200000-0");
        verify(client, times(1)).acknowledge(STREAM_KEY, GROUP_NAME, "1735045200001-0");
    }

    @Test
    void reportsMalformedMessagesWithoutCallingHandlerOrAcknowledging() {
        RedisStreamClient client = mock(RedisStreamClient.class);
        StreamEventRecord valid = sampleRecord("1735045200001-0", "ORDER_PAYMENT_SUCCEEDED");

        when(client.claimIdlePendingBatch(STREAM_KEY, GROUP_NAME, CONSUMER_NAME, MIN_IDLE_TIME, 2))
                .thenReturn(new StreamBatch(List.of(valid), 1));
        when(client.acknowledge(STREAM_KEY, GROUP_NAME, "1735045200001-0")).thenReturn(true);

        List<String> handled = new ArrayList<>();
        DispatchStreamConsumer consumer = new DispatchStreamConsumer(client);
        StreamConsumeResult result = consumer.consumeBatch(
                STREAM_KEY, GROUP_NAME, CONSUMER_NAME, 2, BLOCK_TIMEOUT, MIN_IDLE_TIME,
                event -> handled.add(event.recordId()));

        assertThat(result).isEqualTo(new StreamConsumeResult(1, 0, 1));
        assertThat(handled).containsExactly("1735045200001-0");
        verify(client, never()).readGroupBatch(anyString(), anyString(), anyString(), anyInt(), any(Duration.class));
        verify(client, times(1)).acknowledge(STREAM_KEY, GROUP_NAME, "1735045200001-0");
    }

    @Test
    void doesNotCallReadGroupWhenReclaimedMessagesFillBatch() {
        RedisStreamClient client = mock(RedisStreamClient.class);
        StreamEventRecord first = sampleRecord("1735045200000-0", "ORDER_PAYMENT_SUCCEEDED");
        StreamEventRecord second = sampleRecord("1735045200001-0", "ORDER_READY_FOR_DISPATCH");

        when(client.claimIdlePendingBatch(STREAM_KEY, GROUP_NAME, CONSUMER_NAME, MIN_IDLE_TIME, 2))
                .thenReturn(new StreamBatch(List.of(first, second), 0));
        when(client.acknowledge(eq(STREAM_KEY), eq(GROUP_NAME), anyString())).thenReturn(true);

        DispatchStreamConsumer consumer = new DispatchStreamConsumer(client);
        StreamConsumeResult result = consumer.consumeBatch(
                STREAM_KEY, GROUP_NAME, CONSUMER_NAME, 2, BLOCK_TIMEOUT, MIN_IDLE_TIME, event -> {
                });

        assertThat(result.acknowledgedCount()).isEqualTo(2);
        verify(client, never()).readGroupBatch(anyString(), anyString(), anyString(), anyInt(), any(Duration.class));
    }

    @Test
    void preservesAtLeastOnceRedeliveryWhenConsumerFailsBeforeAcknowledgement() {
        RedisStreamClient client = mock(RedisStreamClient.class);
        StreamEventRecord record = sampleRecord("1735045200000-0", "ORDER_READY_FOR_DISPATCH");

        when(client.claimIdlePendingBatch(STREAM_KEY, GROUP_NAME, CONSUMER_NAME, MIN_IDLE_TIME, 5))
                .thenReturn(new StreamBatch(List.of(), 0))
                .thenReturn(new StreamBatch(List.of(record), 0));
        when(client.readGroupBatch(STREAM_KEY, GROUP_NAME, CONSUMER_NAME, 5, BLOCK_TIMEOUT))
                .thenReturn(new StreamBatch(List.of(record), 0));
        when(client.readGroupBatch(STREAM_KEY, GROUP_NAME, CONSUMER_NAME, 4, BLOCK_TIMEOUT))
                .thenReturn(new StreamBatch(List.of(), 0));
        when(client.acknowledge(STREAM_KEY, GROUP_NAME, "1735045200000-0"))
                .thenThrow(new RedisStreamException("connection dropped before ack"))
                .thenReturn(true);

        List<UUID> deliveredEventIds = new ArrayList<>();
        DispatchStreamConsumer consumer = new DispatchStreamConsumer(client);
        StreamEventHandler handler = event -> deliveredEventIds.add(event.message().eventId());

        assertThatThrownBy(() -> consumer.consumeBatch(
                STREAM_KEY, GROUP_NAME, CONSUMER_NAME, 5, BLOCK_TIMEOUT, MIN_IDLE_TIME, handler))
                .isInstanceOf(RedisStreamException.class);

        StreamConsumeResult retryResult = consumer.consumeBatch(
                STREAM_KEY, GROUP_NAME, CONSUMER_NAME, 5, BLOCK_TIMEOUT, MIN_IDLE_TIME, handler);

        assertThat(retryResult.acknowledgedCount()).isEqualTo(1);
        assertThat(deliveredEventIds).containsExactly(
                record.message().eventId(),
                record.message().eventId());
    }

    @Test
    void validatesConsumerArgumentsBeforeTouchingRedis() {
        RedisStreamClient client = mock(RedisStreamClient.class);
        DispatchStreamConsumer consumer = new DispatchStreamConsumer(client);
        StreamEventHandler handler = event -> {
        };

        assertThatThrownBy(() -> consumer.consumeBatch(
                "   ", GROUP_NAME, CONSUMER_NAME, 1, BLOCK_TIMEOUT, MIN_IDLE_TIME, handler))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> consumer.consumeBatch(
                STREAM_KEY, " ", CONSUMER_NAME, 1, BLOCK_TIMEOUT, MIN_IDLE_TIME, handler))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> consumer.consumeBatch(
                STREAM_KEY, GROUP_NAME, "", 1, BLOCK_TIMEOUT, MIN_IDLE_TIME, handler))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> consumer.consumeBatch(
                STREAM_KEY, GROUP_NAME, CONSUMER_NAME, 0, BLOCK_TIMEOUT, MIN_IDLE_TIME, handler))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> consumer.consumeBatch(
                STREAM_KEY, GROUP_NAME, CONSUMER_NAME, 1, Duration.ofMillis(-1), MIN_IDLE_TIME, handler))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> consumer.consumeBatch(
                STREAM_KEY, GROUP_NAME, CONSUMER_NAME, 1, Duration.ofNanos(500_000), MIN_IDLE_TIME, handler))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> consumer.consumeBatch(
                STREAM_KEY, GROUP_NAME, CONSUMER_NAME, 1, BLOCK_TIMEOUT, Duration.ofMillis(-1), handler))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> consumer.consumeBatch(
                STREAM_KEY, GROUP_NAME, CONSUMER_NAME, 1, BLOCK_TIMEOUT, Duration.ofNanos(500_000), handler))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> consumer.consumeBatch(
                STREAM_KEY, GROUP_NAME, CONSUMER_NAME, 1, BLOCK_TIMEOUT, MIN_IDLE_TIME, null))
                .isInstanceOf(IllegalArgumentException.class);

        verifyNoInteractions(client);
    }

    @Test
    void validatesBatchAndResultRecords() {
        assertThatThrownBy(() -> new StreamBatch(null, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StreamBatch(List.of(), -1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StreamConsumeResult(-1, 0, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StreamConsumeResult(0, -1, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StreamConsumeResult(0, 0, -1)).isInstanceOf(IllegalArgumentException.class);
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
}
