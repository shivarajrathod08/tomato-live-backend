package com.tomatolive.shared.messaging;

import static org.assertj.core.api.Assertions.assertThat;

import com.tomatolive.shared.config.RedisConfiguration;
import com.tomatolive.shared.config.RedisConnectivityIT;
import com.tomatolive.shared.config.RedisProperties;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.RedisStreamCommands.XClaimOptions;
import org.springframework.data.redis.connection.stream.PendingMessages;
import org.springframework.data.redis.connection.stream.PendingMessagesSummary;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamRecords;

@Tag("redis")
@EnabledIfEnvironmentVariable(named = "TEST_REDIS_HOST", matches = ".+")
class DispatchStreamConsumerIT {

    @Test
    void ensuresGroupIdempotentlyReadsNewMessageHandlesAndAcknowledges() {
        withRedisContext((factory, client, consumer) -> {
            String streamKey = "tomato:dispatch:events:c30:" + UUID.randomUUID();
            String groupName = "c30-group-" + UUID.randomUUID();
            try {
                StreamEventMessage message = sampleMessage("ORDER_PAYMENT_SUCCEEDED");
                String publishedId = client.publish(streamKey, message);

                List<StreamEventRecord> handled = new ArrayList<>();
                StreamConsumeResult first = consumer.consumeBatch(
                        streamKey, groupName, "consumer-a", 10,
                        Duration.ZERO, Duration.ofMinutes(5), handled::add);
                StreamConsumeResult second = consumer.consumeBatch(
                        streamKey, groupName, "consumer-a", 10,
                        Duration.ZERO, Duration.ofMinutes(5), handled::add);

                assertThat(first).isEqualTo(new StreamConsumeResult(1, 0, 0));
                assertThat(second.acknowledgedCount()).isZero();
                assertThat(handled).hasSize(1);
                assertThat(handled.get(0).recordId()).isEqualTo(publishedId);
                assertThat(handled.get(0).message()).isEqualTo(message);
                assertThat(pendingCount(factory, streamKey, groupName)).isZero();
            } finally {
                deleteStream(factory, streamKey);
            }
        });
    }

    @Test
    void recoversIdlePendingMessageFromAnotherConsumerWithoutReclaimingFreshPending() {
        withRedisContext((factory, client, consumer) -> {
            String streamKey = "tomato:dispatch:events:c30:" + UUID.randomUUID();
            String groupName = "c30-group-" + UUID.randomUUID();
            try {
                client.ensureConsumerGroup(streamKey, groupName);
                StreamEventMessage message = sampleMessage("ORDER_READY_FOR_DISPATCH");
                String publishedId = client.publish(streamKey, message);

                List<StreamEventRecord> consumerARead = client.readGroup(
                        streamKey, groupName, "consumer-a", 1, Duration.ZERO);
                assertThat(consumerARead).hasSize(1);
                assertThat(pendingCount(factory, streamKey, groupName)).isEqualTo(1L);

                List<StreamEventRecord> handled = new ArrayList<>();
                StreamConsumeResult premature = consumer.consumeBatch(
                        streamKey, groupName, "consumer-b", 10,
                        Duration.ZERO, Duration.ofMinutes(5), handled::add);
                assertThat(premature.acknowledgedCount()).isZero();
                assertThat(handled).isEmpty();
                assertThat(pendingCount(factory, streamKey, groupName)).isEqualTo(1L);

                StreamConsumeResult recovered = consumer.consumeBatch(
                        streamKey, groupName, "consumer-b", 10,
                        Duration.ZERO, Duration.ZERO, handled::add);
                assertThat(recovered.acknowledgedCount()).isEqualTo(1);
                assertThat(handled).hasSize(1);
                assertThat(handled.get(0).recordId()).isEqualTo(publishedId);
                assertThat(handled.get(0).message().eventId()).isEqualTo(message.eventId());
                assertThat(pendingCount(factory, streamKey, groupName)).isZero();
            } finally {
                deleteStream(factory, streamKey);
            }
        });
    }

    @Test
    void leavesFailedMessagePendingAndProcessesIndependentValidMessage() {
        withRedisContext((factory, client, consumer) -> {
            String streamKey = "tomato:dispatch:events:c30:" + UUID.randomUUID();
            String groupName = "c30-group-" + UUID.randomUUID();
            try {
                client.ensureConsumerGroup(streamKey, groupName);
                String failingId = client.publish(streamKey, sampleMessage("ORDER_READY_FOR_DISPATCH"));
                String validId = client.publish(streamKey, sampleMessage("ORDER_PAYMENT_SUCCEEDED"));

                List<String> handled = new ArrayList<>();
                StreamConsumeResult result = consumer.consumeBatch(
                        streamKey, groupName, "consumer-a", 10,
                        Duration.ZERO, Duration.ofMinutes(5), record -> {
                            if (record.recordId().equals(failingId)) {
                                throw new IllegalStateException("downstream failure");
                            }
                            handled.add(record.recordId());
                        });

                assertThat(result).isEqualTo(new StreamConsumeResult(1, 1, 0));
                assertThat(handled).containsExactly(validId);
                assertThat(pendingCount(factory, streamKey, groupName)).isEqualTo(1L);
            } finally {
                deleteStream(factory, streamKey);
            }
        });
    }

    @Test
    void leavesMalformedStreamEntryPendingWithoutSilentAcknowledgementAndHandlesValidEntry() {
        withRedisContext((factory, client, consumer) -> {
            String streamKey = "tomato:dispatch:events:c30:" + UUID.randomUUID();
            String groupName = "c30-group-" + UUID.randomUUID();
            try {
                client.ensureConsumerGroup(streamKey, groupName);
                appendMalformedEntry(factory, streamKey);
                String validId = client.publish(streamKey, sampleMessage("ORDER_READY_FOR_DISPATCH"));

                List<String> handled = new ArrayList<>();
                StreamConsumeResult result = consumer.consumeBatch(
                        streamKey, groupName, "consumer-a", 2,
                        Duration.ZERO, Duration.ofMinutes(5), record -> handled.add(record.recordId()));

                assertThat(result).isEqualTo(new StreamConsumeResult(1, 0, 1));
                assertThat(handled).containsExactly(validId);
                assertThat(pendingCount(factory, streamKey, groupName)).isEqualTo(1L);
            } finally {
                deleteStream(factory, streamKey);
            }
        });
    }

    @Test
    void respectsBoundedBatchSizeAcrossMultipleMessages() {
        withRedisContext((factory, client, consumer) -> {
            String streamKey = "tomato:dispatch:events:c30:" + UUID.randomUUID();
            String groupName = "c30-group-" + UUID.randomUUID();
            try {
                client.ensureConsumerGroup(streamKey, groupName);
                client.publish(streamKey, sampleMessage("ORDER_PAYMENT_SUCCEEDED"));
                client.publish(streamKey, sampleMessage("ORDER_PAYMENT_SUCCEEDED"));
                client.publish(streamKey, sampleMessage("ORDER_PAYMENT_SUCCEEDED"));

                List<String> handled = new ArrayList<>();
                StreamConsumeResult first = consumer.consumeBatch(
                        streamKey, groupName, "consumer-a", 2,
                        Duration.ZERO, Duration.ofMinutes(5), record -> handled.add(record.recordId()));
                StreamConsumeResult second = consumer.consumeBatch(
                        streamKey, groupName, "consumer-a", 2,
                        Duration.ZERO, Duration.ofMinutes(5), record -> handled.add(record.recordId()));

                assertThat(first.acknowledgedCount()).isEqualTo(2);
                assertThat(second.acknowledgedCount()).isEqualTo(1);
                assertThat(handled).hasSize(3);
                assertThat(pendingCount(factory, streamKey, groupName)).isZero();
            } finally {
                deleteStream(factory, streamKey);
            }
        });
    }

    @Test
    void reclaimsEligiblePendingMessageBeyondFirstPageAndTransfersOwnership() {
        withRedisContext((factory, client, consumer) -> {
            String streamKey = "tomato:dispatch:events:c30:" + UUID.randomUUID();
            String groupName = "c30-group-" + UUID.randomUUID();
            try {
                client.ensureConsumerGroup(streamKey, groupName);
                client.publish(streamKey, sampleMessage("ORDER_PAYMENT_SUCCEEDED"));
                client.publish(streamKey, sampleMessage("ORDER_PAYMENT_SUCCEEDED"));
                StreamEventMessage thirdMessage = sampleMessage("ORDER_READY_FOR_DISPATCH");
                String thirdId = client.publish(streamKey, thirdMessage);

                List<StreamEventRecord> initialRead = client.readGroup(
                        streamKey, groupName, "consumer-a", 3, Duration.ZERO);
                assertThat(initialRead).hasSize(3);
                agePendingEntry(factory, streamKey, groupName, "consumer-a", thirdId, Duration.ofMinutes(10));

                List<StreamEventRecord> handled = new ArrayList<>();
                StreamConsumeResult result = consumer.consumeBatch(
                        streamKey, groupName, "consumer-b", 2,
                        Duration.ZERO, Duration.ofMinutes(5), record -> {
                            handled.add(record);
                            assertThat(pendingOwner(factory, streamKey, groupName, thirdId))
                                    .isEqualTo("consumer-b");
                        });

                assertThat(result).isEqualTo(new StreamConsumeResult(1, 0, 0));
                assertThat(handled).hasSize(1);
                assertThat(handled.get(0).recordId()).isEqualTo(thirdId);
                assertThat(handled.get(0).message().eventId()).isEqualTo(thirdMessage.eventId());
                assertThat(pendingCount(factory, streamKey, groupName)).isEqualTo(2L);
            } finally {
                deleteStream(factory, streamKey);
            }
        });
    }

    private void agePendingEntry(
            RedisConnectionFactory factory,
            String streamKey,
            String groupName,
            String owner,
            String recordId,
            Duration idleTime) {
        try (RedisConnection connection = factory.getConnection()) {
            connection.streamCommands().xClaimJustId(
                    streamKey.getBytes(StandardCharsets.UTF_8),
                    groupName,
                    owner,
                    XClaimOptions.minIdle(Duration.ZERO)
                            .ids(RecordId.of(recordId))
                            .idle(idleTime));
        }
    }

    private String pendingOwner(
            RedisConnectionFactory factory,
            String streamKey,
            String groupName,
            String recordId) {
        try (RedisConnection connection = factory.getConnection()) {
            PendingMessages messages = connection.streamCommands().xPending(
                    streamKey.getBytes(StandardCharsets.UTF_8),
                    groupName,
                    org.springframework.data.domain.Range.closed(recordId, recordId),
                    1L);
            assertThat(messages).isNotNull().hasSize(1);
            return messages.get(0).getConsumerName();
        }
    }

    private StreamEventMessage sampleMessage(String eventType) {
        return new StreamEventMessage(
                UUID.randomUUID(),
                "ORDER",
                UUID.randomUUID(),
                eventType,
                "{\"ok\":true}",
                Instant.parse("2026-12-24T13:00:00Z"));
    }

    private void appendMalformedEntry(RedisConnectionFactory factory, String streamKey) {
        try (RedisConnection connection = factory.getConnection()) {
            connection.streamCommands().xAdd(StreamRecords.rawBytes(Map.of(
                    "aggregate_type".getBytes(StandardCharsets.UTF_8),
                    "ORDER".getBytes(StandardCharsets.UTF_8)))
                    .withStreamKey(streamKey.getBytes(StandardCharsets.UTF_8)));
        }
    }

    private long pendingCount(RedisConnectionFactory factory, String streamKey, String groupName) {
        try (RedisConnection connection = factory.getConnection()) {
            PendingMessagesSummary summary = connection.streamCommands()
                    .xPending(streamKey.getBytes(StandardCharsets.UTF_8), groupName);
            return summary == null ? 0L : summary.getTotalPendingMessages();
        }
    }

    private void deleteStream(RedisConnectionFactory factory, String streamKey) {
        try (RedisConnection connection = factory.getConnection()) {
            connection.keyCommands().del(streamKey.getBytes(StandardCharsets.UTF_8));
        }
    }

    private void withRedisContext(ConsumerTestAction action) {
        String host = RedisConnectivityIT.validateTestRedisHost(requireEnv("TEST_REDIS_HOST"));
        String port = requireEnv("TEST_REDIS_PORT");
        String database = optionalEnv("TEST_REDIS_DATABASE", "0");
        String timeoutSeconds = optionalEnv("TEST_REDIS_TIMEOUT_SECONDS", "5");
        String password = System.getenv("TEST_REDIS_PASSWORD");

        ApplicationContextRunner runner = new ApplicationContextRunner()
                .withUserConfiguration(TestConfig.class, RedisConfiguration.class, RedisStreamClient.class)
                .withPropertyValues(
                        "tomato.redis.host=" + host,
                        "tomato.redis.port=" + port,
                        "tomato.redis.database=" + database,
                        "tomato.redis.timeout-seconds=" + timeoutSeconds);
        if (password != null && !password.isBlank()) {
            runner = runner.withPropertyValues("tomato.redis.password=" + password);
        }

        runner.run(context -> {
            assertThat(context).hasNotFailed();
            RedisConnectionFactory factory = context.getBean(RedisConnectionFactory.class);
            RedisStreamClient client = context.getBean(RedisStreamClient.class);
            action.execute(factory, client, new DispatchStreamConsumer(client));
        });
    }

    private static String requireEnv(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("Missing required environment variable: " + name);
        }
        return value;
    }

    private static String optionalEnv(String name, String defaultValue) {
        String value = System.getenv(name);
        return (value == null || value.isBlank()) ? defaultValue : value;
    }

    @FunctionalInterface
    interface ConsumerTestAction {
        void execute(RedisConnectionFactory factory, RedisStreamClient client, DispatchStreamConsumer consumer);
    }

    @Configuration
    @EnableConfigurationProperties(RedisProperties.class)
    static class TestConfig {
    }
}
